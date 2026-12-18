package com.allfiction.app.cloud

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.allfiction.app.core.AppPaths
import com.allfiction.app.core.SettingsStore
import com.allfiction.app.creative.CharacterWorldConfig
import com.allfiction.app.voice.ProsodyStats
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 웹앱 연동 상태 (화면 표시용) */
data class CloudSyncStatus(
    val pendingVoiceFiles: Int = 0,
    val pendingFrames: Int = 0,
    val voiceProfileName: String? = null,
    val characterName: String? = null,
    val lastMessage: String? = null,
)

/**
 * 폰 ↔ 웹앱 동기화.
 *
 * - push: 목소리 녹음·챔피언 프레임을 교환 창고 `inbox` 로 올리고, 성공하면 폰에서 지웁니다.
 * - pull: 교환 창고 `outbox/manifest.json` 을 읽어 바뀐 결과만 내려받습니다.
 *
 * manifest.json (웹앱이 씀):
 * ```json
 * { "schema": 1,
 *   "voiceProfile": { "file": "voice_profile.json", "updated": "2026-12-17T10:00:00Z" },
 *   "character": { "id": "c_123", "updated": "…",
 *                  "world": { "presetId": "…", "characterCodename": "…", "organization": "…", "cityKeywords": […],
 *                             "personality": "…", "synopsis": "…", "hashtags": […] },
 *                  "images": { "char_front": "c_123_char_front.png", "char_side": "…", "char_34": "…", "char_rear": "…",
 *                              "bg_alley": "…", "bg_console": "…", "bg_arena": "…" } } }
 * ```
 * voice_profile.json: `{ "name": "…", "medianF0": 180.0, "f0Range": 7.5, "syllablesPerSec": 4.2 }`
 * manifest 의 "timbre": `{ "file": "timbre.json", "updated": "…" }` → 음색 (voice/Timbre.kt, 본인·동의한 녹음만)
 */
