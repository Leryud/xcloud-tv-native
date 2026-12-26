package com.xcloudtv.audio

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket

enum class AudioRoute(val id: String, val label: String) {
    PROJECTOR("projector", "Projector"),
    MAC("mac", "Mac");

    fun toggled(): AudioRoute = if (this == PROJECTOR) MAC else PROJECTOR

    companion object {
        fun fromId(raw: String?): AudioRoute =
            values().firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: PROJECTOR
    }
}

data class AudioRouteApplyResult(
    val route: AudioRoute,
    val macRelayReachable: Boolean,
    val detail: String,
)

data class MacRelayStatus(
    val reachable: Boolean = false,
    val route: AudioRoute = AudioRoute.PROJECTOR,
    val vmRunning: Boolean = false,
    val usbPresent: Boolean = false,
    val usbHealthy: Boolean = false,
    val p2RelayRunning: Boolean = false,
) {
    fun shortBadge(): String = when {
        !reachable -> "Mac: Offline"
        usbHealthy -> "Mac: Ready"
        usbPresent && vmRunning -> "Mac: Starting P1..."
        usbPresent -> "Mac: USB Detected"
        else -> "Mac: Connected (No USB)"
    }
}

object AudioRouteProtocol {
    const val DEFAULT_HOST = "127.0.0.1"
    const val DEFAULT_PORT = 27192

    fun formatSetCommand(route: AudioRoute): String = "SET ${route.id}\n"

    fun parseReply(route: AudioRoute, replyLine: String?): AudioRouteApplyResult {
        val trimmed = replyLine?.trim().orEmpty()
        if (trimmed.startsWith("OK ", ignoreCase = true)) {
            val detail = if (route == AudioRoute.MAC) {
                "Audio routed to Mac"
            } else {
                "Audio on Projector"
            }
            return AudioRouteApplyResult(route = route, macRelayReachable = true, detail = detail)
        }
        return AudioRouteApplyResult(
            route = route,
            macRelayReachable = false,
            detail = if (trimmed.isEmpty()) "No response from Mac relay" else trimmed,
        )
    }

    fun parseStatusJson(raw: String?): MacRelayStatus {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return MacRelayStatus(reachable = false)
        return runCatching {
            val j = JSONObject(trimmed)
            MacRelayStatus(
                reachable = true,
                route = AudioRoute.fromId(j.optString("route", "projector")),
                vmRunning = j.optBoolean("vmRunning", false),
                usbPresent = j.optBoolean("usbPresent", false),
                usbHealthy = j.optBoolean("usbHealthy", false),
                p2RelayRunning = j.optBoolean("p2RelayRunning", false),
            )
        }.getOrDefault(MacRelayStatus(reachable = false))
    }
}

/**
 * Persists the user's preferred audio destination (Projector HDMI vs Mac companion relay)
 * and talks to the Mac `relay-supervisor.py` daemon over localhost TCP 127.0.0.1:27192
 * (tunneled via `adb reverse tcp:27192 tcp:27192`).
 *
 * Also supports querying live relay status (`STATUS_JSON`) and triggering a couch-side
 * 6-second Xbox USB/VM reconnect (`RECYCLE_USB`) right from the TV remote.
 */
class AudioRouteController(
    context: Context,
    private val host: String = AudioRouteProtocol.DEFAULT_HOST,
    private val port: Int = AudioRouteProtocol.DEFAULT_PORT,
) {
    companion object {
        private const val TAG = "XCloudAudioRoute"
        private const val PREFS_NAME = "xcloud_tv_audio_prefs"
        private const val KEY_ROUTE = "audio_route"
        private const val CONNECT_TIMEOUT_MS = 700
        private const val READ_TIMEOUT_MS = 1200
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getSavedRoute(): AudioRoute = AudioRoute.fromId(prefs.getString(KEY_ROUTE, AudioRoute.PROJECTOR.id))

    fun saveRoute(route: AudioRoute) {
        prefs.edit().putString(KEY_ROUTE, route.id).apply()
    }

    suspend fun setAndApplyRoute(route: AudioRoute): AudioRouteApplyResult {
        saveRoute(route)
        return sendRouteToMac(route)
    }

    suspend fun syncSavedRoute(): AudioRouteApplyResult = sendRouteToMac(getSavedRoute())

    suspend fun queryRelayStatus(): MacRelayStatus = withContext(Dispatchers.IO) {
        val reply = sendRawCommand("STATUS_JSON\n")
        AudioRouteProtocol.parseStatusJson(reply)
    }

    suspend fun recycleUsbController(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val reply = sendRawCommand("RECYCLE_USB\n")
        if (reply != null && reply.startsWith("OK", ignoreCase = true)) {
            true to "Reconnecting Xbox controller (~6s)..."
        } else {
            false to "Mac relay offline — check Mac daemon"
        }
    }

    private suspend fun sendRouteToMac(route: AudioRoute): AudioRouteApplyResult = withContext(Dispatchers.IO) {
        val reply = sendRawCommand(AudioRouteProtocol.formatSetCommand(route))
        if (reply != null) {
            val parsed = AudioRouteProtocol.parseReply(route, reply)
            Log.i(TAG, "Audio route -> ${route.id} (reply=$reply)")
            parsed
        } else {
            val fallbackMsg = if (route == AudioRoute.MAC) {
                "Mac relay offline — staying on Projector"
            } else {
                "Audio on Projector"
            }
            AudioRouteApplyResult(route = route, macRelayReachable = false, detail = fallbackMsg)
        }
    }

    private fun sendRawCommand(command: String): String? {
        return try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                sock.soTimeout = READ_TIMEOUT_MS
                val out = sock.getOutputStream()
                out.write(command.toByteArray(Charsets.UTF_8))
                out.flush()
                BufferedReader(InputStreamReader(sock.getInputStream())).readLine()
            }
        } catch (t: Throwable) {
            Log.d(TAG, "Mac relay unreachable on $host:$port (${t.message})")
            null
        }
    }
}
