package com.xcloudtv.telemetry

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Zero-overhead localhost-only HTTP telemetry server (127.0.0.1:27191, reachable only via
 * `adb forward tcp:27191 tcp:27191`). Sleeps in ServerSocket.accept() at 0% CPU when idle.
 *
 * Endpoints:
 *   GET  /metrics         -> full live WebRTC video/audio/ICE, input TX, heap & thermal JSON snapshot
 *   POST /keyframe        -> triggers an immediate videoKeyframeRequested on the control channel
 *   POST /hud/on          -> shows the on-screen HUD
 *   POST /hud/off         -> hides the on-screen HUD (direct HWC overlay)
 *   POST /audio/mac       -> switches audio output preference to Mac relay
 *   POST /audio/projector -> switches audio output preference to Projector / TV HDMI
 */
class TelemetryServer(
    private val context: Context,
    private val port: Int = DEFAULT_PORT,
    private val onRequestKeyframe: () -> Unit,
    private val onSetHudVisible: (Boolean) -> Unit,
    private val onForceStatsSample: ((() -> Unit) -> Unit)? = null,
    private val onSetAudioRoute: ((String) -> Unit)? = null,
    private val getAudioRoute: (() -> String)? = null,
) {
    companion object {
        private const val TAG = "XCloudTelemetry"
        const val DEFAULT_PORT = 27191
    }

    private val latestSnapshot = AtomicReference<JSONObject>(JSONObject())
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var thread: Thread? = null

    fun updateSnapshot(json: JSONObject) {
        latestSnapshot.set(json)
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({
            try {
                val ss = ServerSocket(port, 4, InetAddress.getByName("127.0.0.1"))
                serverSocket = ss
                Log.i(TAG, "Telemetry listening on 127.0.0.1:$port")
                while (running.get()) {
                    val client = try {
                        ss.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    handleClient(client)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Telemetry server stopped: ${t.message}")
            }
        }, "xcloud-telemetry").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 1500
            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
            val reqLine = reader.readLine() ?: return
            val parts = reqLine.split(" ")
            val method = parts.getOrNull(0).orEmpty()
            val path = parts.getOrNull(1).orEmpty().substringBefore("?")

            val body = when {
                method == "GET" && path == "/metrics" -> {
                    // Trigger an on-demand WebRTC stats refresh if HUD polling is paused
                    val latch = java.util.concurrent.CountDownLatch(1)
                    val sampler = onForceStatsSample
                    if (sampler != null) {
                        sampler { latch.countDown() }
                        latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
                    }
                    buildEnrichedSnapshot().toString(2)
                }
                method == "POST" && path == "/keyframe" -> {
                    onRequestKeyframe()
                    """{"ok":true,"action":"keyframe"}"""
                }
                method == "POST" && path == "/hud/on" -> {
                    onSetHudVisible(true)
                    """{"ok":true,"hudVisible":true}"""
                }
                method == "POST" && path == "/hud/off" -> {
                    onSetHudVisible(false)
                    """{"ok":true,"hudVisible":false}"""
                }
                method == "POST" && path == "/audio/mac" -> {
                    onSetAudioRoute?.invoke("mac")
                    """{"ok":true,"audioRoute":"mac"}"""
                }
                method == "POST" && path == "/audio/projector" -> {
                    onSetAudioRoute?.invoke("projector")
                    """{"ok":true,"audioRoute":"projector"}"""
                }
                else -> """{"error":"unknown_endpoint","endpoints":["GET /metrics","POST /keyframe","POST /hud/on","POST /hud/off","POST /audio/mac","POST /audio/projector"]}"""
            }

            val bytes = body.toByteArray(Charsets.UTF_8)
            val resp = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: application/json\r\n")
                append("Content-Length: ${bytes.size}\r\n")
                append("Connection: close\r\n\r\n")
            }
            val out = s.getOutputStream()
            out.write(resp.toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.flush()
        }
    }

    private fun buildEnrichedSnapshot(): JSONObject {
        val base = JSONObject(latestSnapshot.get().toString())
        val rt = Runtime.getRuntime()
        val javaUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)
        val javaMaxMb = rt.maxMemory() / (1024.0 * 1024.0)
        val nativeMb = Debug.getNativeHeapAllocatedSize() / (1024.0 * 1024.0)
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.currentThermalStatus ?: -1
            }.getOrDefault(-1)
        } else {
            -1
        }
        base.put("system", JSONObject().apply {
            put("timestampMs", System.currentTimeMillis())
            put("javaHeapUsedMb", "%.1f".format(javaUsedMb).toDouble())
            put("javaHeapMaxMb", "%.1f".format(javaMaxMb).toDouble())
            put("nativeHeapMb", "%.1f".format(nativeMb).toDouble())
            put("thermalStatus", thermal)
            getAudioRoute?.let { put("audioRoute", it()) }
        })
        return base
    }
}