class CloudSync(context: Context) {
    private val appContext = context.applicationContext
    private val paths = AppPaths(appContext)
    /** 교환 창고. 다른 저장소로 바꿀 때는 여기만 교체 */
    private val drive: SyncTransport = DriveStorage(appContext)
    private val prefs = appContext.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE)

    val driveReady: Boolean get() = drive.ready

    fun pendingVoice(): List<File> = paths.collectVoice.listFiles().orEmpty().filter { it.extension in AUDIO_EXT }.sortedBy { it.name }
    fun pendingFrames(): List<File> = paths.collectFrames.listFiles().orEmpty().filter { it.extension == "jpg" }.sortedBy { it.name }

    fun refreshStatus(message: String? = null) {
        _status.value = CloudSyncStatus(
            pendingVoiceFiles = pendingVoice().size,
            pendingFrames = pendingFrames().size,
            voiceProfileName = prefs.getString(KEY_VOICE_NAME, null),
            characterName = prefs.getString(KEY_CHAR_NAME, null),
            lastMessage = message ?: _status.value.lastMessage,
        )
    }

    /** @return 올린 파일 수 */
    suspend fun push(): Int {
        if (!drive.ready) return 0
        var n = 0
        for (f in pendingVoice()) {
            drive.upload(SyncTransport.INBOX, f, mimeOf(f), mapOf("kind" to "voice", "device" to "phone"))
            f.delete(); n++
        }
        for (f in pendingFrames()) {
            // 파일 이름: frame_<matchId>_<n>.jpg
            val match = f.nameWithoutExtension.removePrefix("frame_").substringBeforeLast('_')
            drive.upload(SyncTransport.INBOX, f, "image/jpeg", mapOf("kind" to "frame", "matchId" to match))
            f.delete(); n++
        }
        // 웹앱 홈에서 보이는 폰 상태 (작은 JSON 1개를 덮어씀)
        runCatching { drive.put(STATUS, "phone_status.json", phoneStatus().toString(2).toByteArray(), "application/json") }
            .onFailure { Log.w(TAG, "status", it) }
        for (f in paths.collectRecipes.listFiles().orEmpty().filter { it.extension == "json" }) {
            drive.upload(RECIPES, f, "application/json", mapOf("kind" to "recipe"))
            f.delete(); n++
        }
        return n
    }

    /** @return 새로 반영한 항목 설명 (없으면 빈 목록) */
    suspend fun pull(): List<String> {
        if (!drive.ready) return emptyList()
        val files = drive.list(SyncTransport.OUTBOX).associateBy { it.name }
        val manifestFile = files["manifest.json"] ?: return emptyList()
        val manifest = JSONObject(drive.downloadText(manifestFile.id))
        val applied = mutableListOf<String>()

        manifest.optJSONObject("voiceProfile")?.let { v ->
            val updated = v.optString("updated")
            val f = files[v.optString("file")]
            if (f != null && updated != prefs.getString(KEY_VOICE_VER, null)) {
                val json = JSONObject(drive.downloadText(f.id))
                parseProfile(json) ?: error("voice_profile.json 형식 오류")
                paths.voiceProfile.writeText(json.toString())
                val name = json.optString("name", "웹 학습 목소리")
                prefs.edit().putString(KEY_VOICE_VER, updated).putString(KEY_VOICE_NAME, name).apply()
                applied += "목소리 '$name'"
            }
        }

        manifest.optJSONObject("timbre")?.let { t ->
            val updated = t.optString("updated")
            val f = files[t.optString("file")]
            if (f != null && updated != prefs.getString(KEY_TIMBRE_VER, null)) {
                val json = JSONObject(drive.downloadText(f.id))
                val profile = com.allfiction.app.voice.Timbre.parseProfile(json) ?: error("timbre.json 형식 오류 (동의 확인 없음)")
                com.allfiction.app.voice.Timbre.profileFile(appContext).apply { parentFile?.mkdirs() }.writeText(json.toString())
                prefs.edit().putString(KEY_TIMBRE_VER, updated).apply()
                com.allfiction.app.voice.Timbre.refresh(appContext)
                applied += "음색 '${profile.name}'"
            }
        }

        manifest.optJSONObject("character")?.let { c ->
            val updated = c.optString("id") + "@" + c.optString("updated")
            if (updated != prefs.getString(KEY_CHAR_VER, null)) {
                val images = c.optJSONObject("images") ?: JSONObject()
                for (stem in images.keys()) {
                    if (stem !in ALLOWED_STEMS) continue
                    val f = files[images.optString(stem)] ?: continue
                    val ext = f.name.substringAfterLast('.', "png").lowercase()
                    // 같은 자리의 옛 이미지(다른 확장자 포함) 정리
                    paths.characters.listFiles()?.filter { it.nameWithoutExtension.equals(stem, true) }?.forEach { it.delete() }
                    drive.download(f.id, File(paths.characters, "$stem.$ext"))
                }
                c.optJSONObject("world")?.let { w ->
                    val world = parseWorld(w)
                    SettingsStore.get(appContext).update { it.copy(world = world) }
                    prefs.edit().putString(KEY_CHAR_NAME, world.characterCodename).apply()
                    applied += "캐릭터 '${world.characterCodename}'"
                }
                prefs.edit().putString(KEY_CHAR_VER, updated).apply()
            }
        }
        return applied
    }

    private suspend fun phoneStatus(): JSONObject {
        val dao = com.allfiction.app.data.AppDatabase.get(appContext).clipDao()
        val counts = JSONObject()
        dao.stateCounts().forEach { counts.put(it.state.name, it.count) }
        val s = SettingsStore.get(appContext).current
        val recent = JSONArray()
        dao.byState(com.allfiction.app.data.ClipState.UPLOADED).sortedByDescending { it.uploadedAt ?: 0 }.take(5).forEach {
            recent.put(JSONObject().put("title", it.title).put("youtubeVideoId", it.youtubeVideoId).put("uploadedAt", it.uploadedAt))
        }
        return JSONObject()
            .put("appVersion", com.allfiction.app.BuildConfigCompat.versionName(appContext))
            .put("device", android.os.Build.MODEL)
            .put("updatedAt", System.currentTimeMillis())
            .put("counts", counts)
            .put("recentUploads", recent)
            .put("quality", s.quality.label)
            .put("testRenderMode", s.testRenderMode)
            .put("world", s.world.characterCodename)
            .put("voiceProfile", prefs.getString(KEY_VOICE_NAME, null))
    }

    /** 드라이브를 안 쓸 때: 모은 파일을 Download/ALLFiction/collect 로 복사 (PC 로 옮겨 웹앱에 끌어다 놓기) */
    fun exportToDownloads(): Int {
        var n = 0
        for (f in pendingVoice() + pendingFrames()) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, f.name)
                    put(MediaStore.Downloads.MIME_TYPE, mimeOf(f))
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ALLFiction/collect")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val r = appContext.contentResolver
                val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: continue
                r.openOutputStream(uri)?.use { os -> f.inputStream().use { it.copyTo(os) } }
                values.clear(); values.put(MediaStore.Downloads.IS_PENDING, 0)
                r.update(uri, values, null, null)
                f.delete(); n++
            } catch (e: Exception) {
                Log.w(TAG, "export ${f.name}", e)
            }
        }
        return n
    }

    private fun mimeOf(f: File) = when (f.extension.lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "m4a", "aac" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "ogg" -> "audio/ogg"
        else -> "application/octet-stream"
    }

    companion object {
        private const val TAG = "CloudSync"
        /** 렌더 레시피 보관 폴더 (재편집·재업로드용, 파일당 수 KB) */
        const val RECIPES = "recipes"
        /** 폰 상태 파일 폴더 (웹앱 홈 카드용) */
        const val STATUS = "status"
        private const val KEY_VOICE_VER = "voice_ver"
        private const val KEY_VOICE_NAME = "voice_name"
        private const val KEY_CHAR_VER = "char_ver"
        private const val KEY_TIMBRE_VER = "timbre_ver"
        private const val KEY_CHAR_NAME = "char_name"
        val AUDIO_EXT = setOf("m4a", "aac", "mp3", "wav", "ogg")
        private val ALLOWED_STEMS = setOf("char_front", "char_side", "char_34", "char_rear", "bg_alley", "bg_console", "bg_arena")

        private val _status = MutableStateFlow(CloudSyncStatus())
        val status: StateFlow<CloudSyncStatus> = _status

        fun parseProfile(o: JSONObject): ProsodyStats? {
            val f0 = o.optDouble("medianF0", Double.NaN)
            val range = o.optDouble("f0Range", Double.NaN)
            val rate = o.optDouble("syllablesPerSec", Double.NaN)
            if (f0.isNaN() || f0 !in 50.0..600.0 || range.isNaN() || rate.isNaN() || rate <= 0) return null
            return ProsodyStats(f0.toFloat(), range.toFloat(), rate.toFloat())
        }

        fun parseWorld(w: JSONObject): CharacterWorldConfig {
            val d = CharacterWorldConfig()
            fun arr(a: JSONArray?) = a?.let { x -> (0 until x.length()).map { x.optString(it) }.filter { it.isNotBlank() } }
            return CharacterWorldConfig(
                presetId = w.optString("presetId", "web_custom").ifBlank { "web_custom" },
                characterCodename = w.optString("characterCodename", d.characterCodename).ifBlank { d.characterCodename },
                organization = w.optString("organization", d.organization),
                cityKeywords = arr(w.optJSONArray("cityKeywords"))?.takeIf { it.isNotEmpty() } ?: d.cityKeywords,
                personality = w.optString("personality", d.personality),
                synopsis = w.optString("synopsis", d.synopsis),
                hashtags = arr(w.optJSONArray("hashtags"))?.takeIf { it.isNotEmpty() } ?: d.hashtags,
            )
        }
    }
}
