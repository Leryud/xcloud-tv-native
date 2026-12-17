package com.xcloudtv.api

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class CloudTitle(
    val titleId: String,
    val productId: String,
    val name: String,
    val imageUrl: String = "",
    val isRecent: Boolean = false,
)

data class PlaySessionInfo(
    val sessionPath: String,
    val state: String,
)

data class RemoteIceCandidate(
    val candidate: String,
    val sdpMid: String,
    val sdpMLineIndex: Int,
)

class XCloudApiClient {
    companion object {
        private const val TAG = "XCloudApi"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun fetchTitles(
        host: String,
        gsToken: String,
        onPartial: ((List<CloudTitle>) -> Unit)? = null,
    ): List<CloudTitle> = withContext(Dispatchers.IO) {
        val recentRaw = runCatching { getJson("https://$host/v2/titles/mru?mr=25", gsToken) }.getOrNull()
        val recentPairs = extractTitlePairs(recentRaw, isRecent = true)

        // 1. Immediately resolve & emit recently played titles (< 1s)
        val recentMeta = resolveProductMetaFast(recentPairs.map { it.second })
        val recentTitles = recentPairs.map { (tid, pid) ->
            val meta = recentMeta[pid]
            CloudTitle(
                titleId = tid,
                productId = pid,
                name = meta?.first ?: tid,
                imageUrl = meta?.second.orEmpty(),
                isRecent = true,
            )
        }
        if (recentTitles.isNotEmpty()) {
            onPartial?.invoke(recentTitles)
        }

        // 2. Fetch full cloud catalog (up to 500 titles; lightweight RemoteLowJade0 stays ~200 KB total)
        val allRaw = runCatching { getJson("https://$host/v2/titles", gsToken) }.getOrNull()
        val seenProducts = recentPairs.map { it.second }.toMutableSet()
        val otherPairs = extractTitlePairs(allRaw, isRecent = false)
            .filter { seenProducts.add(it.second) }
            .take(500)

        val otherMeta = resolveProductMetaFast(otherPairs.map { it.second })
        val otherTitles = otherPairs.map { (tid, pid) ->
            val meta = otherMeta[pid]
            CloudTitle(
                titleId = tid,
                productId = pid,
                name = meta?.first ?: tid,
                imageUrl = meta?.second.orEmpty(),
                isRecent = false,
            )
        }.sortedBy { it.name.lowercase() }

        recentTitles + otherTitles
    }

    private fun extractTitlePairs(raw: JSONObject?, isRecent: Boolean): List<Pair<String, String>> {
        val arr = raw?.optJSONArray("results") ?: return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            val titleId = item.optString("titleId", "")
            val productId = item.optJSONObject("details")?.optString("productId", "").orEmpty()
            if (titleId.isNotBlank() && productId.isNotBlank()) {
                out.add(titleId to productId)
            }
        }
        return out
    }

