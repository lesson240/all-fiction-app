package com.allfiction.app.capture

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 내부 오디오(PCM 16bit)를 100ms 단위로 받아 하이라이트 순간을 찾습니다.
 *
 * 테스트 앱에서 고정 -20 dBFS 임계값은 실제 판에서 1~3초마다 터졌습니다.
 * 그래서 여기서는 **움직이는 배경 소리(이동 평균) 대비 상승폭**으로 판단합니다.
 *
 * 1. 배경 레벨: 최근 약 8초의 100ms RMS(dB)를 느리게 따라가는 평균. 피크 구간은 배경에 섞지 않습니다.
 * 2. 피크 조건: RMS ≥ 배경 + 감도 상승폭(LOW 12dB / NORMAL 9dB / HIGH 6dB), 절대 레벨 ≥ [minAbsoluteDb],
 *    최근 300ms 평균도 임계값 근처여야 하고, 이 상태가 200ms 이상 이어져야 합니다 (짧은 클릭음 무시).
 * 3. 쿨다운(기본 25초): 마지막 마커 뒤 쿨다운 안에 다시 튀면 새 마커를 만들지 않고 기존 마커의 강도만 올립니다(병합).
 * 4. 강도 점수(0~1): 상승폭 + 절대 크기 + 지속 시간을 섞어 계산 → 판 종료 후 상위 N개 선별에 씁니다.
 *
 * 스레드 안전하지 않습니다. 오디오 스레드 하나에서만 호출하세요.
 */
