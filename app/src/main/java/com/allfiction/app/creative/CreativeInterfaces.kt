package com.allfiction.app.creative

import java.io.File

/*
 * ALL Fiction 크리에이티브 확장 인터페이스 (Strategy Pattern).
 *
 * 보이스(VoiceProfileEngine) · 비주얼(VisualAssetGenerator) · 대본(ScriptGenerator)은
 * 모두 인터페이스로 분리되어 있어서, 나중에 커스텀 보이스 모델이나 I2V API 로
 * 구현체만 바꿔 끼우면 나머지 파이프라인은 그대로 동작합니다.
 */

// ───────────────────────── 오디오 믹스 설정 ─────────────────────────

/**
 * 보이스 · BGM 미세 조정 값. 범위를 벗어난 값은 [normalized] 로 잘라서 씁니다.
 *
 * @property voiceProfileId 보이스 프로필 ID ([VoiceProfiles] 참고)
 * @property voiceSpeed 말하기 속도 0.85 ~ 1.25
 * @property voicePitch 피치 배율 0.80 ~ 1.20 (= -20% ~ +20%)
 * @property radioFilterMix 무전기 필터 강도 0.0(원음) ~ 1.0(강한 무전기). 0 이면 필터를 아예 거치지 않습니다.
 * @property bgmTrackId BGM 트랙 ID (assets/bgm 의 파일 이름, 확장자 제외)
 * @property bgmBaseVolume BGM 기본 볼륨 0.0 ~ 1.0
 * @property duckingAttenuation 대사 구간 BGM 감쇠 깊이 0.20 ~ 0.80 (0.3 = 30% 줄임)
 * @property gameAudioVolume 인게임 원본 소리 볼륨 0.0 ~ 1.0
 * @property targetLufs 최종 라우드니스 목표 (쇼츠 표준 -14 LUFS)
 */
data class AudioMixConfig(
    val voiceProfileId: String = VoiceProfiles.AGENT_COLD_01,
    val voiceSpeed: Float = 1.0f,
    val voicePitch: Float = 1.0f,
    val radioFilterMix: Float = 0.75f,
    val bgmTrackId: String = "cyber_combat_01",
    val bgmBaseVolume: Float = 0.65f,
    val duckingAttenuation: Float = 0.30f,
    val gameAudioVolume: Float = 0.80f,
    val targetLufs: Float = -14f,
) {
    fun normalized(): AudioMixConfig = copy(
        voiceSpeed = voiceSpeed.coerceIn(SPEED_MIN, SPEED_MAX),
        voicePitch = voicePitch.coerceIn(PITCH_MIN, PITCH_MAX),
        radioFilterMix = radioFilterMix.coerceIn(0f, 1f),
        bgmBaseVolume = bgmBaseVolume.coerceIn(0f, 1f),
        duckingAttenuation = duckingAttenuation.coerceIn(DUCK_MIN, DUCK_MAX),
        gameAudioVolume = gameAudioVolume.coerceIn(0f, 1f),
        targetLufs = targetLufs.coerceIn(-24f, -9f),
    )

    companion object {
        const val SPEED_MIN = 0.85f
        const val SPEED_MAX = 1.25f
        const val PITCH_MIN = 0.80f
        const val PITCH_MAX = 1.20f
        const val DUCK_MIN = 0.20f
        const val DUCK_MAX = 0.80f
    }
}

/** 기본 제공 보이스 프로필. 실제 음색은 TTS 엔진 + 속도/피치/필터 조합으로 만듭니다. */
object VoiceProfiles {
    const val AGENT_COLD_01 = "agent_cold_01"
    const val OPERATOR_WARM_01 = "operator_warm_01"
    const val ROGUE_AI_01 = "rogue_ai_01"
    /** assets/voice_samples 의 참조 음성에서 억양만 배워 새 목소리로 바꾸는 프로필 */
    const val LEARNED_STYLE = "learned_style"

