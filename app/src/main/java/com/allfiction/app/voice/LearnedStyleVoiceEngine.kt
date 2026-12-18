package com.allfiction.app.voice

import android.content.Context
import com.allfiction.app.assets.AssetLibrary
import com.allfiction.app.audio.AudioDecoder
import com.allfiction.app.audio.MonoPcm
import com.allfiction.app.core.AppPaths
import com.allfiction.app.creative.AudioMixConfig
import com.allfiction.app.creative.EmotionTone
import com.allfiction.app.creative.VoiceProfiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.sqrt

/**
 * 억양 학습 → 새 목소리 엔진 (VoiceProfileEngine 전략 슬롯).
 *
 * 1. assets/voice_samples 의 참조 음성(10~30초)에서 **억양 특징만** 뽑습니다:
 *    평균 음높이(F0 중앙값), 음높이 변화 폭, 말 빠르기(음절 에너지 봉우리 수/초).
 * 2. 같은 문장을 기기 TTS 로 한 번 읽혀서 같은 특징을 잰 뒤, 차이만큼 TTS 의 피치·속도를 맞춥니다.
 * 3. 음색은 참조 음성이 아니라 TTS 목소리 + 사용자 보정값 + 무전기 필터로 만든 **새 목소리**입니다.
 *    (참조 화자의 음색 자체를 복제하지 않습니다.)
 *
 * 억양 '곡선' 전체를 옮기려면 별도 보이스 모델이 필요해서, 그건 Phase 1 에서 이 클래스를 교체해 붙입니다.
 */
class LearnedStyleVoiceEngine(context: Context) : FilteredFreeTtsEngine(context) {
    override val engineId: String = "learned_style_tts"

    private val assets = AssetLibrary(appContext)
    @Volatile private var cachedStyle: ProsodyStats? = null
    @Volatile private var cachedFrom: List<String> = emptyList()

    override suspend fun synthesize(script: String, emotion: EmotionTone, config: AudioMixConfig): File {
        val c = config.normalized()
        val target = referenceStyle() ?: return super.synthesize(script, emotion, c.copy(voiceProfileId = VoiceProfiles.AGENT_COLD_01))
        val (pitchAdj, speedAdj) = emotionAdjust(emotion)
        // 1차: 기본값으로 읽혀서 TTS 목소리의 특징을 잰다
        val probe = synthesizeRaw(script, pitch = 1f, speed = 1f)
        val probeStats = withContext(Dispatchers.Default) { ProsodyAnalyzer.analyze(probe) }
        // 음색을 입히면 높이는 음색 주인 기준 (억양 폭·빠르기는 학습한 대로)
        val timbreF0 = timbreTargetF0()
        val pitchRatio = when {
            timbreF0 != null && probeStats != null -> pitchRatioTo(timbreF0, probeStats.medianF0) ?: 1f
            probeStats != null && probeStats.medianF0 > 0 -> (target.medianF0 / probeStats.medianF0).coerceIn(0.7f, 1.4f)
            else -> 1f
        }
        val rateRatio = if (probeStats != null && probeStats.syllablesPerSec > 0) (target.syllablesPerSec / probeStats.syllablesPerSec) else 1f
        // 2차: 억양에 맞춘 피치·속도 + 사용자 보정 + 감정 보정
        val pcm = synthesizeRaw(
            script,
            pitch = (pitchRatio * c.voicePitch * pitchAdj),
            speed = (rateRatio.coerceIn(0.75f, 1.35f) * c.voiceSpeed * speedAdj),
        )
        return postProcess(pcm, c.radioFilterMix)
    }

