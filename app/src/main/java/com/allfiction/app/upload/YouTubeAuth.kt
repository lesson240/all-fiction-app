package com.allfiction.app.upload

import android.content.Context
import com.allfiction.app.core.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** 다시 로그인해야 하는 상태 (토큰 철회·만료) */
class YouTubeAuthException(message: String) : Exception(message)

/**
 * YouTube OAuth – ‘TV 및 입력 제한 기기’ 흐름(Device Authorization).
 *
 * 휴대폰에서 코드를 받아 PC/휴대폰 브라우저의 google.com/device 에 입력하면 연결됩니다.
 * 이 흐름은 `youtube.upload` 범위를 허용하지 않아 `youtube` 범위를 씁니다(업로드 포함).
 * Refresh Token 을 저장해 두고 Access Token 이 만료되면 자동으로 갱신합니다.
 */
class YouTubeAuth(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("youtube_tokens", Context.MODE_PRIVATE)
    private val settings = SettingsStore.get(appContext)

    data class DeviceCode(
        val deviceCode: String,
        val userCode: String,
        val verificationUrl: String,
        val expiresInSec: Int,
        val intervalSec: Int,
    )

    val isConnected: Boolean get() = !prefs.getString(KEY_REFRESH, null).isNullOrBlank()

    /** 드라이브 권한까지 받은 연결인지 (0.3.x 에서 유튜브만 연결했다면 다시 연결해야 함) */
    val hasDrive: Boolean get() = isConnected && prefs.getString(KEY_SCOPE, "").orEmpty().contains(DRIVE_SCOPE)

    fun disconnect() {
        prefs.edit().clear().apply()
    }

    suspend fun startDeviceFlow(): DeviceCode = withContext(Dispatchers.IO) {
        val s = settings.current
        require(s.youtubeClientId.isNotBlank()) { "클라이언트 ID 가 비어 있어요" }
        val o = postForm(DEVICE_URL, mapOf("client_id" to s.youtubeClientId, "scope" to SCOPE))
        DeviceCode(
            deviceCode = o.getString("device_code"),
            userCode = o.getString("user_code"),
            verificationUrl = o.optString("verification_url", o.optString("verification_uri", "https://www.google.com/device")),
            expiresInSec = o.optInt("expires_in", 1800),
            intervalSec = o.optInt("interval", 5),
        )
    }

    /** 사용자가 브라우저에서 승인할 때까지 기다립니다. 성공하면 true. */
    suspend fun pollForToken(code: DeviceCode): Boolean = withContext(Dispatchers.IO) {
        val s = settings.current
        var interval = code.intervalSec.coerceAtLeast(5)
        val deadline = System.currentTimeMillis() + code.expiresInSec * 1000L
        while (System.currentTimeMillis() < deadline) {
            delay(interval * 1000L)
            // 브라우저로 넘어간 사이 잠깐 인터넷이 끊겨도(주소를 못 찾음 등) 실패로 끝내지 않고 다시 시도
            val (status, o) = try {
                postFormRaw(
                TOKEN_URL,
                mapOf(
                    "client_id" to s.youtubeClientId,
                    "client_secret" to s.youtubeClientSecret,
                    "device_code" to code.deviceCode,
                    "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
                ),
                )
            } catch (e: java.io.IOException) {
                continue
            }
            if (status in 200..299) {
                saveTokens(o)
                return@withContext true
            }
            when (o.optString("error")) {
                "authorization_pending" -> Unit
                "slow_down" -> interval += 5
                "access_denied" -> throw YouTubeAuthException("연결을 거부했어요.")
                "expired_token" -> throw YouTubeAuthException("코드가 만료됐어요. 다시 연결해 주세요.")
                else -> throw YouTubeAuthException("연결 실패: ${o.optString("error_description", o.optString("error"))}")
            }
        }
        false
    }

    /** 유효한 Access Token (필요하면 갱신) */
    suspend fun accessToken(forceRefresh: Boolean = false): String = withContext(Dispatchers.IO) {
        val token = com.allfiction.app.core.SecureBox.decrypt(prefs.getString(KEY_ACCESS, null))
        val exp = prefs.getLong(KEY_EXPIRES, 0)
        if (!forceRefresh && token != null && System.currentTimeMillis() < exp - 60_000) return@withContext token
        val refresh = com.allfiction.app.core.SecureBox.decrypt(prefs.getString(KEY_REFRESH, null)) ?: throw YouTubeAuthException("YouTube 가 연결되어 있지 않아요.")
        val s = settings.current
        val (status, o) = postFormRaw(
            TOKEN_URL,
            mapOf(
                "client_id" to s.youtubeClientId,
                "client_secret" to s.youtubeClientSecret,
                "refresh_token" to refresh,
                "grant_type" to "refresh_token",
            ),
        )
        if (status !in 200..299) {
            if (o.optString("error") == "invalid_grant") {
                disconnect()
                throw YouTubeAuthException("YouTube 연결이 만료됐어요. 앱의 ‘연동’ 탭에서 다시 연결해 주세요.")
            }
            throw IOException("토큰 갱신 실패 HTTP $status")
        }
        saveTokens(o)
        o.getString("access_token")
    }

    private fun saveTokens(o: JSONObject) {
        prefs.edit().apply {
            putString(KEY_ACCESS, com.allfiction.app.core.SecureBox.encrypt(o.getString("access_token")))
            putLong(KEY_EXPIRES, System.currentTimeMillis() + o.optLong("expires_in", 3600) * 1000)
            o.optString("refresh_token").takeIf { it.isNotBlank() }?.let { putString(KEY_REFRESH, com.allfiction.app.core.SecureBox.encrypt(it)) }
            o.optString("scope").takeIf { it.isNotBlank() }?.let { putString(KEY_SCOPE, it) }
        }.apply()
    }

    private fun postForm(url: String, form: Map<String, String>): JSONObject {
        val (status, o) = postFormRaw(url, form)
        if (status !in 200..299) throw IOException("HTTP $status ${o.optString("error_description", o.optString("error"))}")
        return o
    }

    private fun postFormRaw(url: String, form: Map<String, String>): Pair<Int, JSONObject> {
        val body = form.entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: "{}"
            return code to runCatching { JSONObject(text) }.getOrElse { JSONObject() }
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val DEVICE_URL = "https://oauth2.googleapis.com/device/code"
        private const val TOKEN_URL = "https://oauth2.googleapis.com/token"
        /** 유튜브 업로드 + 드라이브 'ALL Fiction' 폴더(앱이 만든 파일만) – 웹앱과 파일을 주고받는 데 씁니다 */
        const val DRIVE_SCOPE = "https://www.googleapis.com/auth/drive.file"
        const val SCOPE = "https://www.googleapis.com/auth/youtube $DRIVE_SCOPE"
        private const val KEY_SCOPE = "scope"
        private const val KEY_ACCESS = "access"
        private const val KEY_REFRESH = "refresh"
        private const val KEY_EXPIRES = "expires"
    }
}
