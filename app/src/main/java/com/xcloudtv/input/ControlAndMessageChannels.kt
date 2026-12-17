package com.xcloudtv.input

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates xCloud's `message`, `control`, and `input` WebRTC DataChannels:
 * 1. Sends `messageV1` Handshake on `message` channel open.
 * 2. On `HandshakeAck`, authorizes `control`, announces gamepad 0, sends screen dimensions,
 *    and starts the binary `input` DataChannel loop.
 */
class ControlAndMessageChannels(
    private val width: Int,
    private val height: Int,
    private val inputHandler: GamepadInputHandler,
    private val pollIntervalMs: Long = 16L, // 60 Hz default (lowest CPU on stick)
) {
    companion object {
        private const val TAG = "XCloudChannels"
        private const val CONTROL_ACCESS_KEY = "4BDB3609-C1F1-4195-9B37-FEFF45DA8B8E"
    }

    private var messageChannel: DataChannel? = null
    private var controlChannel: DataChannel? = null
    private var inputChannel: DataChannel? = null

    private val sequence = AtomicInteger(0)
    private val rumbleController = GamepadRumbleController()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var inputLoopFuture: ScheduledFuture<*>? = null
    private var keyframeFuture: ScheduledFuture<*>? = null
    @Volatile
    private var handshakeDone = false
    @Volatile
    private var inputStarted = false

    fun attachMessageChannel(dc: DataChannel) {
        messageChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onStateChange() {
                if (dc.state() == DataChannel.State.OPEN) {
                    sendHandshake()
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                val text = String(bytes, Charsets.UTF_8)
                handleMessageJson(text)
            }
        })
    }

    fun attachControlChannel(dc: DataChannel) {
        controlChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onStateChange() {
                if (dc.state() == DataChannel.State.OPEN && handshakeDone) {
                    authorizeControlAndGamepad()
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) = Unit
        })
    }

    fun attachInputChannel(dc: DataChannel) {
        inputChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onStateChange() {
                if (dc.state() == DataChannel.State.OPEN && handshakeDone) {
                    startInputLoop()
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                if (!buffer.binary) return
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                val vib = InputPacketSerializer.parseVibrationPacket(bytes)
                if (vib != null) {
                    rumbleController.handleVibration(vib)
                }
            }
        })
    }

    fun requestKeyframe() {
        val payload = JSONObject().apply {
            put("message", "videoKeyframeRequested")
            put("ifrRequested", true)
        }
        sendText(controlChannel, payload.toString())
    }

    fun close() {
        inputLoopFuture?.cancel(true)
        keyframeFuture?.cancel(true)
        rumbleController.close()
        scheduler.shutdownNow()
    }

    private fun sendHandshake() {
        val handshake = JSONObject().apply {
            put("type", "Handshake")
            put("version", "messageV1")
            put("id", UUID.randomUUID().toString())
            put("cv", "0")
        }
        Log.i(TAG, "Sending messageV1 Handshake")
        sendText(messageChannel, handshake.toString())
    }

    private fun handleMessageJson(raw: String) {
        runCatching {
            val json = JSONObject(raw)
            when (json.optString("type")) {
                "HandshakeAck" -> {
                    Log.i(TAG, "Received HandshakeAck — activating control & input channels")
                    handshakeDone = true
                    authorizeControlAndGamepad()
                    sendSystemConfig()
                    startInputLoop()
                }
                else -> Log.d(TAG, "Message channel: ${json.optString("type")} ${json.optString("target")}")
            }
        }.onFailure { Log.w(TAG, "Failed parsing message channel JSON: ${it.message}") }
    }

    private fun authorizeControlAndGamepad() {
        val dc = controlChannel ?: return
        if (dc.state() != DataChannel.State.OPEN) return

        sendText(
            dc,
            JSONObject().apply {
                put("message", "authorizationRequest")
                put("accessKey", CONTROL_ACCESS_KEY)
            }.toString(),
        )
        sendText(
            dc,
            JSONObject().apply {
                put("message", "gamepadChanged")
                put("gamepadIndex", 0)
                put("wasAdded", true)
            }.toString(),
        )
        requestKeyframe()

        if (keyframeFuture == null) {
            keyframeFuture = scheduler.scheduleAtFixedRate(
                { requestKeyframe() },
                5L,
                5L,
                TimeUnit.SECONDS,
            )
        }
    }

    private fun sendSystemConfig() {
        val dc = messageChannel ?: return
        sendText(
            dc,
            generateMessage(
                "/streaming/systemUi/configuration",
                JSONObject().apply {
                    put("version", JSONArray().put(0).put(2).put(0))
                    put("systemUis", JSONArray())
                },
            ),
        )
        sendText(
            dc,
            generateMessage(
                "/streaming/properties/clientappinstallidchanged",
                JSONObject().put("clientAppInstallId", UUID.randomUUID().toString()),
            ),
        )
        sendText(
            dc,
            generateMessage(
                "/streaming/characteristics/orientationchanged",
                JSONObject().put("orientation", 0),
            ),
        )
        sendText(
            dc,
            generateMessage(
                "/streaming/characteristics/touchinputenabledchanged",
                JSONObject().put("touchInputEnabled", false),
            ),
        )
        sendText(
            dc,
            generateMessage(
                "/streaming/characteristics/clientdevicecapabilities",
                JSONObject(),
            ),
        )
        sendText(
            dc,
            generateMessage(
                "/streaming/characteristics/dimensionschanged",
                JSONObject().apply {
                    put("horizontal", width)
                    put("vertical", height)
                    put("preferredWidth", width)
                    put("preferredHeight", height)
                    put("safeAreaLeft", 0)
                    put("safeAreaTop", 0)
                    put("safeAreaRight", width)
                    put("safeAreaBottom", height)
                    put("supportsCustomResolution", true)
                },
            ),
        )
    }

    private fun startInputLoop() {
        if (inputStarted) return
        val dc = inputChannel ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        inputStarted = true

        // 1. Send ClientMetadata packet first
        val metaBytes = InputPacketSerializer.buildClientMetadataPacket(
            sequence = sequence.incrementAndGet(),
            timestampMs = inputHandler.uptimeMs(),
            maxTouchpoints = 0,
        )
        sendBinary(dc, metaBytes)
        Log.i(TAG, "Sent input ClientMetadata — starting ${1000 / pollIntervalMs}Hz gamepad loop")

        // 2. Periodic gamepad state loop
        var lastFrame: GamepadFrame? = null
        var ticksSinceSend = 0
        inputLoopFuture = scheduler.scheduleAtFixedRate({
            val ch = inputChannel ?: return@scheduleAtFixedRate
            if (ch.state() != DataChannel.State.OPEN) return@scheduleAtFixedRate
            val cur = inputHandler.snapshot()
            ticksSinceSend++
            // Send immediately on any state change, or every ~500ms as keepalive
            if (cur != lastFrame || ticksSinceSend >= 30) {
                lastFrame = cur
                ticksSinceSend = 0
                val pkt = InputPacketSerializer.buildGamepadPacket(
                    sequence = sequence.incrementAndGet(),
                    timestampMs = inputHandler.uptimeMs(),
                    frame = cur,
                )
                sendBinary(ch, pkt)
            }
        }, 16L, pollIntervalMs, TimeUnit.MILLISECONDS)
    }

    private fun generateMessage(target: String, content: JSONObject): String {
        return JSONObject().apply {
            put("type", "Message")
            put("content", content.toString())
            put("id", UUID.randomUUID().toString())
            put("target", target)
            put("cv", "")
        }.toString()
    }

    private fun sendText(dc: DataChannel?, text: String) {
        if (dc == null || dc.state() != DataChannel.State.OPEN) return
        dc.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)), false))
    }

    private fun sendBinary(dc: DataChannel?, bytes: ByteArray) {
        if (dc == null || dc.state() != DataChannel.State.OPEN) return
        dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), true))
    }
}
