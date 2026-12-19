package com.xcloudtv.input

import android.os.Process
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class InputMetrics(
    val packetsSent: Long,
    val rumblePacketsReceived: Long,
    val lastDispatchUs: Long,
)

/**
 * Coordinates xCloud's `message`, `control`, and `input` WebRTC DataChannels:
 * 1. Sends `messageV1` Handshake on `message` channel open.
 * 2. On `HandshakeAck`, authorizes `control`, announces gamepad 0, sends screen dimensions,
 *    and enables event-driven binary `input` dispatch (0ms delay on button presses, 8ms coalesce
 *    on analog stick moves, 500ms keepalive when idle).
 */
class ControlAndMessageChannels(
    private val width: Int,
    private val height: Int,
    private val inputHandler: GamepadInputHandler,
    private val analogMinIntervalMs: Long = 8L, // max 125 Hz analog sends, 0ms delay on buttons
) {
    companion object {
        private const val TAG = "XCloudChannels"
        private const val CONTROL_ACCESS_KEY = "4BDB3609-C1F1-4195-9B37-FEFF45DA8B8E"
        private const val ACTIVE_HEARTBEAT_MS = 16L // 60 Hz continuous updates while stick/button is held
        private const val IDLE_KEEPALIVE_MS = 500L  // 2 Hz when controller is completely neutral
        // Minimum hold window for L3/R3 stick clicks so a Wi-Fi TCP burst compressing DOWN+UP
        // into <16ms never slips between two 60 Hz game ticks (e.g. Battlefield sprint toggle).
        private const val MIN_THUMB_CLICK_HOLD_MS = 40L
    }

    private var messageChannel: DataChannel? = null
    private var controlChannel: DataChannel? = null
    private var inputChannel: DataChannel? = null

    private val sequence = AtomicInteger(0)
    private val packetsSent = AtomicLong(0)
    private val rumblePacketsReceived = AtomicLong(0)
    private val lastDispatchUs = AtomicLong(0)
    private val rumbleController = GamepadRumbleController()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            r.run()
        }, "xcloud-input-tx")
    }
    private var keepaliveFuture: ScheduledFuture<*>? = null
    private val analogFlushScheduled = AtomicBoolean(false)
    private val leftThumbReleaseScheduled = AtomicBoolean(false)
    private val rightThumbReleaseScheduled = AtomicBoolean(false)
    @Volatile
    private var lastSendElapsedMs = 0L
    @Volatile
    private var leftThumbHoldUntilMs = 0L
    @Volatile
    private var rightThumbHoldUntilMs = 0L
    @Volatile
    private var lastSentLeftThumb = false
    @Volatile
    private var lastSentRightThumb = false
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
                    rumblePacketsReceived.incrementAndGet()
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

    /**
     * Sends a brief Xbox Guide (Nexus) button tap so users can open the native Xbox Guide
     * to save or quit cleanly inside the game even on remotes/pads without a Nexus button.
     */
    fun sendXboxGuideTap() {
        if (!inputStarted) return
        scheduler.execute {
            val base = inputHandler.snapshot()
            transmitFrame(base.copy(nexus = true))
        }
        scheduler.schedule({
            transmitFrame(inputHandler.snapshot().copy(nexus = false))
        }, 120L, TimeUnit.MILLISECONDS)
    }

    fun getInputMetrics(): InputMetrics = InputMetrics(
        packetsSent = packetsSent.get(),
        rumblePacketsReceived = rumblePacketsReceived.get(),
        lastDispatchUs = lastDispatchUs.get(),
    )

    fun close() {
        inputHandler.setStateChangeListener(null)
        keepaliveFuture?.cancel(true)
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
        // Request a single initial keyframe on connect (avoiding periodic I-frame spikes every 5s)
        requestKeyframe()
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
        Log.i(TAG, "Sent input ClientMetadata — event-driven gamepad dispatch active (0ms button / ${analogMinIntervalMs}ms analog)")

        // 2. Event-driven immediate dispatch (0ms latency on button presses, 8ms coalesce on stick moves)
        inputHandler.setStateChangeListener { frame, immediate ->
            val eventNano = System.nanoTime()
            if (immediate) {
                scheduler.execute { transmitFrameWithThumbHold(frame, eventNano) }
            } else {
                val elapsed = SystemClock.elapsedRealtime() - lastSendElapsedMs
                if (elapsed >= analogMinIntervalMs) {
                    scheduler.execute { transmitFrameWithThumbHold(inputHandler.snapshot(), eventNano) }
                } else if (analogFlushScheduled.compareAndSet(false, true)) {
                    val delay = (analogMinIntervalMs - elapsed).coerceAtLeast(1L)
                    scheduler.schedule({
                        analogFlushScheduled.set(false)
                        transmitFrameWithThumbHold(inputHandler.snapshot(), eventNano)
                    }, delay, TimeUnit.MILLISECONDS)
                }
            }
        }

        // 3. 60 Hz active heartbeat while any stick/button/trigger is held (prevents 500ms silence
        //    during steady full-forward sprinting), dropping to 500ms only when completely neutral.
        keepaliveFuture = scheduler.scheduleAtFixedRate({
            val snap = inputHandler.snapshot()
            val nowMs = SystemClock.elapsedRealtime()
            val idleMs = nowMs - lastSendElapsedMs
            val holdPending = nowMs < leftThumbHoldUntilMs || nowMs < rightThumbHoldUntilMs
            val targetInterval = if (snap.isActive() || holdPending) ACTIVE_HEARTBEAT_MS else IDLE_KEEPALIVE_MS
            if (idleMs >= targetInterval) {
                transmitFrameWithThumbHold(snap)
            }
        }, ACTIVE_HEARTBEAT_MS, ACTIVE_HEARTBEAT_MS, TimeUnit.MILLISECONDS)
    }

    private fun transmitFrameWithThumbHold(rawFrame: GamepadFrame, eventNano: Long = 0L) {
        val nowMs = SystemClock.elapsedRealtime()
        var effective = rawFrame

        if (rawFrame.leftThumb && !lastSentLeftThumb) {
            leftThumbHoldUntilMs = nowMs + MIN_THUMB_CLICK_HOLD_MS
        }
        if (rawFrame.rightThumb && !lastSentRightThumb) {
            rightThumbHoldUntilMs = nowMs + MIN_THUMB_CLICK_HOLD_MS
        }

        if (!rawFrame.leftThumb && nowMs < leftThumbHoldUntilMs) {
            effective = effective.copy(leftThumb = true)
            if (leftThumbReleaseScheduled.compareAndSet(false, true)) {
                val remaining = (leftThumbHoldUntilMs - nowMs).coerceAtLeast(1L)
                scheduler.schedule({
                    leftThumbReleaseScheduled.set(false)
                    transmitFrameWithThumbHold(inputHandler.snapshot())
                }, remaining, TimeUnit.MILLISECONDS)
            }
        }
        if (!rawFrame.rightThumb && nowMs < rightThumbHoldUntilMs) {
            effective = effective.copy(rightThumb = true)
            if (rightThumbReleaseScheduled.compareAndSet(false, true)) {
                val remaining = (rightThumbHoldUntilMs - nowMs).coerceAtLeast(1L)
                scheduler.schedule({
                    rightThumbReleaseScheduled.set(false)
                    transmitFrameWithThumbHold(inputHandler.snapshot())
                }, remaining, TimeUnit.MILLISECONDS)
            }
        }

        lastSentLeftThumb = effective.leftThumb
        lastSentRightThumb = effective.rightThumb
        transmitFrame(effective, eventNano)
    }

    private fun transmitFrame(frame: GamepadFrame, eventNano: Long = 0L) {
        val ch = inputChannel ?: return
        if (ch.state() != DataChannel.State.OPEN) return
        lastSendElapsedMs = SystemClock.elapsedRealtime()
        val pkt = InputPacketSerializer.buildGamepadPacket(
            sequence = sequence.incrementAndGet(),
            timestampMs = inputHandler.uptimeMs(),
            frame = frame,
        )
        sendBinary(ch, pkt)
        packetsSent.incrementAndGet()
        if (eventNano > 0L) {
            lastDispatchUs.set((System.nanoTime() - eventNano) / 1000L)
        }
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