    /** 참조 음성들의 평균 억양 특징 (파일이 바뀌면 다시 계산) */
    suspend fun referenceStyle(): ProsodyStats? {
        // 웹앱에서 학습해 내려받은 억양 설정이 있으면 그것을 우선 사용
        val profile = AppPaths(appContext).voiceProfile
        if (profile.exists()) {
            runCatching { com.allfiction.app.cloud.CloudSync.parseProfile(org.json.JSONObject(profile.readText())) }
                .getOrNull()?.let { return it }
        }
        val files = assets.voiceSamples()
        val key = files.map { "${it.name}:${it.length()}" }
        cachedStyle?.let { if (key == cachedFrom) return it }
        val stats = withContext(Dispatchers.Default) {
            files.mapNotNull { f ->
                AudioDecoder.decode(f)?.let { st ->
                    val mono = FloatArray(st.frames) { (st.left[it] + st.right[it]) * 0.5f }
                    ProsodyAnalyzer.analyze(MonoPcm(mono))
                }
            }
        }
        if (stats.isEmpty()) return null
        val merged = ProsodyStats(
            medianF0 = stats.map { it.medianF0 }.average().toFloat(),
            f0Range = stats.map { it.f0Range }.average().toFloat(),
            syllablesPerSec = stats.map { it.syllablesPerSec }.average().toFloat(),
        )
        cachedStyle = merged
        cachedFrom = key
        return merged
    }
}

data class ProsodyStats(
    /** 유성음 구간 F0 중앙값 (Hz) */
    val medianF0: Float,
    /** F0 10~90 퍼센타일 폭 (반음) */
    val f0Range: Float,
    /** 말 빠르기 근사 (에너지 봉우리 / 초) */
    val syllablesPerSec: Float,
)

/** 자기상관 기반의 가벼운 억양 분석기 */
object ProsodyAnalyzer {
    private const val RATE = 16_000

    fun analyze(pcm: MonoPcm): ProsodyStats? {
        // 16kHz 로 줄여서 계산량 절약
        val step = pcm.sampleRate / RATE
        if (step < 1) return null
        // 앞 20초만 분석 (계산량 제한)
        val x = FloatArray(minOf(pcm.samples.size / step, RATE * 20)) { pcm.samples[it * step] }
        if (x.size < RATE) return null

        val frame = 640          // 40ms
        val hop = 160            // 10ms
        val minLag = RATE / 400  // 400Hz
        val maxLag = RATE / 70   // 70Hz
        val f0s = ArrayList<Float>()
        val energies = ArrayList<Float>()
        var i = 0
        while (i + frame + maxLag < x.size) {
            var e = 0.0
            for (k in 0 until frame) e += x[i + k] * x[i + k]
            val rms = sqrt(e / frame).toFloat()
            energies += rms
            if (rms > 0.02f) {
                var bestLag = -1
                var best = 0.0
                for (lag in minLag..maxLag) {
                    var acc = 0.0
                    var n1 = 0.0
                    var n2 = 0.0
                    for (k in 0 until frame) {
                        val a = x[i + k]; val b = x[i + k + lag]
                        acc += a * b; n1 += a * a; n2 += b * b
                    }
                    val r = acc / (sqrt(n1 * n2) + 1e-9)
                    if (r > best) { best = r; bestLag = lag }
                }
                if (best > 0.55 && bestLag > 0) f0s += RATE.toFloat() / bestLag
            }
            i += hop
        }
        if (f0s.size < 20) return null
        f0s.sort()
        val median = f0s[f0s.size / 2]
        val p10 = f0s[f0s.size / 10]
        val p90 = f0s[f0s.size * 9 / 10]
        val rangeSemitones = (12 * kotlin.math.ln(p90 / p10) / kotlin.math.ln(2.0)).toFloat()

        // 음절 근사: 부드럽게 한 에너지 곡선의 봉우리 수
        val smooth = FloatArray(energies.size) { k ->
            var s = 0f; var c = 0
            for (j in maxOf(0, k - 4)..minOf(energies.size - 1, k + 4)) { s += energies[j]; c++ }
            s / c
        }
        val thr = smooth.average().toFloat() * 0.6f
        var peaks = 0
        for (k in 1 until smooth.size - 1) {
            if (smooth[k] > thr && smooth[k] >= smooth[k - 1] && smooth[k] > smooth[k + 1]) peaks++
        }
        val seconds = x.size.toFloat() / RATE
        return ProsodyStats(median, rangeSemitones, peaks / seconds)
    }
}
