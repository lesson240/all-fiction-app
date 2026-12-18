package com.allfiction.app.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.TypeConverter

/**
 * 클립 상태 머신.
 *
 * ```
 * CAPTURED ──(판 종료 후 상위 N개 선별)──▶ PENDING ──▶ IN_PROGRESS ──▶ RENDERED ──▶ UPLOADED
 *    │                                       ▲            │                  │
 *    └──(선별 탈락)──▶ DISCARDED              │            │(중단·재시작)      ├─(일일 상한 초과·일시 오류)─▶ RETRY_QUEUE ──▶ RENDERED 로 되돌려 재업로드
 *                                            └────────────┘                  └─(재시도 소진)─▶ FAILED (72시간 뒤 자동 정리)
 * ```
 * 명세의 6단계(PENDING~FAILED)에 캡처 직후 대기 상태(CAPTURED)와 탈락(DISCARDED)을 더했습니다.
 */
enum class ClipState {
    CAPTURED,
    PENDING,
    IN_PROGRESS,
    RENDERED,
    UPLOADED,
    RETRY_QUEUE,
    FAILED,
    DISCARDED,
    /** 테스트 렌더 완료 (갤러리에만 저장, 업로드 대상 아님) */
    TEST_DONE;

    /** 허용된 상태 전환인지 확인합니다. */
    fun canMoveTo(next: ClipState): Boolean = next in allowedNext()

    fun allowedNext(): Set<ClipState> = when (this) {
        CAPTURED -> setOf(PENDING, DISCARDED, FAILED)
        PENDING -> setOf(IN_PROGRESS, DISCARDED, FAILED)
        IN_PROGRESS -> setOf(RENDERED, TEST_DONE, PENDING, FAILED)
        RENDERED -> setOf(UPLOADED, RETRY_QUEUE, FAILED)
        RETRY_QUEUE -> setOf(RENDERED, UPLOADED, FAILED)
        FAILED -> setOf(PENDING)            // 사용자가 '다시 시도'를 누른 경우
        UPLOADED, DISCARDED, TEST_DONE -> emptySet()
    }

    val label: String
        get() = when (this) {
            CAPTURED -> "캡처됨"
            PENDING -> "렌더 대기"
            IN_PROGRESS -> "렌더 중"
            RENDERED -> "업로드 대기"
            UPLOADED -> "업로드 완료"
            RETRY_QUEUE -> "재시도 대기"
            FAILED -> "실패"
            DISCARDED -> "선별 탈락"
            TEST_DONE -> "테스트 완료 · 갤러리 저장"
        }
}

/**
 * 하이라이트 클립 1개.
 * 원본 파일명 규격: `{matchId}_{timestampMs}_{clipIdx}.mp4`
 */
@Entity(
    tableName = "clips",
    indices = [
        Index(value = ["state"]),
        Index(value = ["matchId"]),
        Index(value = ["matchId", "timestampMs"], unique = true),
    ],
)
data class ClipEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val matchId: String,
    /** 피크가 마킹된 시각 (벽시계 ms) */
    val timestampMs: Long,
    /** 판 안에서의 순번 (0부터) */
    val clipIdx: Int,
    /** 0.0 ~ 1.0 피크 강도. 쿨다운 안의 연속 피크는 이 값만 갱신됩니다. */
    val intensityScore: Float,
    /** 쿨다운 안에서 병합된 피크 수 (상황 태그 추정에 사용) */
    val mergedPeakCount: Int = 1,
    val state: ClipState = ClipState.CAPTURED,
    /** 원본 30초 클립 (T-22s ~ T+8s) */
    val rawPath: String? = null,
    /** 렌더 완료된 1080×1920 쇼츠 */
    val renderedPath: String? = null,
    val youtubeVideoId: String? = null,
    val title: String? = null,
    val situationTag: String? = null,
    val emotionTone: String? = null,
    val hookId: String? = null,
    val bgmId: String? = null,
    /** 연출 유형 트렌드 항목 ID (format_drama / format_meme) */
    val formatId: String? = null,
    val worldPresetId: String? = null,
    val attempts: Int = 0,
    val lastError: String? = null,
    /** 테스트 렌더(업로드 안 함) 여부 */
    val isTestRender: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    /** RETRY_QUEUE 항목을 다시 시도해도 되는 가장 이른 시각 */
    val notBeforeMs: Long = 0,
    val uploadedAt: Long? = null,
    /** 자가 학습용: 업로드 48시간 뒤 측정한 조회수 · 보상 점수 */
    val views48h: Long? = null,
    val rewardScore: Float? = null,
)

/** 원본·렌더 파일 이름 규격 `{matchId}_{timestampMs}_{clipIdx}.mp4` (Room 이 컬럼으로 착각하지 않도록 확장 속성으로 둠) */
val ClipEntity.fileName: String get() = "${matchId}_${timestampMs}_${clipIdx}.mp4"

class ClipConverters {
    @TypeConverter
    fun stateToString(state: ClipState): String = state.name

    @TypeConverter
    fun stringToState(value: String): ClipState =
        runCatching { ClipState.valueOf(value) }.getOrDefault(ClipState.FAILED)
}
