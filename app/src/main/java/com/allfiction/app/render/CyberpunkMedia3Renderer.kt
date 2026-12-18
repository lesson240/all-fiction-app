@file:OptIn(UnstableApi::class)

package com.allfiction.app.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.Contrast
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbAdjustment
import androidx.media3.effect.RgbFilter
import androidx.media3.effect.TextureOverlay
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.allfiction.app.assets.AssetLibrary
import com.allfiction.app.audio.AudioDecoder
import com.allfiction.app.audio.AudioDsp
import com.allfiction.app.audio.AvMuxer
import com.allfiction.app.audio.MIX_RATE
import com.allfiction.app.audio.Resampler
import com.allfiction.app.audio.StereoPcm
import com.allfiction.app.audio.WavIO
import com.allfiction.app.core.AppPaths
import com.allfiction.app.creative.AudioMixConfig
import com.allfiction.app.creative.CharacterWorldConfig
import com.allfiction.app.creative.EmotionTone
import com.allfiction.app.creative.GeneratedScript
import com.allfiction.app.creative.KenBurnsMotion
import com.allfiction.app.creative.SceneContext
import com.allfiction.app.creative.ScriptLine
import com.allfiction.app.creative.ShortsFormat
import com.allfiction.app.creative.SituationTag
import com.allfiction.app.creative.VisualAssetGenerator
import com.allfiction.app.creative.VisualAssetResult
import com.allfiction.app.creative.VoiceProfileEngine
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min

/**
 * 30초 원본(가로 2340×1080) → 25~35초 세로 쇼츠(1080×1920) 렌더러.
 *
 * 영상: Media3 Transformer (하드웨어 인코딩)
 *  - 교전 중심 9:16 크롭(Presentation, 가운데 자르기), 킬 순간 1.25배 줌 + 0.75배속 슬로우
 *  - 다각도 실사 컷신 Ken Burns(줌·패닝), 글리치 전환, 사이버펑크 색보정 + 스캔라인·비네팅
 *  - 안전 영역 자막·타이틀 오버레이
 * 오디오: 직접 믹스 후 AAC 로 붙임
 *  - 우선순위 보이스 → 효과음 → BGM, 대사 구간 BGM·게임 소리 덕킹, 보이스 앞뒤 무전 잡음 패딩
 *  - 최종 -14 LUFS(설정값) 평준화 + -1 dBFS 피크 리미터
 * 가드: 렌더 전·중 배터리 15% 이하 / 고온이면 중단 → RenderPausedException (워커가 나중에 재시도)
 */
class CyberpunkMedia3Renderer(context: Context) {
    private val appContext = context.applicationContext
    private val paths = AppPaths(appContext)
    private val assets = AssetLibrary(appContext)
    private val guard = RenderGuard(appContext)

    data class Request(
        val rawFile: File,
        val world: CharacterWorldConfig,
        val mix: AudioMixConfig,
        val format: ShortsFormat,
        val situation: SituationTag,
        val script: GeneratedScript,
        val bgmTrackId: String?,
        val output: File,
        val seed: Int,
    )

    data class Result(val file: File, val durationUs: Long, val loudnessGainDb: Double)

    // ─────────── 타임라인 모델 ───────────

    private sealed interface Seg {
        val durUs: Long
        val title: String?
        val caption: String?

        data class Still(
            val png: File,
            val motion: KenBurnsMotion?,
            override val durUs: Long,
            override val title: String? = null,
            override val caption: String? = null,
            val grayscale: Boolean = false,
            val grade: Boolean = true,
        ) : Seg

        data class Game(
            val startUs: Long,
            val endUs: Long,
            val speed: Float = 1f,
            val killZoom: Boolean = false,
            override val title: String? = null,
            override val caption: String? = null,
            val accentCaption: Boolean = false,
        ) : Seg {
            override val durUs: Long get() = ((endUs - startUs) / speed).toLong()
        }
    }