    data class Profile(
        val id: String,
        val label: String,
        val basePitch: Float,
        val baseSpeed: Float,
        val description: String,
    )

    val all = listOf(
        Profile(AGENT_COLD_01, "냉철한 요원", 0.92f, 0.98f, "낮고 단단한 톤, 짧게 끊는 말투"),
        Profile(OPERATOR_WARM_01, "작전 통제관", 1.05f, 1.02f, "또렷하고 차분한 무전 브리핑 톤"),
        Profile(ROGUE_AI_01, "폭주 AI", 1.12f, 1.08f, "높고 기계적인 톤, 빠른 말투"),
        Profile(LEARNED_STYLE, "학습 억양 → 새 목소리", 1.0f, 1.0f, "참조 음성의 억양·속도만 배우고 음색은 새로 바꿈"),
    )

    fun byId(id: String): Profile = all.firstOrNull { it.id == id } ?: all.first()
}

// ───────────────────────── 세계관 프리셋 ─────────────────────────

/**
 * 채널 전체에서 고정해 쓰는 세계관. 한 번 정해 두면 모든 쇼츠 대본·후속 단/장편극이
 * 같은 캐릭터와 배경을 공유합니다.
 */
data class CharacterWorldConfig(
    val presetId: String = "neon_syndicate",
    val characterCodename: String = "NOVA-7",
    val organization: String = "네온 신디케이트",
    val cityKeywords: List<String> = listOf("비 내리는 네온 골목", "홀로그램 전광판", "디스토피아 아레나"),
    val personality: String = "말수가 적고 냉철하지만 동료는 끝까지 지키는 요원",
    val synopsis: String = "기업 도시의 지하 아레나에서 살아남는 요원 NOVA-7의 기록",
    val hashtags: List<String> = listOf("#WildRift", "#Cyberpunk", "#SciFi", "#Shorts", "#ALLFiction"),
) {
    companion object {
        val presets = listOf(
            CharacterWorldConfig(),
            CharacterWorldConfig(
                presetId = "ghost_protocol",
                characterCodename = "GHOST",
                organization = "고스트 프로토콜",
                cityKeywords = listOf("폐쇄된 데이터 센터", "산성비 고가도로", "군용 드론 격납고"),
                personality = "농담을 즐기지만 임무 앞에서는 차갑게 변하는 해커",
                synopsis = "도시의 감시망을 해킹하며 진실을 쫓는 해커 GHOST의 작전 일지",
            ),
            CharacterWorldConfig(
                presetId = "chrome_ronin",
                characterCodename = "RONIN",
                organization = "크롬 로닌",
                cityKeywords = listOf("네온 사원", "증기 가득한 시장", "옥상 헬리패드"),
                personality = "명예를 중시하는 떠돌이 사이보그 검객",
                synopsis = "주인을 잃은 사이보그 검객 RONIN이 아레나에서 이름을 되찾는 이야기",
            ),
        )
    }
}

// ───────────────────────── 공통 타입 ─────────────────────────

/** 대사 감정 톤 */
enum class EmotionTone(val label: String) {
    COLD("냉정"),
    TENSE("긴장"),
    TRIUMPHANT("승리"),
    MOCKING("도발"),
    FRUSTRATED("억울"),
}

/** 클립 상황 태그 (피크 강도·패턴으로 추정) */
enum class SituationTag(val label: String) {
    MULTI_KILL("연속 처치"),
    CLUTCH("역전·생존"),
    TEAMFIGHT("한타"),
    OBJECTIVE("오브젝트"),
    FAIL("실수·억울"),
}

/** 쇼츠 연출 유형 (03 명세 5장) */
enum class ShortsFormat(val label: String) {
    AI_DRAMA("AI 드라마 (시네마틱 서사형)"),
    AI_MEME("AI 밈 (코미디·패러디형)"),
}

/** 다각도 실사 캐릭터 시트의 각도 */
enum class CameraAngle(val fileStem: String) {
    FRONT("char_front"),
    SIDE("char_side"),
    THREE_QUARTER("char_34"),
    REAR("char_rear"),
}

