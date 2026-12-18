package com.allfiction.app.core

import android.content.Context
import android.content.SharedPreferences
import com.allfiction.app.creative.AudioMixConfig
import com.allfiction.app.creative.CharacterWorldConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** 피크 감도 프리셋: 이동 평균(배경 소리) 대비 몇 dB 위로 튀어야 피크로 볼지 */
enum class SensitivityPreset(val label: String, val riseDb: Float, val description: String) {
    LOW("낮음", 12f, "큰 한타·연속 처치만"),
    NORMAL("보통", 9f, "추천"),
    HIGH("높음", 7.5f, "작은 교전도 많이 잡음"),
}

/** 녹화 품질 (발열·저장 공간과 화질 사이의 균형) */
enum class RecordingQuality(
    val label: String,
    /** 짧은 변 기준 해상도 (0 = 화면 원본) */
    val shortSide: Int,
    val fps: Int,
    val bitrate: Int,
    val description: String,
) {
    LOW("절약", 720, 30, 5_000_000, "720p · 30fps · 발열 가장 적음 (세로로 자르면 화질이 많이 떨어져요)"),
    BALANCED("균형", 1080, 24, 6_000_000, "1080p · 24fps · 추천, 발열 적음"),
    STANDARD("표준", 1080, 30, 10_000_000, "1080p · 30fps"),
    HIGH("고화질", 0, 60, 16_000_000, "원본 해상도 · 60fps · 발열 많음"),
}

/** 내부 오디오 캡처 대상 */
enum class AudioCaptureMode(val label: String) {
    ALL_GAME_MEDIA("게임·미디어 소리 전체 (검증됨)"),
    WILD_RIFT_ONLY("와일드 리프트 소리만 (UID 필터, 미검증)"),
}

/** TikTok 올리기 방식 */
enum class TikTokMode(val label: String, val description: String) {
    OFF("안 함", "유튜브에만 올려요"),
    SHARE("공유로 보내기", "개발자 등록 없이: 클립의 ‘틱톡으로 공유’ 버튼 → TikTok 편집 화면 (문구는 클립보드에 복사)"),
    INBOX("자동 초안 보내기", "TikTok 개발자 앱 필요: 업로드 때 TikTok 받은편지함으로 초안 전송 → TikTok 앱 알림에서 게시"),
}

data class AppSettings(
    val onboardingDone: Boolean = false,
    val world: CharacterWorldConfig = CharacterWorldConfig(),
    val mix: AudioMixConfig = AudioMixConfig(),
    val sensitivity: SensitivityPreset = SensitivityPreset.NORMAL,
    /** 피크 쿨다운 (초). 이 안에서 또 튀면 새 클립을 만들지 않고 강도만 갱신 */
    val cooldownSec: Int = 25,
    /** 판당 최종 렌더 클립 수 (3~5) */
    val clipsPerMatch: Int = 3,
    val quality: RecordingQuality = RecordingQuality.BALANCED,
    val captureMode: AudioCaptureMode = AudioCaptureMode.ALL_GAME_MEDIA,
    /** 동의 직후 와일드 리프트 자동 실행 */
    val autoLaunchGame: Boolean = true,
    /** 게임 후 자동 렌더 */
    val autoRender: Boolean = true,
    /** 렌더 후 자동 업로드 (YouTube 연결 시) */
    val autoUpload: Boolean = true,
    /** 단독 1클립 테스트 렌더 모드: 판당 1개만 렌더하고 업로드하지 않고 갤러리에 저장 */
    val testRenderMode: Boolean = false,
    /** 하루 업로드 상한 (1~6) */
    val dailyUploadCap: Int = 6,
    /** 하이라이트마다 내 챔피언 프레임을 뽑아 웹앱(실사 캐릭터 만들기)으로 보냄 */
    val collectChampionFrames: Boolean = true,
    /** 업로드한 완성본을 갤러리(Movies/ALLFiction)에 보관 – 틱톡 등 재업로드용 */
    val keepFinalInGallery: Boolean = false,
    /** 원본 하이라이트(30초) 보관 일수 – 이 기간엔 레시피로 원본 화질 그대로 다시 만들 수 있음 (0 = 업로드 즉시 삭제) */
    val rawRetentionDays: Int = 7,
    val tiktokMode: TikTokMode = TikTokMode.OFF,
    /** 앱을 열 때 지문·화면 잠금 확인 (녹화·렌더·업로드는 잠금과 상관없이 계속) */
    val appLock: Boolean = false,
    val tiktokClientKey: String = "",
    val tiktokClientSecret: String = "",
    /** TikTok 에 등록한 https 리다이렉트 (웹앱의 tiktok-callback.html 주소) */
    val tiktokRedirectUri: String = "",
    // 연동 (3단계)
    val youtubeClientId: String = "",
    val youtubeClientSecret: String = "",
    val geminiApiKey: String = "",
    val geminiModel: String = "gemini-flash-latest",
    val trendsJsonUrl: String = "",
    val supabaseUrl: String = "",
    val supabaseAnonKey: String = "",
    val episodeCounter: Int = 0,
)

