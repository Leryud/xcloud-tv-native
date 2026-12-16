package com.xcloudtv.auth

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class DeviceCodeResponse(
    val userCode: String,
    val deviceCode: String,
    val verificationUri: String,
    val expiresIn: Int,
    val interval: Int,
    val message: String,
)

data class CloudRegion(
    val name: String,
    val baseUri: String,
    val isDefault: Boolean,
)

data class XCloudSessionAuth(
    val gsToken: String,
    val host: String,
    val regions: List<CloudRegion>,
    val expiresAtMs: Long,
)

class AuthRepository(context: Context) {
    companion object {
        private const val TAG = "XCloudAuth"
        private const val CLIENT_ID = "1f907974-e22b-4810-a9de-d9647380c97e"
        private const val SCOPE = "xboxlive.signin openid profile offline_access"
        private const val PREFS_NAME = "xcloud_tv_auth"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_SELECTED_REGION = "selected_region_host"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    fun hasSavedRefreshToken(): Boolean = !prefs.getString(KEY_REFRESH_TOKEN, null).isNullOrBlank()

    fun getPreferredRegionHost(): String? = prefs.getString(KEY_SELECTED_REGION, null)

    fun setPreferredRegionHost(host: String?) {
        prefs.edit().apply {
            if (host.isNullOrBlank()) remove(KEY_SELECTED_REGION) else putString(KEY_SELECTED_REGION, host)
        }.apply()
    }

    fun clearAuth() {
        prefs.edit().remove(KEY_REFRESH_TOKEN).apply()
    }

    /**
     * Exchanges the saved MSA refresh token for the short-lived MSAL console/cloud transfer token (LPT)
     * required by xCloud's `/v5/sessions/cloud/{id}/connect` when a session enters `ReadyToConnect`.
     */
    suspend fun getMsalTransferToken(): String = withContext(Dispatchers.IO) {
        val refreshToken = prefs.getString(KEY_REFRESH_TOKEN, null)
            ?: throw IOException("No saved refresh token for MSAL transfer.")
        val body = FormBody.Builder()
            .add("client_id", CLIENT_ID)
            .add("scope", "service::http://Passport.NET/purpose::PURPOSE_XBOX_CLOUD_CONSOLE_TRANSFER_TOKEN")
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .build()
        val req = Request.Builder()
            .url("https://login.live.com/oauth20_token.srf")
            .post(body)
            .build()
        http.newCall(req).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("MSAL transfer token failed (${resp.code}): $txt")
            JSONObject(txt).getString("access_token")
        }
    }

