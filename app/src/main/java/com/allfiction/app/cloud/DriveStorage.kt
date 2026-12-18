package com.allfiction.app.cloud

import android.content.Context
import com.allfiction.app.upload.YouTubeAuth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 폰 ↔ 웹앱 사이의 파일 우체통: 사용자 본인 Google 드라이브의 `ALL Fiction` 폴더.
 *
 * ```
 * ALL Fiction/
 *   inbox/   폰이 올리는 원재료 (voice_*.m4a, frame_*.jpg). 웹앱이 처리 후 휴지통으로.
 *   outbox/  웹앱이 만든 결과 (manifest.json, voice_profile.json, 캐릭터 이미지). 폰이 내려받음.
 * ```
 *
 * 권한은 `drive.file` (이 앱이 만든 파일만 보임). 폰과 웹앱은 **같은 Google Cloud 프로젝트**의
 * OAuth 클라이언트를 써야 서로 만든 파일을 볼 수 있습니다.
 * 무거운 AI 처리는 전부 웹앱(PC)에서 하고, 폰은 올리고 내려받기만 합니다.
 */
class DriveStorage(context: Context) : SyncTransport {
    private val auth = YouTubeAuth(context)

    override val name: String = "Google 드라이브"
    override val ready: Boolean get() = auth.hasDrive

    private var rootId: String? = null
    private val folderIds = mutableMapOf<String, String>()

    // ───────────── 폴더 ─────────────

    /** `ALL Fiction/<name>` 폴더 id (없으면 만듦). 같은 이름이 여럿이면 가장 먼저 만든 것을 씁니다. */
    suspend fun folder(name: String): String {
        folderIds[name]?.let { return it }
        val root = root()
        val id = findFolder(name, root) ?: createFolder(name, root, mapOf("allfiction" to name))
        folderIds[name] = id
        return id
    }

    private suspend fun root(): String {
        rootId?.let { return it }
        val q = "mimeType='$FOLDER' and trashed=false and appProperties has { key='allfiction' and value='root' }"
        val id = query(q).firstOrNull()?.id ?: createFolder(ROOT_NAME, null, mapOf("allfiction" to "root"))
        rootId = id
        return id
    }

    private suspend fun findFolder(name: String, parent: String): String? =
        query("mimeType='$FOLDER' and trashed=false and name='${name}' and '$parent' in parents").firstOrNull()?.id

    private suspend fun createFolder(name: String, parent: String?, props: Map<String, String>): String {
        val meta = JSONObject().put("name", name).put("mimeType", FOLDER).put("appProperties", JSONObject(props))
        if (parent != null) meta.put("parents", org.json.JSONArray().put(parent))
        val res = request("POST", "$API/files?fields=id", meta.toString().toByteArray(), "application/json")
        return JSONObject(res).getString("id")
    }

    // ───────────── 파일 ─────────────

    override suspend fun list(folderName: String): List<RemoteFile> = query("trashed=false and '${folder(folderName)}' in parents")

    private suspend fun query(q: String): List<RemoteFile> {
        val out = mutableListOf<RemoteFile>()
        var page: String? = null
        do {
            val url = "$API/files?q=${enc(q)}&orderBy=createdTime&pageSize=1000&spaces=drive" +
                "&fields=${enc("nextPageToken,files(id,name,modifiedTime,size,appProperties)")}" +
                (page?.let { "&pageToken=${enc(it)}" } ?: "")
            val o = JSONObject(request("GET", url, null, null))
            val arr = o.optJSONArray("files")
            if (arr != null) for (i in 0 until arr.length()) {
                val f = arr.getJSONObject(i)
                val props = f.optJSONObject("appProperties")?.let { p -> p.keys().asSequence().associateWith { p.optString(it) } } ?: emptyMap()
                out += RemoteFile(f.getString("id"), f.optString("name"), f.optString("modifiedTime"), f.optString("size", "0").toLongOrNull() ?: 0, props)
            }
            page = o.optString("nextPageToken").takeIf { it.isNotBlank() }
        } while (page != null)
        return out
    }

