package com.allfiction.app.upload

import android.content.Context
import android.net.Uri
import com.allfiction.app.core.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

class TikTokAuthException(message: String) : Exception(message)

/**
 * TikTok 로그인 (Login Kit 웹 방식).
 *
 * TikTok 은 https 리다이렉트만 받으므로, 웹앱(GitHub Pages)의 `tiktok-callback.html` 이
 * 코드를 받아 `allfiction://tiktok?code=…` 로 이 앱을 다시 엽니다.
 * 권한은 `video.upload` (TikTok 앱의 받은편지함으로 '초안' 보내기). 심사 없이도 쓸 수 있고,
 * 사용자가 TikTok 앱에서 문구·공개 범위·AI 생성 표시를 확인하고 직접 게시합니다.
 */
class TikTokAuth(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("tiktok_tokens", Context.MODE_PRIVATE)
    private val settings get() = SettingsStore.get(appContext).current

    val isConnected: Boolean get() = !prefs.getString(KEY_REFRESH, null).isNullOrBlank()
    val configured: Boolean get() = settings.tiktokClientKey.isNotBlank() && settings.tiktokClientSecret.isNotBlank() && settings.tiktokRedirectUri.startsWith("https://")

    fun disconnect() = prefs.edit().clear().apply()

    /** 브라우저로 열 로그인 주소 */
    fun authorizeUrl(): Uri {
        val state = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_STATE, state).apply()
        return Uri.parse(AUTH_URL).buildUpon()
            .appendQueryParameter("client_key", settings.tiktokClientKey)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", SCOPE)
            .appendQueryParameter("redirect_uri", settings.tiktokRedirectUri)
            .appendQueryParameter("state", state)
            .build()
    }

    /** `allfiction://tiktok?code=…&state=…` 를 받아 토큰으로 바꿉니다 */
    suspend fun handleCallback(uri: Uri) = withContext(Dispatchers.IO) {
        uri.getQueryParameter("error")?.let { throw TikTokAuthException("TikTok 로그인 실패: ${uri.getQueryParameter("error_description") ?: it}") }
        val code = uri.getQueryParameter("code") ?: throw TikTokAuthException("TikTok 코드가 없어요")
        val state = uri.getQueryParameter("state")
        if (state == null || state != prefs.getString(KEY_STATE, null)) throw TikTokAuthException("로그인 확인값이 맞지 않아요. 다시 시도해 주세요.")
        val o = postForm(mapOf(
            "client_key" to settings.tiktokClientKey,
            "client_secret" to settings.tiktokClientSecret,
            "code" to code,
            "grant_type" to "authorization_code",
            "redirect_uri" to settings.tiktokRedirectUri,
        ))
        save(o)
        if (!o.optString("scope").contains("video.upload")) throw TikTokAuthException("video.upload 권한이 승인되지 않았어요")
    }

    suspend fun accessToken(): String = withContext(Dispatchers.IO) {
        val token = com.allfiction.app.core.SecureBox.decrypt(prefs.getString(KEY_ACCESS, null))
        if (token != null && System.currentTimeMillis() < prefs.getLong(KEY_EXPIRES, 0)) return@withContext token
        val refresh = com.allfiction.app.core.SecureBox.decrypt(prefs.getString(KEY_REFRESH, null)) ?: throw TikTokAuthException("TikTok 이 연결되어 있지 않아요")
        val o = try {
            postForm(mapOf(
                "client_key" to settings.tiktokClientKey,
                "client_secret" to settings.tiktokClientSecret,
                "grant_type" to "refresh_token",
                "refresh_token" to refresh,
            ))
        } catch (e: IOException) {
            throw TikTokAuthException("TikTok 로그인이 만료됐어요. 연동 탭에서 다시 연결해 주세요. (${e.message})")
        }
        save(o)   // refresh_token 은 바뀔 수 있어서 매번 저장
        o.getString("access_token")
    }

    private fun save(o: JSONObject) {
        if (o.optString("access_token").isBlank()) throw TikTokAuthException("TikTok 토큰 응답 오류: ${o.optString("error_description", o.toString().take(120))}")
        prefs.edit()
            .putString(KEY_ACCESS, com.allfiction.app.core.SecureBox.encrypt(o.getString("access_token")))
            .putLong(KEY_EXPIRES, System.currentTimeMillis() + (o.optLong("expires_in", 86_400) - 300) * 1000)
            .putString(KEY_REFRESH, o.optString("refresh_token").takeIf { it.isNotBlank() }?.let { com.allfiction.app.core.SecureBox.encrypt(it) } ?: prefs.getString(KEY_REFRESH, ""))
            .apply()
    }

    private fun postForm(form: Map<String, String>): JSONObject {
        val body = form.entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
        val conn = URL(TOKEN_URL).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000; conn.readTimeout = 20_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: "{}"
            if (code !in 200..299) throw IOException("HTTP $code ${text.take(160)}")
            return JSONObject(text)
        } finally { conn.disconnect() }
    }

    companion object {
        const val SCOPE = "video.upload"
        private const val AUTH_URL = "https://www.tiktok.com/v2/auth/authorize/"
        private const val TOKEN_URL = "https://open.tiktokapis.com/v2/oauth/token/"
        private const val KEY_ACCESS = "access"
        private const val KEY_REFRESH = "refresh"
        private const val KEY_EXPIRES = "expires"
        private const val KEY_STATE = "state"
    }
}