    suspend fun startDeviceCodeAuth(): DeviceCodeResponse = withContext(Dispatchers.IO) {
        val body = FormBody.Builder()
            .add("client_id", CLIENT_ID)
            .add("scope", SCOPE)
            .build()
        val req = Request.Builder()
            .url("https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode")
            .post(body)
            .build()
        http.newCall(req).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Device code failed (${resp.code}): $txt")
            val json = JSONObject(txt)
            DeviceCodeResponse(
                userCode = json.getString("user_code"),
                deviceCode = json.getString("device_code"),
                verificationUri = json.optString("verification_uri", "https://microsoft.com/devicelogin"),
                expiresIn = json.optInt("expires_in", 900),
                interval = json.optInt("interval", 5),
                message = json.optString("message", ""),
            )
        }
    }

    suspend fun pollDeviceCodeAndLogin(deviceCode: DeviceCodeResponse): XCloudSessionAuth = withContext(Dispatchers.IO) {
        val deadline = System.currentTimeMillis() + deviceCode.expiresIn * 1000L
        var intervalMs = (deviceCode.interval.coerceAtLeast(2)) * 1000L

        while (System.currentTimeMillis() < deadline) {
            delay(intervalMs)
            val body = FormBody.Builder()
                .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                .add("client_id", CLIENT_ID)
                .add("device_code", deviceCode.deviceCode)
                .build()
            val req = Request.Builder()
                .url("https://login.microsoftonline.com/consumers/oauth2/v2.0/token")
                .post(body)
                .build()
            http.newCall(req).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val json = JSONObject(txt)
                    val accessToken = json.getString("access_token")
                    val refreshToken = json.optString("refresh_token", "")
                    if (refreshToken.isNotBlank()) {
                        prefs.edit().putString(KEY_REFRESH_TOKEN, refreshToken).apply()
                    }
                    return@withContext exchangeAccessTokenForXCloud(accessToken)
                }
                val err = runCatching { JSONObject(txt).optString("error") }.getOrDefault("")
                when (err) {
                    "authorization_pending" -> Unit
                    "slow_down" -> intervalMs += 2000L
                    else -> throw IOException("OAuth polling failed ($err): $txt")
                }
            }
        }
        throw IOException("Device code expired before sign-in completed.")
    }

    suspend fun refreshAndLogin(): XCloudSessionAuth = withContext(Dispatchers.IO) {
        val refreshToken = prefs.getString(KEY_REFRESH_TOKEN, null)
            ?: throw IOException("No saved refresh token.")
        val body = FormBody.Builder()
            .add("client_id", CLIENT_ID)
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .add("scope", SCOPE)
            .build()
        val req = Request.Builder()
            .url("https://login.microsoftonline.com/consumers/oauth2/v2.0/token")
            .header("Cache-Control", "no-store, must-revalidate, no-cache")
            .post(body)
            .build()
        http.newCall(req).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                if (resp.code == 400) clearAuth()
                throw IOException("Token refresh failed (${resp.code}): $txt")
            }
            val json = JSONObject(txt)
            val newRefresh = json.optString("refresh_token", "")
            if (newRefresh.isNotBlank()) {
                prefs.edit().putString(KEY_REFRESH_TOKEN, newRefresh).apply()
            }
            exchangeAccessTokenForXCloud(json.getString("access_token"))
        }
    }

    private fun exchangeAccessTokenForXCloud(msaAccessToken: String): XCloudSessionAuth {
        // 1. Xbox Live User Authenticate
        val xblPayload = JSONObject().apply {
            put("Properties", JSONObject().apply {
                put("AuthMethod", "RPS")
                put("RpsTicket", "d=$msaAccessToken")
                put("SiteName", "user.auth.xboxlive.com")
            })
            put("RelyingParty", "http://auth.xboxlive.com")
            put("TokenType", "JWT")
        }
        val xblReq = Request.Builder()
            .url("https://user.auth.xboxlive.com/user/authenticate")
            .header("x-xbl-contract-version", "1")
            .header("Origin", "https://www.xbox.com")
            .header("Referer", "https://www.xbox.com/")
            .post(xblPayload.toString().toRequestBody(JSON_MEDIA))
            .build()
        val userToken = http.newCall(xblReq).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("XBL auth failed (${resp.code}): $txt")
            JSONObject(txt).getString("Token")
        }

        // 2. XSTS Authorize for GSSV
        val xstsPayload = JSONObject().apply {
            put("Properties", JSONObject().apply {
                put("SandboxId", "RETAIL")
                put("UserTokens", JSONArray().put(userToken))
            })
            put("RelyingParty", "http://gssv.xboxlive.com/")
            put("TokenType", "JWT")
        }
        val xstsReq = Request.Builder()
            .url("https://xsts.auth.xboxlive.com/xsts/authorize")
            .header("x-xbl-contract-version", "1")
            .header("Origin", "https://www.xbox.com")
            .header("Referer", "https://www.xbox.com/")
            .post(xstsPayload.toString().toRequestBody(JSON_MEDIA))
            .build()
        val gssvXstsToken = http.newCall(xstsReq).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("XSTS GSSV auth failed (${resp.code}): $txt")
            JSONObject(txt).getString("Token")
        }

        // 3. Exchange for xCloud GSSV token (try xgpuweb first, fallback to xgpuwebf2p)
        return try {
            requestGsToken(gssvXstsToken, "xgpuweb")
        } catch (e: IOException) {
            Log.w(TAG, "xgpuweb failed (${e.message}), trying xgpuwebf2p")
            requestGsToken(gssvXstsToken, "xgpuwebf2p")
        }
    }

    private fun requestGsToken(xstsToken: String, offering: String): XCloudSessionAuth {
        val payload = JSONObject().apply {
            put("token", xstsToken)
            put("offeringId", offering)
        }
        val req = Request.Builder()
            .url("https://$offering.gssv-play-prod.xboxlive.com/v2/login/user")
            .header("x-gssv-client", "XboxComBrowser")
            .header("Cache-Control", "no-store, must-revalidate, no-cache")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        http.newCall(req).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("GSSV $offering login failed (${resp.code}): $txt")
            val json = JSONObject(txt)
            val gsToken = json.getString("gsToken")
            val durationSec = json.optLong("durationInSeconds", 3600L)
            val regions = mutableListOf<CloudRegion>()
            val regionsArr = json.optJSONObject("offeringSettings")?.optJSONArray("regions")
            if (regionsArr != null) {
                for (i in 0 until regionsArr.length()) {
                    val r = regionsArr.getJSONObject(i)
                    val baseUri = r.optString("baseUri", "").removePrefix("https://").trimEnd('/')
                    if (baseUri.isNotBlank()) {
                        regions.add(
                            CloudRegion(
                                name = r.optString("name", baseUri),
                                baseUri = baseUri,
                                isDefault = r.optBoolean("isDefault", false),
                            )
                        )
                    }
                }
            }
            val savedHost = getPreferredRegionHost()
            val chosenHost = regions.firstOrNull { it.baseUri == savedHost }?.baseUri
                ?: regions.firstOrNull { it.isDefault }?.baseUri
                ?: regions.firstOrNull()?.baseUri
                ?: "$offering.gssv-play-prod.xboxlive.com"

            return XCloudSessionAuth(
                gsToken = gsToken,
                host = chosenHost,
                regions = regions,
                expiresAtMs = System.currentTimeMillis() + durationSec * 1000L,
            )
        }
    }
}
