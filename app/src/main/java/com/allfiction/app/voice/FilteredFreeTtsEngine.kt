package com.allfiction.app.voice

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.allfiction.app.audio.AudioDsp
import com.allfiction.app.audio.MIX_RATE
import com.allfiction.app.audio.MonoPcm
import com.allfiction.app.audio.Resampler
import com.allfiction.app.audio.WavIO
import com.allfiction.app.core.AppPaths
import com.allfiction.app.creative.AudioMixConfig
import com.allfiction.app.creative.EmotionTone
import com.allfiction.app.creative.VoiceProfileEngine
import com.allfiction.app.creative.VoiceProfiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Phase 0 보이스 엔진: 기기에 깔린 무료 TTS(삼성/구글 TTS) → 속도·피치 보정 → 무전기 밴드패스 필터.
 *
 * 결과는 48kHz 모노 16bit WAV. 길이 맞추기(앞뒤 무전 잡음 채우기)는 렌더러의 믹서가 클립 길이에 맞춰 처리합니다.
 */
open class FilteredFreeTtsEngine(context: Context) : VoiceProfileEngine {
    override val engineId: String = "filtered_free_tts"

    protected val appContext: Context = context.applicationContext
    /** false 로 두면 음색 입히기를 건너뜀 (보이스 확인의 ‘기본 TTS’ 비교용) */
    var useTimbre: Boolean = true
    private val paths = AppPaths(appContext)
    private val mutex = Mutex()
    private var tts: TextToSpeech? = null

    override suspend fun isAvailable(): Boolean = runCatching { engine() }.isSuccess

    override suspend fun synthesize(script: String, emotion: EmotionTone, config: AudioMixConfig): File {
        val c = config.normalized()
        val profile = VoiceProfiles.byId(c.voiceProfileId)
        val (pitchAdj, speedAdj) = emotionAdjust(emotion)
        // 음색을 입힐 땐 TTS 높이를 음색 주인의 목소리 높이에 맞춤 (안 맞추면 남녀가 섞인 듯 어색해요)
        val basePitch = timbreTargetF0()?.let { f0 ->
            val probe = synthesizeRaw(script, pitch = 1f, speed = 1f)
            withContext(Dispatchers.Default) { ProsodyAnalyzer.analyze(probe) }?.let { pitchRatioTo(f0, it.medianF0) }
        } ?: profile.basePitch
        val raw = synthesizeRaw(
            script,
            pitch = basePitch * c.voicePitch * pitchAdj,
            speed = profile.baseSpeed * c.voiceSpeed * speedAdj,
        )
        return postProcess(raw, c.radioFilterMix)
    }

    /** 음색이 켜져 있고 원래 목소리 높이를 알면 그 높이(Hz), 아니면 null */
    protected fun timbreTargetF0(): Float? =
        if (useTimbre && Timbre.isActive(appContext)) Timbre.loadProfile(appContext)?.medianF0 else null

    /** TTS 높이(probeF0)를 target 으로 옮기는 피치 배율 */
    protected fun pitchRatioTo(target: Float, probeF0: Float): Float? =
        if (probeF0 > 0) (target / probeF0).coerceIn(0.6f, 1.7f) else null

    /** 감정별 미세 보정 (피치 배율, 속도 배율) */
    protected fun emotionAdjust(e: EmotionTone): Pair<Float, Float> = when (e) {
        EmotionTone.COLD -> 0.97f to 0.96f
        EmotionTone.TENSE -> 1.02f to 1.06f
        EmotionTone.TRIUMPHANT -> 1.05f to 1.0f
        EmotionTone.MOCKING -> 1.08f to 1.04f
        EmotionTone.FRUSTRATED -> 1.04f to 1.1f
    }

    /** TTS 로 WAV 를 만들고 48kHz 모노로 읽어 옵니다. */
    protected suspend fun synthesizeRaw(text: String, pitch: Float, speed: Float): MonoPcm = mutex.withLock {
        val engine = engine()
        val tmp = File(paths.work, "tts_${UUID.randomUUID()}.wav")
        try {
            engine.setPitch(pitch.coerceIn(0.5f, 2.0f))
            engine.setSpeechRate(speed.coerceIn(0.5f, 2.0f))
            withTimeout(30_000) {
                suspendCancellableCoroutine<Unit> { cont ->
                    val id = UUID.randomUUID().toString()
                    engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            if (utteranceId == id && cont.isActive) cont.resume(Unit)
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            if (utteranceId == id && cont.isActive) cont.resumeWithException(IllegalStateException("TTS 합성 실패"))
                        }
                        override fun onError(utteranceId: String?, errorCode: Int) {
                            if (utteranceId == id && cont.isActive) cont.resumeWithException(IllegalStateException("TTS 합성 실패 ($errorCode)"))
                        }
                    })
                    val r = engine.synthesizeToFile(text, Bundle(), tmp, id)
                    if (r != TextToSpeech.SUCCESS && cont.isActive) cont.resumeWithException(IllegalStateException("TTS 요청 실패"))
                }
            }
            val pcm = withContext(Dispatchers.IO) { WavIO.readMono(tmp) } ?: error("TTS 결과(WAV)를 읽지 못했어요")
            MonoPcm(Resampler.resample(pcm.samples, pcm.sampleRate, MIX_RATE))
        } finally {
            tmp.delete()
        }
    }

    /** 무전기 필터 + 무음 정리 + 피크 정규화 → WAV 저장 */
    protected suspend fun postProcess(pcm: MonoPcm, radioMix: Float): File = withContext(Dispatchers.Default) {
        var s = AudioDsp.trimSilence(pcm.samples)
        // 웹앱에서 만든 음색(본인·동의한 녹음)이 있고 켜져 있으면 TTS 결을 그 음색으로 바꿔요
        if (useTimbre && Timbre.isActive(appContext)) s = Timbre.convertPcm(appContext, s)
        s = AudioDsp.radioFilter(s, MIX_RATE, radioMix)
        s = AudioDsp.fade(AudioDsp.normalizePeak(s, 0.8f), 240, 960)
        val out = File(paths.work, "voice_${UUID.randomUUID()}.wav")
        withContext(Dispatchers.IO) { WavIO.writeMono(out, MonoPcm(s)) }
        out
    }

    private suspend fun engine(): TextToSpeech {
        tts?.let { return it }
        val created = withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<TextToSpeech> { cont ->
                var ref: TextToSpeech? = null
                ref = TextToSpeech(appContext) { status ->
                    val t = ref
                    if (status == TextToSpeech.SUCCESS && t != null) {
                        val lang = t.setLanguage(Locale.KOREAN)
                        if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED) {
                            t.setLanguage(Locale.getDefault())
                        }
                        if (cont.isActive) cont.resume(t)
                    } else if (cont.isActive) {
                        cont.resumeWithException(IllegalStateException("이 기기에서 TTS 엔진을 쓸 수 없어요 (설정 > 일반 > TTS 확인)"))
                    }
                }
            }
        }
        tts = created
        return created
    }

    fun shutdown() {
        tts?.shutdown()
        tts = null
    }
}