    private data class Cue(val file: File?, val synth: String?, val atUs: Long, val gain: Float)

    // ─────────── 진입점 ───────────

    suspend fun render(
        req: Request,
        voice: VoiceProfileEngine,
        visuals: VisualAssetGenerator,
        onProgress: (Int) -> Unit = {},
    ): Result = coroutineScope {
        guard.check()
        val work = File(paths.work, "r_${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val rawDurUs = withContext(Dispatchers.IO) { durationUs(req.rawFile) }
            require(rawDurUs > 6_000_000) { "원본 클립이 너무 짧아요 (${rawDurUs / 1000}ms)" }
            // 원본은 T-22s ~ T+8s 로 잘려 있으므로 피크는 끝에서 8초 앞
            val peakUs = max(2_000_000L, rawDurUs - 8_000_000L)

            // 1) 보이스 합성
            onProgress(5)
            val voiceFiles = req.script.lines.associate { line ->
                line.slot to voice.synthesize(line.text, line.emotion, req.mix)
            }
            val voiceLenUs = voiceFiles.mapValues { (_, f) -> wavDurationUs(f) }
            onProgress(15)

            // 2) 타임라인 + 이미지 준비
            val plan = withContext(Dispatchers.Default) {
                buildPlan(req, visuals, work, rawDurUs, peakUs, voiceLenUs)
            }
            guard.check()
            onProgress(25)

            // 3) 영상 (Transformer)
            val videoOnly = File(work, "video.mp4")
            exportVideo(req.rawFile, plan.segments, videoOnly) { p -> onProgress(25 + p * 55 / 100) }
            onProgress(82)

            // 4) 오디오 믹스
            val mixPcm = withContext(Dispatchers.Default) {
                mixAudio(req, plan, voiceFiles)
            }
            val gainDb = withContext(Dispatchers.Default) { AudioDsp.normalizeLoudness(mixPcm, req.mix.normalized().targetLufs) }
            onProgress(92)

            // 5) 합치기
            withContext(Dispatchers.IO) {
                req.output.parentFile?.mkdirs()
                AvMuxer.muxWithAudio(videoOnly, mixPcm, req.output)
                if (AvMuxer.ensurePortrait(req.output)) android.util.Log.w("Renderer", "가로로 나온 결과에 세로 회전 정보를 붙였어요")
            }
            onProgress(100)
            Result(req.output, mixPcm.durationUs, gainDb)
        } finally {
            work.deleteRecursively()
        }
    }

    // ─────────── 1. 타임라인 짜기 (03 명세 5장의 3막 구조) ───────────

    private class Plan(val segments: List<Seg>, val voiceAtUs: Map<ScriptLine.Slot, Long>, val cues: List<Cue>, val bgmMutes: List<LongRange>)