    /** 파일 올리기 (이어 올리기 방식, 큰 파일도 OK) */
    override suspend fun upload(folderName: String, file: File, mime: String, props: Map<String, String>): String =
        withContext(Dispatchers.IO) {
            val meta = JSONObject().put("name", file.name)
                .put("parents", org.json.JSONArray().put(folder(folderName)))
                .put("appProperties", JSONObject(props))
            val token = auth.accessToken()
            val init = URL("$UPLOAD/files?uploadType=resumable&fields=id").openConnection() as HttpURLConnection
            val session = try {
                init.requestMethod = "POST"
                init.setRequestProperty("Authorization", "Bearer $token")
                init.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                init.setRequestProperty("X-Upload-Content-Type", mime)
                init.setRequestProperty("X-Upload-Content-Length", file.length().toString())
                init.doOutput = true
                init.outputStream.use { it.write(meta.toString().toByteArray()) }
                if (init.responseCode !in 200..299) throw IOException("드라이브 업로드 시작 실패 HTTP ${init.responseCode}")
                init.getHeaderField("Location") ?: throw IOException("업로드 주소 없음")
            } finally { init.disconnect() }

            val put = URL(session).openConnection() as HttpURLConnection
            try {
                put.requestMethod = "PUT"
                put.connectTimeout = 15_000
                put.readTimeout = 120_000
                put.setRequestProperty("Content-Type", mime)
                put.doOutput = true
                put.setFixedLengthStreamingMode(file.length())
                put.outputStream.use { out -> file.inputStream().use { it.copyTo(out, 256 * 1024) } }
                val code = put.responseCode
                val body = (if (code in 200..299) put.inputStream else put.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
                if (code !in 200..299) throw IOException("드라이브 업로드 실패 HTTP $code ${body.take(160)}")
                JSONObject(body).getString("id")
            } finally { put.disconnect() }
        }

    override suspend fun put(folderName: String, name: String, bytes: ByteArray, mime: String) {
        val existing = list(folderName).firstOrNull { it.name == name }
        if (existing != null) {
            request("PATCH", "$UPLOAD/files/${existing.id}?uploadType=media", bytes, mime)
        } else {
            val dir = File(System.getProperty("java.io.tmpdir") ?: "/data/local/tmp", "put_${System.nanoTime()}").apply { mkdirs() }
            val f = File(dir, name)
            try {
                f.writeBytes(bytes)
                upload(folderName, f, mime, emptyMap())
            } finally { dir.deleteRecursively() }
        }
    }

    override suspend fun download(fileId: String, dest: File): File = withContext(Dispatchers.IO) {
        val conn = open("GET", "$API/files/$fileId?alt=media")
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("드라이브 내려받기 실패 HTTP $code")
            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, dest.name + ".part")
            conn.inputStream.use { inp -> tmp.outputStream().use { inp.copyTo(it, 256 * 1024) } }
            if (!tmp.renameTo(dest)) { tmp.copyTo(dest, overwrite = true); tmp.delete() }
            dest
        } finally { conn.disconnect() }
    }

    override suspend fun downloadText(fileId: String): String = withContext(Dispatchers.IO) {
        val conn = open("GET", "$API/files/$fileId?alt=media")
        try {
            if (conn.responseCode !in 200..299) throw IOException("드라이브 읽기 실패 HTTP ${conn.responseCode}")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally { conn.disconnect() }
    }

    // ───────────── HTTP ─────────────

    private suspend fun open(method: String, url: String): HttpURLConnection {
        val token = auth.accessToken()
        return (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("Authorization", "Bearer $token")
        }
    }

    private suspend fun request(method: String, url: String, body: ByteArray?, contentType: String?): String = withContext(Dispatchers.IO) {
        val conn = open(method, url)
        try {
            if (body != null) {
                conn.doOutput = true
                contentType?.let { conn.setRequestProperty("Content-Type", it) }
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw IOException("드라이브 HTTP $code ${text.take(160)}")
            text
        } finally { conn.disconnect() }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    companion object {
        const val ROOT_NAME = "ALL Fiction"
        private const val FOLDER = "application/vnd.google-apps.folder"
        private const val API = "https://www.googleapis.com/drive/v3"
        private const val UPLOAD = "https://www.googleapis.com/upload/drive/v3"
    }
}