    /**
     * Uses Xbox Game Pass's lightweight `RemoteLowJade0` hydration endpoint (~20 KB per 50 titles)
     * returning both `ProductTitle` and `Image_Tile` / `Image_Poster` CDN URLs.
     */
    private fun resolveProductMetaFast(productIds: List<String>): Map<String, Pair<String, String>> {
        val meta = mutableMapOf<String, Pair<String, String>>()
        for (chunk in productIds.chunked(50)) {
            if (chunk.isEmpty()) continue
            val payload = JSONObject().put("Products", JSONArray(chunk))
            val req = Request.Builder()
                .url("https://catalog.gamepass.com/products?market=US&language=en-us&hydration=RemoteLowJade0")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            runCatching {
                http.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val json = JSONObject(resp.body?.string().orEmpty())
                        val products = json.optJSONObject("Products") ?: return@use
                        val keys = products.keys()
                        while (keys.hasNext()) {
                            val pid = keys.next()
                            val p = products.optJSONObject(pid) ?: continue
                            val title = p.optString("ProductTitle", "").ifBlank { pid }
                            val rawUrl = p.optJSONObject("Image_Tile")?.optString("URL", "").orEmpty()
                                .ifBlank { p.optJSONObject("Image_Poster")?.optString("URL", "").orEmpty() }
                            val imgUrl = when {
                                rawUrl.startsWith("//") -> "https:$rawUrl?w=360&h=240&q=80&mode=crop"
                                rawUrl.startsWith("http") -> "$rawUrl?w=360&h=240&q=80&mode=crop"
                                else -> ""
                            }
                            meta[pid] = title to imgUrl
                        }
                    }
                }
            }.onFailure { Log.w(TAG, "GamePass catalog batch failed: ${it.message}") }
        }
        return meta
    }

    suspend fun startCloudSession(
        host: String,
        gsToken: String,
        titleId: String,
        width: Int,
        height: Int,
        locale: String = "en-US",
    ): PlaySessionInfo = withContext(Dispatchers.IO) {
        val deviceInfo = JSONObject().apply {
            put("appInfo", JSONObject().apply {
                put("env", JSONObject().apply {
                    put("clientAppId", "Microsoft.GamingApp")
                    put("clientAppType", "native")
                    put("clientAppVersion", "2203.1001.4.0")
                    put("clientSdkVersion", "8.5.2")
                    put("httpEnvironment", "prod")
                    put("sdkInstallId", "")
                })
            })
            put("dev", JSONObject().apply {
                put("hw", JSONObject().apply {
                    put("make", "Microsoft")
                    put("model", "Surface Pro")
                    put("sdktype", "native")
                })
                put("os", JSONObject().apply {
                    put("name", "Windows 11")
                    put("ver", "22631.2715")
                    put("platform", "desktop")
                })
                put("displayInfo", JSONObject().apply {
                    put("dimensions", JSONObject().apply {
                        put("widthInPixels", width)
                        put("heightInPixels", height)
                    })
                    put("pixelDensity", JSONObject().apply {
                        put("dpiX", 1)
                        put("dpiY", 1)
                    })
                })
            })
        }.toString()

        val payload = JSONObject().apply {
            put("titleId", titleId)
            put("systemUpdateGroup", "")
            put("clientSessionId", "")
            put("settings", JSONObject().apply {
                put("nanoVersion", "V3;WebrtcTransport.dll")
                put("enableTextToSpeech", false)
                put("highContrast", 0)
                put("locale", locale)
                put("useIceConnection", false)
                put("timezoneOffsetMinutes", 120)
                put("sdkType", "web")
                put("osName", "windows")
            })
            put("serverId", "")
            put("fallbackRegionNames", JSONArray())
        }

        val req = Request.Builder()
            .url("https://$host/v5/sessions/cloud/play")
            .header("Authorization", "Bearer $gsToken")
            .header("X-MS-Device-Info", deviceInfo)
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        http.newCall(req).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("startCloudSession failed (${resp.code}): $txt")
            val json = JSONObject(txt)
            PlaySessionInfo(
                sessionPath = json.getString("sessionPath").trimStart('/'),
                state = json.optString("state", "Provisioning"),
            )
        }
    }

    suspend fun waitForProvisioned(
        host: String,
        gsToken: String,
        sessionPath: String,
        fetchMsalTransferToken: suspend () -> String,
        onStatus: (String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        var msalSent = false
        while (true) {
            val json = getJson("https://$host/$sessionPath/state", gsToken)
            val state = json.optString("state", "")
            Log.d(TAG, "Session state: $state")
            when (state) {
                "Provisioned" -> return@withContext
                "ReadyToConnect" -> {
                    if (!msalSent) {
                        msalSent = true
                        onStatus("Authorizing cloud session (MSAL connect)...")
                        val lpt = fetchMsalTransferToken()
                        postJson(
                            "https://$host/$sessionPath/connect",
                            gsToken,
                            JSONObject().put("userToken", lpt),
                        )
                    } else {
                        onStatus("Finalizing cloud session...")
                    }
                }
                "Failed" -> {
                    val err = json.optJSONObject("errorDetails")?.optString("message", txtOrEmpty(json))
                    throw IOException("Cloud session failed: $err")
                }
                "WaitingForResources" -> {
                    val waitSec = json.optInt("waitingTimes", 0)
                    onStatus(if (waitSec > 0) "Waiting in queue (~${waitSec}s)..." else "Waiting for cloud blade...")
                }
                else -> onStatus("Provisioning ($state)...")
            }
            delay(1000L)
        }
    }

    suspend fun exchangeSdp(
        host: String,
        gsToken: String,
        sessionPath: String,
        offerSdp: String,
    ): String = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("messageType", "offer")
            put("sdp", offerSdp)
            put("configuration", JSONObject().apply {
                put("chatConfiguration", JSONObject().apply {
                    put("bytesPerSample", 2)
                    put("expectedClipDurationMs", 20)
                    put("format", JSONObject().apply {
                        put("codec", "opus")
                        put("container", "webm")
                    })
                    put("numChannels", 1)
                    put("sampleFrequencyHz", 24000)
                })
                put("chat", JSONObject().put("minVersion", 1).put("maxVersion", 1))
                put("control", JSONObject().put("minVersion", 1).put("maxVersion", 3))
                put("input", JSONObject().put("minVersion", 1).put("maxVersion", 8))
                put("message", JSONObject().put("minVersion", 1).put("maxVersion", 1))
            })
        }
        postJson("https://$host/$sessionPath/sdp", gsToken, payload)

        // Poll GET /sdp until 200 (204 means server still preparing answer)
        val result = pollUntil200("https://$host/$sessionPath/sdp", gsToken)
        val exchangeResp = JSONObject(result.getString("exchangeResponse"))
        val sdpAnswer = exchangeResp.optString("sdp", "")
        if (sdpAnswer.isBlank()) throw IOException("Empty SDP answer: $result")
        sdpAnswer
    }

    suspend fun exchangeIce(
        host: String,
        gsToken: String,
        sessionPath: String,
        candidate: String,
        sdpMid: String,
        sdpMLineIndex: Int,
    ): List<RemoteIceCandidate> = withContext(Dispatchers.IO) {
        val candObj = JSONObject().apply {
            put("candidate", candidate)
            put("sdpMid", sdpMid)
            put("sdpMLineIndex", sdpMLineIndex)
        }
        val payload = JSONObject().apply {
            put("messageType", "iceCandidate")
            put("candidate", candObj.toString())
        }
        postJson("https://$host/$sessionPath/ice", gsToken, payload)

        val result = pollUntil200("https://$host/$sessionPath/ice", gsToken, maxAttempts = 30)
        val exchangeRaw = result.optString("exchangeResponse", "[]")
        val list = mutableListOf<RemoteIceCandidate>()
        val arr = JSONArray(exchangeRaw)
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            val cStr = item.optString("candidate", "")
            if (cStr.isNotBlank() && cStr != "a=end-of-candidates") {
                list.add(
                    RemoteIceCandidate(
                        candidate = cStr,
                        sdpMid = item.optString("sdpMid", "0"),
                        sdpMLineIndex = item.optInt("sdpMLineIndex", 0),
                    )
                )
            }
        }
        list
    }

    suspend fun sendKeepalive(host: String, gsToken: String, sessionPath: String) = withContext(Dispatchers.IO) {
        runCatching {
            postJson("https://$host/$sessionPath/keepalive", gsToken, JSONObject())
        }.onFailure { Log.w(TAG, "Keepalive failed: ${it.message}") }
    }

    suspend fun stopSession(host: String, gsToken: String, sessionPath: String) = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("https://$host/$sessionPath")
                .header("Authorization", "Bearer $gsToken")
                .delete()
                .build()
            http.newCall(req).execute().close()
        }
    }

    private fun getJson(url: String, gsToken: String): JSONObject {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $gsToken")
            .header("Content-Type", "application/json")
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("GET $url failed (${resp.code}): $txt")
            return if (txt.isBlank()) JSONObject() else JSONObject(txt)
        }
    }

    private fun postJson(url: String, gsToken: String, payload: JSONObject) {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $gsToken")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        http.newCall(req).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("POST $url failed (${resp.code}): $txt")
        }
    }

    private suspend fun pollUntil200(url: String, gsToken: String, maxAttempts: Int = 60): JSONObject {
        repeat(maxAttempts) {
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $gsToken")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.code == 204) {
                    // Server still processing
                } else if (resp.isSuccessful) {
                    val txt = resp.body?.string().orEmpty()
                    if (txt.isNotBlank()) return JSONObject(txt)
                } else {
                    val txt = resp.body?.string().orEmpty()
                    throw IOException("Poll $url failed (${resp.code}): $txt")
                }
            }
            delay(500L)
        }
        throw IOException("Timed out polling $url")
    }

    private fun txtOrEmpty(json: JSONObject): String = json.toString()
}