/** SharedPreferences(JSON 1개) 기반 설정 저장소. 화면과 서비스가 같은 StateFlow 를 봅니다. */
class SettingsStore private constructor(private val prefs: SharedPreferences) {

    private val _state = MutableStateFlow(load())
    val state: StateFlow<AppSettings> = _state

    val current: AppSettings get() = _state.value

    fun update(block: (AppSettings) -> AppSettings) {
        _state.update(block)
        save(_state.value)
    }

    /** 설정 전체(키 포함)를 Keystore 로 암호화해 저장 */
    private fun save(s: AppSettings) {
        val json = toJson(s).toString()
        val stored = runCatching { SecureBox.encrypt(json) }.getOrElse { json }
        prefs.edit().putString(KEY_ENC, stored).remove(KEY).apply()
    }

    /** 에피소드 번호를 1 올리고 돌려줍니다. */
    @Synchronized
    fun nextEpisode(): Int {
        var n = 0
        update { n = it.episodeCounter + 1; it.copy(episodeCounter = n) }
        return n
    }

    private fun load(): AppSettings = try {
        val enc = prefs.getString(KEY_ENC, null)
        val json = if (enc != null) SecureBox.decrypt(enc) else prefs.getString(KEY, null)
        val s = json?.let { fromJson(JSONObject(it)) } ?: AppSettings()
        // 0.4.1 이하의 평문 설정은 암호화해서 옮겨 둡니다
        if (enc == null && json != null) save(s)
        s
    } catch (_: Exception) {
        AppSettings()
    }