    private suspend fun buildPlan(
        req: Request,
        visuals: VisualAssetGenerator,
        work: File,
        rawDurUs: Long,
        peakUs: Long,
        voiceLenUs: Map<ScriptLine.Slot, Long>,
    ): Plan {
        val lines = req.script.lines.associateBy { it.slot }
        val emotion = lines.values.firstOrNull()?.emotion ?: EmotionTone.COLD
        suspend fun still(slot: ScriptLine.Slot, durMs: Long, name: String): Pair<File, KenBurnsMotion?> {
            val asset = visuals.getSceneAsset(SceneContext(req.world, req.situation, emotion, slot, durationMs = durMs))
            val png = File(work, "$name.png")
            return when (asset) {
                is VisualAssetResult.StillImage -> FramePainter.prepareStill(asset.file, png) to asset.motion
                is VisualAssetResult.GeneratedCard -> FramePainter.drawCard(asset.title, asset.subtitle, png) to KenBurnsMotion(1.0f, 1.1f)
                is VisualAssetResult.VideoClip -> FramePainter.drawCard(req.world.characterCodename, "", png) to null // Phase 2 에서 영상 컷 지원
            }
        }
        fun sfx(name: String, atUs: Long, gain: Float = 0.8f) = Cue(assets.sfx(name), name, atUs, gain)

        val segs = ArrayList<Seg>()
        val voiceAt = HashMap<ScriptLine.Slot, Long>()
        val cues = ArrayList<Cue>()
        val mutes = ArrayList<LongRange>()
        val hook = req.script.hookText

        when (req.format) {
            ShortsFormat.AI_DRAMA -> {
                // 0~3초: 실사 캐릭터 줌인 + 무전 오프닝 대사 + 상단 타이틀
                val openVoice = voiceLenUs[ScriptLine.Slot.OPENING] ?: 0
                val openDur = (openVoice + 600_000).coerceIn(3_000_000, 4_500_000)
                val (openPng, openMotion) = still(ScriptLine.Slot.OPENING, openDur / 1000, "open")
                segs += Seg.Still(openPng, openMotion, openDur, title = hook, caption = lines[ScriptLine.Slot.OPENING]?.text)
                cues += sfx("hud_scan", 0, 0.5f)
                cues += sfx("radio_beep", 120_000, 0.6f)
                voiceAt[ScriptLine.Slot.OPENING] = 300_000
                // 3~22초: 인게임 교전 → 킬 순간 1.25배 줌 + 0.75배속
                val aStart = max(0L, peakUs - 14_000_000L)
                val killStart = max(aStart + 1_000_000, peakUs - 1_500_000L)
                val killEnd = min(rawDurUs - 500_000, peakUs + 2_500_000L)
                val tailEnd = min(rawDurUs, peakUs + 5_000_000L)
                segs += Seg.Game(aStart, killStart, title = if (openDur < 3_500_000) hook else null)
                val killAt = segs.sumOf { it.durUs }
                segs += Seg.Game(killStart, killEnd, speed = 0.75f, killZoom = true)
                cues += sfx("bass_drop", killAt, 0.9f)
                if (req.situation == SituationTag.CLUTCH) cues += sfx("heartbeat", max(0, killAt - 1_200_000), 0.6f)
                if (tailEnd > killEnd + 300_000) segs += Seg.Game(killEnd, tailEnd)
                // 22~28초: 글리치 전환 → 후면/측면 컷 + 마무리 독백
                val glitchAt = segs.sumOf { it.durUs }
                segs += Seg.Still(FramePainter.drawGlitch(openPng, File(work, "glitch.png"), req.seed), null, 400_000, grade = false)
                cues += sfx("glitch_transition", glitchAt, 0.8f)
                val closeVoice = voiceLenUs[ScriptLine.Slot.CLOSING] ?: 0
                val closeDur = (closeVoice + 1_000_000).coerceIn(5_000_000, 8_000_000)
                val (closePng, closeMotion) = still(ScriptLine.Slot.CLOSING, closeDur / 1000, "close")
                val closeAt = segs.sumOf { it.durUs }
                segs += Seg.Still(closePng, closeMotion, closeDur, caption = lines[ScriptLine.Slot.CLOSING]?.text)
                cues += sfx("radio_beep", closeAt + 100_000, 0.6f)
                voiceAt[ScriptLine.Slot.CLOSING] = closeAt + 350_000
            }
            ShortsFormat.AI_MEME -> {
                // 0~15초: 교전 + 결정적 순간 프리즈 프레임(흑백) + BGM 급정지
                val aStart = max(0L, peakUs - 12_000_000L)
                val freezeAtSrc = min(rawDurUs - 1_000_000, peakUs + 500_000)
                segs += Seg.Game(aStart, freezeAtSrc, title = hook)
                val freezeAt = segs.sumOf { it.durUs }
                val freezePng = File(work, "freeze.png")
                withContext(Dispatchers.IO) { grabFrame(req.rawFile, freezeAtSrc, freezePng) }
                segs += Seg.Still(freezePng, KenBurnsMotion(1.0f, 1.08f), 1_800_000, grayscale = true, caption = "…잠깐.")
                cues += sfx("bass_drop", freezeAt, 0.7f)
                // 15~22초: 캐릭터 리액션 컷 + 밈 대사
                val midVoice = voiceLenUs[ScriptLine.Slot.MID_REACTION] ?: 0
                val reactDur = (midVoice + 1_200_000).coerceIn(4_500_000, 7_000_000)
                val (reactPng, reactMotion) = still(ScriptLine.Slot.MID_REACTION, reactDur / 1000, "react")
                val reactAt = segs.sumOf { it.durUs }
                segs += Seg.Still(reactPng, reactMotion, reactDur, caption = lines[ScriptLine.Slot.MID_REACTION]?.text)
                cues += sfx("radio_beep", reactAt, 0.6f)
                cues += sfx("hud_scan", reactAt + reactDur - 700_000, 0.4f)
                voiceAt[ScriptLine.Slot.MID_REACTION] = reactAt + 300_000
                mutes += freezeAt until reactAt + reactDur
                // 22~26초: 인게임 복귀 + 엔딩 밈 자막
                val tailEnd = min(rawDurUs, freezeAtSrc + 4_500_000L)
                val endAt = segs.sumOf { it.durUs }
                segs += Seg.Game(freezeAtSrc, tailEnd, caption = lines[ScriptLine.Slot.CLOSING]?.text, accentCaption = true)
                voiceAt[ScriptLine.Slot.CLOSING] = endAt + 400_000
            }
        }
        return Plan(segs, voiceAt, cues, mutes)
    }