/** TikTok 받은편지함(초안)으로 영상 보내기 – Content Posting API `inbox/video/init` */
class TikTokClient(private val auth: TikTokAuth) {

    /** @return publish_id */
    suspend fun uploadToInbox(file: File): String = withContext(Dispatchers.IO) {
        val size = file.length()
        // 5MB 미만은 통째로, 그 이상은 10MB 조각 (마지막 조각이 남는 바이트를 흡수, 최대 128MB)
        val chunk = if (size < 5L * MB) size else minOf(10L * MB, size)
        val count = maxOf(1L, size / chunk)
        val init = JSONObject().put("source_info", JSONObject()
            .put("source", "FILE_UPLOAD").put("video_size", size).put("chunk_size", chunk).put("total_chunk_count", count))
        val res = api("$BASE/post/publish/inbox/video/init/", init)
        val data = res.getJSONObject("data")
        val publishId = data.getString("publish_id")
        val uploadUrl = data.getString("upload_url")
        RandomAccessFile(file, "r").use { raf ->
            for (i in 0 until count) {
                val first = i * chunk
                val last = if (i == count - 1) size - 1 else first + chunk - 1
                val len = (last - first + 1).toInt()
                val buf = ByteArray(len)
                raf.seek(first); raf.readFully(buf)
                val conn = URL(uploadUrl).openConnection() as HttpURLConnection
                try {
                    conn.requestMethod = "PUT"
                    conn.connectTimeout = 20_000; conn.readTimeout = 120_000
                    conn.doOutput = true
                    conn.setFixedLengthStreamingMode(len)
                    conn.setRequestProperty("Content-Type", "video/mp4")
                    conn.setRequestProperty("Content-Range", "bytes $first-$last/$size")
                    conn.outputStream.use { it.write(buf) }
                    val code = conn.responseCode
                    if (code != 201 && code != 206 && code !in 200..299) throw IOException("TikTok 조각 업로드 실패 HTTP $code")
                } finally { conn.disconnect() }
            }
        }
        publishId
    }

    private suspend fun api(url: String, body: JSONObject): JSONObject {
        val token = auth.accessToken()
        return withContext(Dispatchers.IO) {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 15_000; conn.readTimeout = 30_000
                conn.doOutput = true
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: "{}"
                val o = runCatching { JSONObject(text) }.getOrElse { JSONObject() }
                val err = o.optJSONObject("error")?.optString("code") ?: ""
                if (code !in 200..299 || (err.isNotBlank() && err != "ok")) {
                    val msg = o.optJSONObject("error")?.optString("message").orEmpty()
                    when (err) {
                        "spam_risk_too_many_pending_share" -> throw TikTokLimitException("TikTok 받은편지함에 게시 안 한 초안이 5개 쌓였어요. TikTok 앱에서 먼저 게시해 주세요.")
                        "access_token_invalid", "scope_not_authorized" -> throw TikTokAuthException("TikTok 다시 연결이 필요해요 ($err)")
                        else -> throw IOException("TikTok HTTP $code $err $msg".trim())
                    }
                }
                o
            } finally { conn.disconnect() }
        }
    }

    companion object {
        private const val BASE = "https://open.tiktokapis.com/v2"
        private const val MB = 1024L * 1024L
    }
}

class TikTokLimitException(message: String) : Exception(message)

/** TikTok 에 올릴 때 쓸 문구 (받은편지함 초안엔 문구가 안 붙어서 클립보드로 넘깁니다) */
object TikTokCaption {
    fun build(title: String, hashtags: List<String>): String = buildString {
        append(title)
        append("\n\n※ AI 보이스·AI 이미지를 더한 픽션 연출 (AI-generated)\n")
        append((hashtags + listOf("#AI생성", "#AIgenerated")).distinct().joinToString(" "))
    }
}