    companion object {
        private const val KEY = "settings_v1"
        private const val KEY_ENC = "settings_v2_enc"
        @Volatile private var instance: SettingsStore? = null

        fun get(context: Context): SettingsStore = instance ?: synchronized(this) {
            instance ?: SettingsStore(
                context.applicationContext.getSharedPreferences("allfiction", Context.MODE_PRIVATE)
            ).also { instance = it }
        }

        private fun toJson(s: AppSettings) = JSONObject().apply {
            put("onboardingDone", s.onboardingDone)
            put("world", JSONObject().apply {
                put("presetId", s.world.presetId)
                put("characterCodename", s.world.characterCodename)
                put("organization", s.world.organization)
                put("cityKeywords", JSONArray(s.world.cityKeywords))
                put("personality", s.world.personality)
                put("synopsis", s.world.synopsis)
                put("hashtags", JSONArray(s.world.hashtags))
            })
            put("mix", JSONObject().apply {
                put("voiceProfileId", s.mix.voiceProfileId)
                put("voiceSpeed", s.mix.voiceSpeed.toDouble())
                put("voicePitch", s.mix.voicePitch.toDouble())
                put("radioFilterMix", s.mix.radioFilterMix.toDouble())
                put("bgmTrackId", s.mix.bgmTrackId)
                put("bgmBaseVolume", s.mix.bgmBaseVolume.toDouble())
                put("duckingAttenuation", s.mix.duckingAttenuation.toDouble())
                put("gameAudioVolume", s.mix.gameAudioVolume.toDouble())
                put("targetLufs", s.mix.targetLufs.toDouble())
            })
            put("sensitivity", s.sensitivity.name)
            put("cooldownSec", s.cooldownSec)
            put("clipsPerMatch", s.clipsPerMatch)
            put("quality", s.quality.name)
            put("qualityV2", true)
            put("captureMode", s.captureMode.name)
            put("autoLaunchGame", s.autoLaunchGame)
            put("autoRender", s.autoRender)
            put("autoUpload", s.autoUpload)
            put("testRenderMode", s.testRenderMode)
            put("dailyUploadCap", s.dailyUploadCap)
            put("collectChampionFrames", s.collectChampionFrames)
            put("keepFinalInGallery", s.keepFinalInGallery)
            put("rawRetentionDays", s.rawRetentionDays)
            put("tiktokMode", s.tiktokMode.name)
            put("appLock", s.appLock)
            put("tiktokClientKey", s.tiktokClientKey)
            put("tiktokClientSecret", s.tiktokClientSecret)
            put("tiktokRedirectUri", s.tiktokRedirectUri)
            put("youtubeClientId", s.youtubeClientId)
            put("youtubeClientSecret", s.youtubeClientSecret)
            put("geminiApiKey", s.geminiApiKey)
            put("geminiModel", s.geminiModel)
            put("trendsJsonUrl", s.trendsJsonUrl)
            put("supabaseUrl", s.supabaseUrl)
            put("supabaseAnonKey", s.supabaseAnonKey)
            put("episodeCounter", s.episodeCounter)
        }

        private fun JSONArray?.strings(): List<String>? =
            this?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } }

        private inline fun <reified E : Enum<E>> enumOr(value: String?, default: E): E =
            value?.let { v -> enumValues<E>().firstOrNull { it.name == v } } ?: default

        private fun fromJson(o: JSONObject): AppSettings {
            val d = AppSettings()
            val w = o.optJSONObject("world")
            val m = o.optJSONObject("mix")
            return AppSettings(
                onboardingDone = o.optBoolean("onboardingDone", false),
                world = if (w == null) d.world else CharacterWorldConfig(
                    presetId = w.optString("presetId", d.world.presetId),
                    characterCodename = w.optString("characterCodename", d.world.characterCodename),
                    organization = w.optString("organization", d.world.organization),
                    cityKeywords = w.optJSONArray("cityKeywords").strings() ?: d.world.cityKeywords,
                    personality = w.optString("personality", d.world.personality),
                    synopsis = w.optString("synopsis", d.world.synopsis),
                    hashtags = w.optJSONArray("hashtags").strings() ?: d.world.hashtags,
                ),
                mix = if (m == null) d.mix else AudioMixConfig(
                    voiceProfileId = m.optString("voiceProfileId", d.mix.voiceProfileId),
                    voiceSpeed = m.optDouble("voiceSpeed", d.mix.voiceSpeed.toDouble()).toFloat(),
                    voicePitch = m.optDouble("voicePitch", d.mix.voicePitch.toDouble()).toFloat(),
                    radioFilterMix = m.optDouble("radioFilterMix", d.mix.radioFilterMix.toDouble()).toFloat(),
                    bgmTrackId = m.optString("bgmTrackId", d.mix.bgmTrackId),
                    bgmBaseVolume = m.optDouble("bgmBaseVolume", d.mix.bgmBaseVolume.toDouble()).toFloat(),
                    duckingAttenuation = m.optDouble("duckingAttenuation", d.mix.duckingAttenuation.toDouble()).toFloat(),
                    gameAudioVolume = m.optDouble("gameAudioVolume", d.mix.gameAudioVolume.toDouble()).toFloat(),
                    targetLufs = m.optDouble("targetLufs", d.mix.targetLufs.toDouble()).toFloat(),
                ).normalized(),
                sensitivity = enumOr(o.optString("sensitivity"), d.sensitivity),
                cooldownSec = o.optInt("cooldownSec", d.cooldownSec).coerceIn(10, 60),
                clipsPerMatch = o.optInt("clipsPerMatch", d.clipsPerMatch).coerceIn(3, 5),
                // 0.4.1: 발열 때문에 기본값을 '균형'으로 바꿈 (이전 기본값 '표준'이던 사람도 한 번 옮김)
                quality = if (!o.optBoolean("qualityV2") && o.optString("quality") == "STANDARD") RecordingQuality.BALANCED
                    else enumOr(o.optString("quality"), d.quality),
                captureMode = enumOr(o.optString("captureMode"), d.captureMode),
                autoLaunchGame = o.optBoolean("autoLaunchGame", d.autoLaunchGame),
                autoRender = o.optBoolean("autoRender", d.autoRender),
                autoUpload = o.optBoolean("autoUpload", d.autoUpload),
                testRenderMode = o.optBoolean("testRenderMode", d.testRenderMode),
                dailyUploadCap = o.optInt("dailyUploadCap", d.dailyUploadCap).coerceIn(1, 6),
                collectChampionFrames = o.optBoolean("collectChampionFrames", d.collectChampionFrames),
                keepFinalInGallery = o.optBoolean("keepFinalInGallery", d.keepFinalInGallery),
                rawRetentionDays = o.optInt("rawRetentionDays", d.rawRetentionDays).coerceIn(0, 30),
                tiktokMode = enumOr(o.optString("tiktokMode"), d.tiktokMode),
                appLock = o.optBoolean("appLock", false),
                tiktokClientKey = o.optString("tiktokClientKey", ""),
                tiktokClientSecret = o.optString("tiktokClientSecret", ""),
                tiktokRedirectUri = o.optString("tiktokRedirectUri", ""),
                youtubeClientId = o.optString("youtubeClientId", ""),
                youtubeClientSecret = o.optString("youtubeClientSecret", ""),
                geminiApiKey = o.optString("geminiApiKey", ""),
                geminiModel = o.optString("geminiModel", d.geminiModel).ifBlank { d.geminiModel },
                trendsJsonUrl = o.optString("trendsJsonUrl", ""),
                supabaseUrl = o.optString("supabaseUrl", ""),
                supabaseAnonKey = o.optString("supabaseAnonKey", ""),
                episodeCounter = o.optInt("episodeCounter", 0),
            )
        }
    }
}