    // ─────────── 2. 영상: Media3 Transformer ───────────

    private val scanlines: Bitmap by lazy { FramePainter.scanlines() }

    private fun overlayFor(seg: Seg): Effect {
        val layers = ArrayList<TextureOverlay>()
        layers += BitmapOverlay.createStaticBitmapOverlay(scanlines)
        if (seg.title != null || seg.caption != null) {
            val accent = seg is Seg.Game && seg.accentCaption
            layers += BitmapOverlay.createStaticBitmapOverlay(FramePainter.captionLayer(seg.title, seg.caption, accent))
        }
        return OverlayEffect(layers)
    }

    /** 사이버펑크 필름 톤: 청록·자홍 쪽으로 살짝, 대비·채도 업 */
    private fun gradeEffects(): List<Effect> = listOf(
        RgbAdjustment.Builder().setRedScale(1.04f).setGreenScale(0.95f).setBlueScale(1.10f).build(),
        Contrast(0.12f),
        HslAdjustment.Builder().adjustSaturation(12f).build(),
    )

    private val portrait = Presentation.createForWidthAndHeight(FramePainter.W, FramePainter.H, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP)

    private fun toEditedItem(raw: File, seg: Seg): EditedMediaItem = when (seg) {
        is Seg.Game -> {
            val item = MediaItem.Builder()
                .setUri(Uri.fromFile(raw))
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionUs(seg.startUs)
                        .setEndPositionUs(seg.endUs)
                        .build()
                )
                .build()
            val effects = ArrayList<Effect>()
            if (seg.killZoom) effects += ZoomRamp(1.0f, 1.25f, 400_000)
            effects += portrait                  // 2340×1080 → 가운데 9:16 → 1080×1920
            effects += gradeEffects()
            effects += overlayFor(seg)
            EditedMediaItem.Builder(item)
                .setRemoveAudio(true)
                .setEffects(Effects(emptyList(), effects))
                .apply { if (seg.speed != 1f) setSpeed(ConstantSpeed(seg.speed)) }
                .build()
        }
        is Seg.Still -> {
            val item = MediaItem.Builder()
                .setUri(Uri.fromFile(seg.png))
                .setMimeType(MimeTypes.IMAGE_PNG)
                .setImageDurationMs(seg.durUs / 1000)
                .build()
            val effects = ArrayList<Effect>()
            effects += portrait
            seg.motion?.let { effects += KenBurns(it, seg.durUs) }
            if (seg.grayscale) effects += RgbFilter.createGrayscaleFilter()
            if (seg.grade) effects += gradeEffects()
            effects += overlayFor(seg)
            EditedMediaItem.Builder(item)
                .setFrameRate(30)
                .setEffects(Effects(emptyList(), effects))
                .build()
        }
    }

    private suspend fun exportVideo(raw: File, segs: List<Seg>, out: File, onProgress: (Int) -> Unit) {
        val sequence = EditedMediaItemSequence.withVideoFrom(segs.map { toEditedItem(raw, it) })
        val composition = Composition.Builder(sequence).build()
        withContext(Dispatchers.Main) {
            val transformer = Transformer.Builder(appContext)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                // 세로 프레임을 가로로 눕혀 인코딩하고 회전 정보만 붙이는 기본 동작을 끕니다.
                // (0.3.0 에서는 회전 정보가 오디오 합치는 단계에서 빠져 영상이 옆으로 누웠습니다)
                .setPortraitEncodingEnabled(true)
                .setEncoderFactory(
                    DefaultEncoderFactory.Builder(appContext)
                        .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(12_000_000).build())
                        .build()
                )
                .build()
            coroutineScope {
                // 진행률 + 배터리·발열 감시 (1초마다)
                val watcher = launch {
                    val holder = ProgressHolder()
                    while (true) {
                        delay(1_000)
                        if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress)
                        guard.blockReason()?.let { reason ->
                            transformer.cancel()
                            throw RenderPausedException(reason)
                        }
                    }
                }
                try {
                    suspendCancellableCoroutine { cont: CancellableContinuation<Unit> ->
                        transformer.addListener(object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                if (cont.isActive) cont.resume(Unit)
                            }

                            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                                if (cont.isActive) cont.resumeWithException(
                                    IllegalStateException("영상 렌더 실패: ${exportException.errorCodeName} ${exportException.message ?: ""}", exportException)
                                )
                            }
                        })
                        cont.invokeOnCancellation { transformer.cancel() }
                        transformer.start(composition, out.absolutePath)
                    }
                } finally {
                    watcher.cancel()
                }
            }
        }
    }

    /** 일정 속도 (슬로우 모션) */
    private class ConstantSpeed(private val speed: Float) : SpeedProvider {
        override fun getSpeed(timeUs: Long): Float = speed
        override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
    }

    /**
     * 시간에 따라 바뀌는 확대. 효과에 들어오는 시각 기준이 버전마다 다를 수 있어
     * 첫 프레임 시각을 0 으로 삼습니다.
     */
    private class ZoomRamp(private val from: Float, private val to: Float, private val rampUs: Long) : MatrixTransformation {
        private var firstUs = Long.MIN_VALUE
        override fun getMatrix(presentationTimeUs: Long): Matrix {
            if (firstUs == Long.MIN_VALUE) firstUs = presentationTimeUs
            val t = ((presentationTimeUs - firstUs).toFloat() / rampUs).coerceIn(0f, 1f)
            val eased = 1 - (1 - t) * (1 - t)
            val s = from + (to - from) * eased
            return Matrix().apply { setScale(s, s) }
        }
    }

    /** Ken Burns: 확대·이동 (좌표는 화면 중심 기준 -1~1) */
    private class KenBurns(private val m: KenBurnsMotion, private val durUs: Long) : MatrixTransformation {
        private var firstUs = Long.MIN_VALUE
        override fun getMatrix(presentationTimeUs: Long): Matrix {
            if (firstUs == Long.MIN_VALUE) firstUs = presentationTimeUs
            val t = ((presentationTimeUs - firstUs).toFloat() / durUs).coerceIn(0f, 1f)
            val e = t * t * (3 - 2 * t) // 부드러운 시작·끝
            val s = m.startScale + (m.endScale - m.startScale) * e
            // 확대한 만큼만 움직여서 가장자리가 비지 않게
            val room = max(0f, s - 1f)
            val x = (m.startX + (m.endX - m.startX) * e).coerceIn(-room, room)
            val y = (m.startY + (m.endY - m.startY) * e).coerceIn(-room, room)
            val jitter = if (m.glitch && ((presentationTimeUs - firstUs) / 66_000) % 9 == 0L) 0.02f else 0f
            return Matrix().apply {
                setScale(s, s)
                postTranslate(x + jitter, y)
            }
        }
    }

    // ─────────── 3. 오디오 믹스 ───────────

    private fun mixAudio(req: Request, plan: Plan, voices: Map<ScriptLine.Slot, File>): StereoPcm {
        val mix = req.mix.normalized()
        val totalUs = plan.segments.sumOf { it.durUs } + 300_000
        val bus = StereoPcm.ofDurationUs(totalUs)
        val n = bus.frames
        fun frameOf(us: Long) = (us * MIX_RATE / 1_000_000L).toInt()

        // 보이스 구간 (덕킹용)
        val voiceBuffers = voices.mapNotNull { (slot, f) ->
            val at = plan.voiceAtUs[slot] ?: return@mapNotNull null
            val pcm = WavIO.readMono(f) ?: return@mapNotNull null
            Triple(frameOf(at), Resampler.resample(pcm.samples, pcm.sampleRate), slot)
        }
        val voiceMask = FloatArray(n)
        voiceBuffers.forEach { (start, s, _) -> for (i in s.indices) if (start + i in 0 until n) voiceMask[start + i] = 1f }
        val duck = smoothEnvelope(voiceMask, attackMs = 60, releaseMs = 350)

        // ③ BGM (가장 낮은 우선순위): 루프 + 덕킹 + 밈 프리즈 구간 급정지
        val bgmFile = req.bgmTrackId?.let { assets.bgm(it) }
        val bgm = bgmFile?.let { AudioDecoder.decode(it) }
        if (bgm != null && bgm.frames > MIX_RATE && mix.bgmBaseVolume > 0f) {
            val muted = BooleanArray(n)
            plan.bgmMutes.forEach { r -> for (i in frameOf(r.first) until min(n, frameOf(r.last))) if (i >= 0) muted[i] = true }
            val fadeIn = MIX_RATE / 2
            for (i in 0 until n) {
                if (muted[i]) continue
                val g = mix.bgmBaseVolume * (1f - mix.duckingAttenuation * duck[i]) * min(1f, i.toFloat() / fadeIn) * 0.6f
                val j = i % bgm.frames
                bus.left[i] += bgm.left[j] * g
                bus.right[i] += bgm.right[j] * g
            }
            fadeTail(bus, MIX_RATE)
        }

        // 인게임 소리: 게임 구간마다 원본에서 가져와 배치 (슬로우 구간은 속도도 같이 늦춤)
        if (mix.gameAudioVolume > 0f) {
            var at = 0L
            for (seg in plan.segments) {
                if (seg is Seg.Game) {
                    val src = AudioDecoder.decode(req.rawFile, seg.startUs, seg.endUs)
                    if (src != null) {
                        val l = if (seg.speed != 1f) Resampler.changeSpeed(src.left, seg.speed) else src.left
                        val r = if (seg.speed != 1f) Resampler.changeSpeed(src.right, seg.speed) else src.right
                        val start = frameOf(at)
                        val len = min(min(l.size, r.size), frameOf(seg.durUs))
                        val edge = MIX_RATE / 50
                        for (i in 0 until len) {
                            val k = start + i
                            if (k !in 0 until n) continue
                            val fade = min(1f, min(i, len - i).toFloat() / edge)
                            val g = mix.gameAudioVolume * (1f - 0.5f * mix.duckingAttenuation * duck[k]) * fade
                            bus.left[k] += l[i] * g
                            bus.right[k] += r[i] * g
                        }
                    }
                }
                at += seg.durUs
            }
        }

        // ② 효과음
        plan.cues.forEach { cue ->
            val mono = cue.file?.let { f -> AudioDecoder.decode(f)?.let { s -> FloatArray(s.frames) { (s.left[it] + s.right[it]) * 0.5f } } }
                ?: cue.synth?.let { AudioDsp.synthSfx(it) }
                ?: return@forEach
            val start = frameOf(cue.atUs)
            for (i in mono.indices) {
                val k = start + i
                if (k in 0 until n) { bus.left[k] += mono[i] * cue.gain; bus.right[k] += mono[i] * cue.gain }
            }
        }

        // ① 보이스 (최우선) + 길이 맞춤: 무전 필터를 쓰면 보이스 앞뒤에 무전 잡음을 깔아 구간을 채움
        voiceBuffers.forEach { (start, s, _) ->
            if (mix.radioFilterMix > 0.05f) {
                val padBefore = MIX_RATE / 4
                val padAfter = MIX_RATE / 3
                val hiss = AudioDsp.radioHiss(s.size + padBefore + padAfter, MIX_RATE, 0.006f * mix.radioFilterMix)
                val h0 = start - padBefore
                for (i in hiss.indices) {
                    val k = h0 + i
                    val env = min(1f, min(i, hiss.size - i).toFloat() / (MIX_RATE / 20))
                    if (k in 0 until n) { bus.left[k] += hiss[i] * env; bus.right[k] += hiss[i] * env }
                }
            }
            for (i in s.indices) {
                val k = start + i
                if (k in 0 until n) { bus.left[k] += s[i] * 1.1f; bus.right[k] += s[i] * 1.1f }
            }
        }
        return bus
    }

    /** 덕킹 곡선: 대사 시작 [attackMs] 전부터 미리 줄이고, 끝난 뒤 [releaseMs] 동안 천천히 복귀 */
    private fun smoothEnvelope(mask: FloatArray, attackMs: Int, releaseMs: Int): FloatArray {
        val a = 1f / (MIX_RATE * attackMs / 1000f)
        val r = 1f / (MIX_RATE * releaseMs / 1000f)
        val out = FloatArray(mask.size)
        var v = 0f
        for (i in mask.indices) { v = if (mask[i] > 0f) 1f else max(0f, v - r); out[i] = v }
        v = 0f
        for (i in mask.indices.reversed()) { v = if (mask[i] > 0f) 1f else max(0f, v - a); out[i] = max(out[i], v) }
        return out
    }

    private fun fadeTail(bus: StereoPcm, frames: Int) {
        val n = bus.frames
        for (i in 0 until min(frames, n)) {
            val g = i.toFloat() / frames
            bus.left[n - 1 - i] *= g
            bus.right[n - 1 - i] *= g
        }
    }

    // ─────────── 유틸 ───────────

    private fun durationUs(f: File): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(f.absolutePath)
            (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000
        } finally {
            r.release()
        }
    }

    private fun wavDurationUs(f: File): Long = WavIO.readMono(f)?.durationUs ?: 0L

    /** 프리즈 프레임: 원본에서 한 장 뽑아 9:16 으로 */
    private fun grabFrame(raw: File, atUs: Long, out: File) {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(raw.absolutePath)
            val bmp = r.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: error("프리즈 프레임을 뽑지 못했어요")
            val tmp = File(out.parentFile, "freeze_src.png")
            FramePainter.save(bmp, tmp)
            FramePainter.prepareStill(tmp, out)
            tmp.delete()
        } finally {
            r.release()
        }
    }
}