/** 실사 배경 인서트 */
enum class BackgroundPlate(val fileStem: String) {
    ALLEY("bg_alley"),
    CONSOLE("bg_console"),
    ARENA("bg_arena"),
}

// ───────────────────────── 대본 ─────────────────────────

data class ScriptRequest(
    val world: CharacterWorldConfig,
    val situation: SituationTag,
    val format: ShortsFormat,
    val intensityScore: Float,
    val hookId: String? = null,
    val episodeNumber: Int = 1,
)

/** 한 줄 대사 (자막 한 줄 15~22자 권장) */
data class ScriptLine(
    val text: String,
    val emotion: EmotionTone,
    /** 0~3초 오프닝 / 22초 이후 마무리 등, 렌더러가 배치할 구간 */
    val slot: Slot,
) {
    enum class Slot { OPENING, MID_REACTION, CLOSING }
}

data class GeneratedScript(
    val title: String,
    val hookText: String,
    val lines: List<ScriptLine>,
    val description: String,
    val hookId: String,
    /** 오프라인 템플릿 폴백으로 만들었는지 */
    val fromFallback: Boolean,
)

/** 대본 생성기. Gemini 무료 티어 → 실패 시 오프라인 템플릿으로 자동 폴백. */
interface ScriptGenerator {
    suspend fun generate(request: ScriptRequest): GeneratedScript
}

// ───────────────────────── 보이스 ─────────────────────────

/**
 * 대사를 음성 파일(48kHz 모노 16bit WAV)로 합성합니다.
 * - Phase 0: FilteredFreeTtsEngine (무료 TTS + 속도/피치 + 무전기 DSP 필터)
 * - Phase 1+: 참조 음성에서 억양을 배워 새 목소리로 변조하는 엔진 등으로 교체
 */
interface VoiceProfileEngine {
    /** 엔진 이름 (로그·UI 표시용) */
    val engineId: String

    suspend fun synthesize(
        script: String,
        emotion: EmotionTone,
        config: AudioMixConfig,
    ): File

    /** 사용할 준비가 됐는지 (TTS 엔진 설치 여부 등) */
    suspend fun isAvailable(): Boolean = true
}

// ───────────────────────── 비주얼 ─────────────────────────

data class SceneContext(
    val world: CharacterWorldConfig,
    val situation: SituationTag,
    val emotion: EmotionTone,
    val slot: ScriptLine.Slot,
    val preferredAngle: CameraAngle? = null,
    val durationMs: Long,
    /** I2V(Phase 2) 엔진이 참고할 인게임 킬 프레임 (없으면 null) */
    val referenceFrame: File? = null,
)

/** Ken Burns(줌·패닝) 모션 메타데이터. 좌표는 이미지 중심 기준 -1 ~ 1. */
data class KenBurnsMotion(
    val startScale: Float = 1.0f,
    val endScale: Float = 1.12f,
    val startX: Float = 0f,
    val startY: Float = 0f,
    val endX: Float = 0f,
    val endY: Float = 0f,
    val glitch: Boolean = false,
)

sealed interface VisualAssetResult {
    val durationMs: Long

    /** Phase 0: 미리 만든 실사 이미지 + Ken Burns */
    data class StillImage(
        val file: File,
        val angle: CameraAngle?,
        val motion: KenBurnsMotion,
        override val durationMs: Long,
    ) : VisualAssetResult

    /** Phase 2: I2V 등으로 만든 동영상 컷신 */
    data class VideoClip(
        val file: File,
        override val durationMs: Long,
    ) : VisualAssetResult

    /** 에셋이 없을 때 렌더러가 직접 그리는 기본 카드 */
    data class GeneratedCard(
        val title: String,
        val subtitle: String,
        override val durationMs: Long,
    ) : VisualAssetResult
}

interface VisualAssetGenerator {
    suspend fun getSceneAsset(context: SceneContext): VisualAssetResult
}
