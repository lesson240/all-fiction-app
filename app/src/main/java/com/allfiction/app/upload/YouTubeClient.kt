package com.allfiction.app.upload

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** 오늘 할당량 초과 → 내일 다시 */
class QuotaExceededException(message: String) : Exception(message)

/** YouTube Data API v3 (HTTP 직접 호출 – 무거운 Google 클라이언트 라이브러리 없이) */
class YouTubeClient(private val auth: YouTubeAuth) {

    data class Metadata(
        val title: String,
        val description: String,
        val tags: List<String>,
    )

    /**
     * 재개 가능(resumable) 업로드. 항상 **비공개(private)** 이고,
     * ‘변형·합성(AI) 콘텐츠 포함’(containsSyntheticMedia) 을 켜서 올립니다.
     * @return YouTube 영상 ID
     */
    suspend fun uploadPrivate(file: File, meta: Metadata): String = withContext(Dispatchers.IO) {
        try {
            uploadOnce(file, meta, auth.accessToken())
        } catch (e: UnauthorizedException) {
            uploadOnce(file, meta, auth.accessToken(forceRefresh = true))
        }
    }

    private class UnauthorizedException : Exception()

    private fun uploadOnce(file: File, meta: Metadata, token: String): String {
        val body = JSONObject()
            .put("snippet", JSONObject()
                .put("title", meta.title.take(100))
                .put("description", meta.description.take(4900))
                .put("tags", JSONArray(meta.tags.take(15)))
                .put("categoryId", "20")            // Gaming
                .put("defaultLanguage", "ko")
                .put("defaultAudioLanguage", "ko"))
            .put("status", JSONObject()
                .put("privacyStatus", "private")
                .put("selfDeclaredMadeForKids", false)
                .put("containsSyntheticMedia", true)
                .put("embeddable", true))

        // 1) 업로드 세션 열기
        val init = URL("$UPLOAD_URL?uploadType=resumable&part=snippet,status").openConnection() as HttpURLConnection
        val location = try {
            init.requestMethod = "POST"
            init.connectTimeout = 20_000
            init.readTimeout = 30_000
            init.doOutput = true
            init.setRequestProperty("Authorization", "Bearer $token")
            init.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            init.setRequestProperty("X-Upload-Content-Length", file.length().toString())
            init.setRequestProperty("X-Upload-Content-Type", "video/mp4")
            init.outputStream.use { it.write(body.toString().toByteArray()) }
            checkStatus(init)
            init.getHeaderField("Location") ?: throw IOException("업로드 주소를 받지 못했어요")
        } finally {
            init.disconnect()
        }

        // 2) 파일 전송
        val put = URL(location).openConnection() as HttpURLConnection
        try {
            put.requestMethod = "PUT"
            put.connectTimeout = 20_000
            put.readTimeout = 120_000
            put.doOutput = true
            put.setFixedLengthStreamingMode(file.length())
            put.setRequestProperty("Authorization", "Bearer $token")
            put.setRequestProperty("Content-Type", "video/mp4")
            put.outputStream.use { out -> file.inputStream().use { it.copyTo(out, 256 * 1024) } }
            checkStatus(put)
            val json = JSONObject(put.inputStream.bufferedReader().use { it.readText() })
            return json.getString("id")
        } finally {
            put.disconnect()
        }
    }

    /** 조회수 (48시간 성과 측정용). 실패하면 null */
    suspend fun viewCount(videoId: String): Long? = withContext(Dispatchers.IO) {
        runCatching {
            val conn = URL("$API_URL/videos?part=statistics&id=$videoId").openConnection() as HttpURLConnection
            try {
                conn.setRequestProperty("Authorization", "Bearer ${auth.accessToken()}")
                checkStatus(conn)
                val o = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                o.getJSONArray("items").getJSONObject(0).getJSONObject("statistics").optString("viewCount").toLongOrNull()
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun checkStatus(conn: HttpURLConnection) {
        val code = conn.responseCode
        if (code in 200..299) return
        val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
        when {
            code == 401 -> throw UnauthorizedException()
            code == 403 && (err.contains("quotaExceeded") || err.contains("uploadLimitExceeded") || err.contains("dailyLimitExceeded")) ->
                throw QuotaExceededException("YouTube 일일 한도 초과")
            code == 403 -> throw YouTubeAuthException("YouTube 권한 오류: ${err.take(200)}")
            else -> throw IOException("YouTube HTTP $code ${err.take(200)}")
        }
    }

    companion object {
        private const val UPLOAD_URL = "https://www.googleapis.com/upload/youtube/v3/videos"
        private const val API_URL = "https://www.googleapis.com/youtube/v3"
    }
}
