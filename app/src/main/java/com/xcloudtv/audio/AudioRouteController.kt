package com.xcloudtv.audio

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
            detail = if (trimmed.isEmpty()) "No response from Mac audio daemon" else trimmed,
        )
    }
}

/**
 * Persists the user's preferred audio destination (Projector HDMI vs Mac companion relay)
 * and signals the Mac `audio-router.py` daemon over localhost TCP 127.0.0.1:27192
 * (tunneled via `adb reverse tcp:27192 tcp:27192`).
 *
 * When set to MAC, the Mac daemon streams low-latency Opus audio via scrcpy (automatically
 * muting TV/projector output). When set to PROJECTOR, the Mac daemon stops scrcpy so Android TV
 * restores HDMI/projector audio immediately — even mid-game with zero WebRTC interruption.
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
        private const val CONNECT_TIMEOUT_MS = 800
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

    private suspend fun sendRouteToMac(route: AudioRoute): AudioRouteApplyResult = withContext(Dispatchers.IO) {
        try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                sock.soTimeout = READ_TIMEOUT_MS
                val out = sock.getOutputStream()
                out.write(AudioRouteProtocol.formatSetCommand(route).toByteArray(Charsets.UTF_8))
                out.flush()
                val reply = BufferedReader(InputStreamReader(sock.getInputStream())).readLine()
                val parsed = AudioRouteProtocol.parseReply(route, reply)
                Log.i(TAG, "Audio route -> ${route.id} (reply=$reply)")
                parsed
            }
        } catch (t: Throwable) {
            Log.d(TAG, "Mac audio router unreachable on $host:$port (${t.message})")
            val fallbackMsg = if (route == AudioRoute.MAC) {
                "Mac audio daemon offline — staying on Projector"
            } else {
                "Audio on Projector"
            }
            AudioRouteApplyResult(route = route, macRelayReachable = false, detail = fallbackMsg)
        }
    }
}