class AudioSpikeDetector(
    riseDb: Float,
    cooldownMs: Long,
    private val minAbsoluteDb: Float = -45f,
    private val warmupMs: Long = 3_000,
) {
    sealed interface Event {
        /** 새 하이라이트. [timeUs] 는 System.nanoTime()/1000 기준 */
        data class NewMarker(val markerId: Int, val timeUs: Long, val intensity: Float) : Event
        /** 쿨다운 안의 연속 피크 → 기존 마커 강도 갱신 */
        data class Merge(val markerId: Int, val timeUs: Long, val intensity: Float) : Event
    }

    @Volatile var riseDb: Float = riseDb
    @Volatile var cooldownUs: Long = cooldownMs * 1000

    /** 화면 표시용 */
    var lastRmsDb: Float = MIN_DB
        private set
    var baselineDb: Float = MIN_DB
        private set

    private var startUs = -1L
    private var armed = true
    private var aboveChunks = 0
    private var currentPeakExcess = 0f
    private var currentPeakAbs = MIN_DB
    private val recent = FloatArray(3) { MIN_DB }
    private var recentIdx = 0
    private var lastMarkerUs = Long.MIN_VALUE / 2
    private var lastMarkerId = -1
    private var nextMarkerId = 0

    /** 게임이 백그라운드로 가는 등 흐름이 끊겼을 때: 배경 레벨을 다시 학습합니다 (쿨다운은 유지). */
    fun resetBaseline() {
        startUs = -1L
        baselineDb = MIN_DB
        armed = true
        aboveChunks = 0
        recent.fill(MIN_DB)
    }

    /** 새 판: 쿨다운까지 초기화 */
    fun resetAll() {
        resetBaseline()
        lastMarkerUs = Long.MIN_VALUE / 2
        lastMarkerId = -1
    }

    /**
     * 100ms 분량의 인터리브 PCM 을 처리합니다.
     * @param timeUs 이 청크가 재생된 시각 (System.nanoTime()/1000 기준)
     */
    fun process(samples: ShortArray, count: Int, timeUs: Long): Event? {
        if (count <= 0) return null
        var sumSq = 0.0
        for (i in 0 until count) {
            val s = samples[i].toDouble()
            sumSq += s * s
        }
        return processRmsDb(toDb(sqrt(sumSq / count) / 32768.0), timeUs)
    }

    /** RMS(dB) 를 직접 넣는 버전 (단위 테스트·시뮬레이션용) */
    fun processRmsDb(rmsDb: Float, timeUs: Long): Event? {
        lastRmsDb = rmsDb
        recent[recentIdx] = rmsDb
        recentIdx = (recentIdx + 1) % recent.size
        if (startUs < 0) {
            startUs = timeUs
            baselineDb = max(rmsDb, SILENCE_FLOOR_DB)
        }
        val rise = riseDb
        val threshold = baselineDb + rise
        val shortAvg = recent.average().toFloat()
        val warm = timeUs - startUs >= warmupMs * 1000
        val above = rmsDb >= threshold && rmsDb >= minAbsoluteDb && shortAvg >= threshold - 3f

        var event: Event? = null
        if (above && warm) {
            aboveChunks++
            currentPeakExcess = max(currentPeakExcess, rmsDb - threshold)
            currentPeakAbs = max(currentPeakAbs, rmsDb)
            if (armed && aboveChunks >= MIN_TRIGGER_CHUNKS) {
                // 200ms 이상 이어져야 진짜 교전으로 봅니다 (짧은 클릭음 무시)
                armed = false
                event = emit(timeUs - (MIN_TRIGGER_CHUNKS - 1) * CHUNK_US)
            } else if (!armed && lastMarkerId >= 0 && aboveChunks % SUSTAIN_UPDATE_CHUNKS == 0) {
                // 길게 이어지는 한타: 지속 시간만큼 강도를 올려 줍니다
                event = Event.Merge(lastMarkerId, timeUs, intensity())
            }
            // 피크 중에도 배경은 아주 천천히 따라갑니다. 8초 넘게 계속 크면 피크가 아니라
            // 배경 자체가 커진 것(조용한 구간 → 교전 지역 복귀 등)이므로 빠르게 맞춥니다.
            val alpha = if (aboveChunks > LEVEL_SHIFT_CHUNKS) ALPHA_SHIFT else ALPHA_DURING_PEAK
            baselineDb += (rmsDb - baselineDb) * alpha
        } else {
            if (armed) {
                // 연속 조건이 끊김 → 짧은 클릭음은 버립니다
                aboveChunks = 0
                currentPeakExcess = 0f
                currentPeakAbs = MIN_DB
            }
            if (rmsDb < baselineDb + rise / 2) {
                armed = true
                aboveChunks = 0
                currentPeakExcess = 0f
                currentPeakAbs = MIN_DB
            }
            // 피크가 아닐 때만 배경을 학습 (위로는 느리게, 아래로는 조금 빠르게)
            val alpha = if (rmsDb > baselineDb) ALPHA_UP else ALPHA_DOWN
            baselineDb += (max(rmsDb, SILENCE_FLOOR_DB) - baselineDb) * alpha
        }
        return event
    }

    private fun emit(timeUs: Long): Event {
        val score = intensity()
        return if (lastMarkerId >= 0 && timeUs - lastMarkerUs < cooldownUs) {
            Event.Merge(lastMarkerId, timeUs, score)
        } else {
            lastMarkerUs = timeUs
            lastMarkerId = nextMarkerId++
            Event.NewMarker(lastMarkerId, timeUs, score)
        }
    }

    /** 0~1. 상승폭 50% + 절대 크기 30% + 지속 시간 20% */
    private fun intensity(): Float {
        val excess = min(1f, (currentPeakExcess + riseDb) / (riseDb + 12f))
        val loud = ((currentPeakAbs + 45f) / 45f).coerceIn(0f, 1f)
        val sustain = min(1f, aboveChunks / 20f)
        return (0.5f * excess + 0.3f * loud + 0.2f * sustain).coerceIn(0f, 1f)
    }

    companion object {
        const val MIN_DB = -120f
        private const val SILENCE_FLOOR_DB = -70f
        /** 100ms 마다 갱신 → 약 8초 시상수 */
        private const val ALPHA_UP = 1f / 80f
        private const val ALPHA_DOWN = 1f / 30f
        private const val SUSTAIN_UPDATE_CHUNKS = 10
        private const val MIN_TRIGGER_CHUNKS = 2
        private const val LEVEL_SHIFT_CHUNKS = 80
        private const val ALPHA_DURING_PEAK = 1f / 400f
        private const val ALPHA_SHIFT = 1f / 15f
        private const val CHUNK_US = 100_000L

        fun toDb(linear: Double): Float =
            if (linear <= 1e-6) MIN_DB else (20.0 * log10(linear)).toFloat()
    }
}
