package com.allfiction.app.capture

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import com.allfiction.app.MainActivity
import com.allfiction.app.core.AppPaths
import com.allfiction.app.core.AudioCaptureMode
import com.allfiction.app.core.Notifications
import com.allfiction.app.core.RecordingQuality
import com.allfiction.app.core.SettingsStore
import com.allfiction.app.core.WILD_RIFT_PACKAGE
import com.allfiction.app.data.AppDatabase
import com.allfiction.app.data.ClipEntity
import com.allfiction.app.data.ClipState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import com.allfiction.app.data.fileName

/**
 * 게임 중 완전 무개입 캡처 서비스.
 *
 * MediaProjection ─┬─ VirtualDisplay → MediaCodec(H.264, 표면 직결) → 영상 링 버퍼(35초, 키프레임 정렬)
 *                  └─ AudioPlaybackCapture → ① AudioSpikeDetector(100ms RMS) ② AAC 인코더 → 오디오 링 버퍼
 *
 * 피크가 마킹되면 T+8초에 링 버퍼에서 T-22초 ~ T+8초(30초)를 잘라 MP4 로 저장하고 DB 에 CAPTURED 로 기록합니다.
 * 판이 끝나면(게임 90초 이상 백그라운드 · 25분 경과 · 알림의 '이번 판 마무리' · 캡처 종료) 상위 N개만 렌더 대기로 넘깁니다.
 *
 * Android 14+ 규칙:
 *  - startForeground(type=mediaProjection) → getMediaProjection() 순서
 *  - 콜백 등록을 createVirtualDisplay 보다 먼저
 *  - 동의 토큰 1개당 createVirtualDisplay 1번 → 일시정지는 setSurface(null) + 인코더 SUSPEND 로 처리
 */
class RingBufferCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.allfiction.app.capture.START"
        const val ACTION_STOP = "com.allfiction.app.capture.STOP"
        const val ACTION_END_MATCH = "com.allfiction.app.capture.END_MATCH"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"

        private const val TAG = "RingBufferCapture"
        private const val RING_US = 35_000_000L
        private const val PRE_ROLL_US = 22_000_000L
        private const val POST_ROLL_US = 8_000_000L
        /** 게임이 앞에 온 직후(실행 로고·로비 음악)는 하이라이트로 치지 않음 */
        private const val START_WARMUP_MS = 45_000L
        private const val MIN_CLIP_US = 5_000_000L
        private const val MATCH_MAX_MS = 25 * 60 * 1000L
        private const val BACKGROUND_ENDS_MATCH_MS = 90_000L

        private const val SAMPLE_RATE = 48_000
        private const val CHANNELS = 2
        private const val CHUNK_FRAMES = SAMPLE_RATE / 10   // 100ms
        private const val CHUNK_US = 100_000L
        private const val AAC_BITRATE = 128_000

        fun startIntent(context: Context, resultCode: Int, data: Intent): Intent =
            Intent(context, RingBufferCaptureService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)

        fun actionIntent(context: Context, action: String): Intent =
            Intent(context, RingBufferCaptureService::class.java).setAction(action)
    }

    private class PendingMarker(
        val markerId: Int,
        val timeUs: Long,
        val wallMs: Long,
        var score: Float,
        var merged: Int,
        var job: Job? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val matchDispatcher = Dispatchers.Default.limitedParallelism(1)

    private lateinit var nm: NotificationManager
    private lateinit var paths: AppPaths
    private val settings by lazy { SettingsStore.get(this) }
    private val dao by lazy { AppDatabase.get(this).clipDao() }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var audioRecord: AudioRecord? = null
    private var audioEncoder: MediaCodec? = null
    private var callbackThread: HandlerThread? = null
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null
    private var monitor: ForegroundGameMonitor? = null
    private var log: CaptureLog? = null
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null

    @Volatile private var running = false
    @Volatile private var recordingActive = false
    @Volatile private var thermalPaused = false
    @Volatile private var videoClockOffsetUs: Long? = null

    private val videoRing = EncodedRingBuffer(RING_US, alignToKeyFrames = true)
    private val audioRing = EncodedRingBuffer(RING_US, alignToKeyFrames = false)
    private lateinit var detector: AudioSpikeDetector

    // ─── 판(match) 상태: matchDispatcher 에서만 바꿉니다 ───
    private var matchId: String? = null
    private var matchActiveMs = 0L
    private var foregroundSinceMs = 0L
    @Volatile private var thermalModerate = false
    private var currentBitrate = 6_000_000
    private var lastTickMs = 0L
    private var clipIdx = 0
    private var markersThisMatch = 0
    private var clipsSavedThisMatch = 0
    private val pending = LinkedHashMap<Int, PendingMarker>()
    private val savedClipIds = HashMap<Int, Long>()
    private var backgroundSinceMs: Long? = null
    private var gameForeground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        nm = getSystemService(NotificationManager::class.java)
        paths = AppPaths(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start(intent)
            ACTION_END_MATCH -> scope.launch(matchDispatcher) { endMatch("사용자가 판 마무리") }
            ACTION_STOP -> shutdown("캡처를 종료했어요.")
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // 시스템이 서비스를 내리는 경우: 메인 스레드를 오래 막지 않도록 판 마무리는 건너뜀
        // (CAPTURED 로 남은 클립은 다음 앱 실행 때 MatchFinalizer.finalizeOrphans 가 정리)
        if (running) shutdownBlocking("서비스 종료", finalizeMatch = false)
        scope.cancel()
        super.onDestroy()
    }

    // ───────────────────────── 시작 ─────────────────────────

    @SuppressLint("MissingPermission")
    private fun start(intent: Intent) {
        if (running) return
        // 1) 반드시 먼저 포그라운드 서비스로 승격
        startForeground(
            Notifications.ID_CAPTURE,
            buildNotification("캡처 준비 중…"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        if (resultCode != Activity.RESULT_OK || resultData == null) return fail("화면 공유 동의 정보가 없어요. ‘매치 준비’를 다시 눌러 주세요.")
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return fail("오디오 녹음 권한이 없어요.")
        }

        val s = settings.current
        detector = AudioSpikeDetector(s.sensitivity.riseDb, s.cooldownSec * 1000L)

        // 2) MediaProjection + 콜백 (createVirtualDisplay 보다 먼저)
        val mp = try {
            getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, resultData)
        } catch (e: Exception) {
            null
        } ?: return fail("화면 캡처를 시작하지 못했어요. 동의는 1회용이라 다시 눌러 주세요.")
        projection = mp
        val cbThread = HandlerThread("capture-callbacks").also { it.start() }
        callbackThread = cbThread
        val cbHandler = Handler(cbThread.looper)
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (running) shutdown("시스템이 화면 공유를 중단했어요 (화면 잠금·공유 중지 등).")
            }
        }, cbHandler)

        try {
            setupVideo(mp, s.quality, cbHandler)
            setupAudio(mp, s.captureMode)
        } catch (e: Exception) {
            Log.e(TAG, "setup", e)
            return fail("캡처 장치 준비 실패: ${e.message}")
        }

        log = CaptureLog.open(
            this,
            "감도 ${s.sensitivity.label}(+${s.sensitivity.riseDb}dB) · 쿨다운 ${s.cooldownSec}s · 품질 ${s.quality.label} · 소리 ${s.captureMode.label}",
        )
        running = true
        CaptureBus.update {
            CaptureSnapshot(running = true, lastMessage = "와일드 리프트를 기다리는 중", videoSize = it.videoSize)
        }

        videoThread = Thread({ drainVideoLoop() }, "video-drain").also { it.start() }
        audioThread = Thread({ audioLoop() }, "audio-capture").also { it.start() }
        registerThermalGuard()

        val mon = ForegroundGameMonitor(this).also { monitor = it }
        mon.start(scope)
        scope.launch {
            mon.state.map { it.gameForeground to it.usageAccess }.distinctUntilChanged().collect { (fg, access) ->
                withContext(matchDispatcher) { onForegroundChanged(fg, access) }
            }
        }
        scope.launch {
            while (isActive) {
                delay(1_000)
                withContext(matchDispatcher) { tick() }
            }
        }
    }

    private fun setupVideo(mp: MediaProjection, quality: RecordingQuality, handler: Handler) {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val encoder = MediaCodec.createEncoderByType(mime)
        val caps = encoder.codecInfo.getCapabilitiesForType(mime).videoCapabilities
            ?: error("H.264 영상 인코더 정보를 읽지 못했어요")
        val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val longSide = max(bounds.width(), bounds.height())
        val shortSide = min(bounds.width(), bounds.height())
        var w = longSide
        var h = shortSide
        if (quality.shortSide in 1 until shortSide) {
            val scale = quality.shortSide.toFloat() / shortSide
            w = (longSide * scale).roundToInt()
            h = quality.shortSide
        }
        w = w / 16 * 16
        h = h / 16 * 16
        while (!caps.isSizeSupported(w, h) && h > 360) {
            w = (w * 0.9f).toInt() / 16 * 16
            h = (h * 0.9f).toInt() / 16 * 16
        }
        val fps = if (caps.areSizeAndRateSupported(w, h, quality.fps.toDouble())) quality.fps else 30
        val bitrate = caps.bitrateRange.clamp(quality.bitrate)
        currentBitrate = bitrate

        val format = MediaFormat.createVideoFormat(mime, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)              // 1초 GOP → 자를 때 정확도 ±1초
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 2_000_000L / fps) // 정지 화면에서도 GOP 유지
        }
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = encoder.createInputSurface()
        encoder.start()
        // 게임이 앞에 오기 전까지는 인코딩을 멈춰 둡니다
        encoder.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_SUSPEND, 1) })
        videoEncoder = encoder
        inputSurface = surface

        virtualDisplay = mp.createVirtualDisplay(
            "ALLFiction-capture", w, h, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            null, // 일시정지 상태로 시작 → 게임이 앞에 오면 setSurface
            null, handler,
        )
        CaptureBus.update { it.copy(videoSize = "${w}×${h} · ${fps}fps · ${bitrate / 1_000_000}Mbps") }
    }

    @SuppressLint("MissingPermission")
    private fun setupAudio(mp: MediaProjection, mode: AudioCaptureMode) {
        val config = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
        if (mode == AudioCaptureMode.WILD_RIFT_ONLY) {
            try {
                config.addMatchingUid(packageManager.getApplicationInfo(WILD_RIFT_PACKAGE, 0).uid)
            } catch (_: PackageManager.NameNotFoundException) {
                // 설치 안 됨 → 전체 소리로
            }
        }
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(max(minBuf, CHUNK_FRAMES * CHANNELS * 2 * 4))
            .setAudioPlaybackCaptureConfig(config.build())
            .build()
        check(rec.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord 초기화 실패" }
        audioRecord = rec

        val aac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val aacFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_FRAMES * CHANNELS * 2)
        }
        aac.configure(aacFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        aac.start()
        audioEncoder = aac
        rec.startRecording()
    }

    // ───────────────────────── 영상 인코더 출력 → 링 버퍼 ─────────────────────────

    private fun drainVideoLoop() {
        val enc = videoEncoder ?: return
        val info = MediaCodec.BufferInfo()
        while (running) {
            val idx = try {
                enc.dequeueOutputBuffer(info, 20_000)
            } catch (e: IllegalStateException) {
                break
            }
            when {
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> videoRing.format = enc.outputFormat
                idx >= 0 -> {
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!isConfig && info.size > 0 && recordingActive && !thermalPaused) {
                        val buf = enc.getOutputBuffer(idx)
                        if (buf != null) {
                            val bytes = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.get(bytes, 0, info.size)
                            videoRing.add(
                                EncodedSample(
                                    bytes,
                                    alignVideoClock(info.presentationTimeUs),
                                    info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0,
                                )
                            )
                        }
                    }
                    enc.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        }
    }

    /** 화면 프레임 시각은 보통 System.nanoTime 과 같은 시계지만, 다르면 한 번 맞춰 둡니다. */
    private fun alignVideoClock(ptsUs: Long): Long {
        val offset = videoClockOffsetUs ?: run {
            val now = System.nanoTime() / 1000
            val o = if (abs(now - ptsUs) > 5_000_000L) now - ptsUs else 0L
            videoClockOffsetUs = o
            o
        }
        return ptsUs + offset
    }

    // ───────────────────────── 오디오: 피크 감지 + AAC 링 버퍼 ─────────────────────────

    private fun audioLoop() {
        val rec = audioRecord ?: return
        val pcm = ShortArray(CHUNK_FRAMES * CHANNELS)
        val bytes = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        val info = MediaCodec.BufferInfo()
        var lastPtsUs = 0L
        var chunk = 0
        while (running) {
            val n = rec.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
            if (n < 0) {
                if (running) CaptureBus.update { it.copy(error = "오디오 읽기 오류 ($n)") }
                break
            }
            if (n == 0) continue
            val durUs = n.toLong() / CHANNELS * 1_000_000L / SAMPLE_RATE
            val ptsUs = max(System.nanoTime() / 1000 - durUs, lastPtsUs + 1)
            lastPtsUs = ptsUs

            if (!recordingActive) continue

            // ① 피크 감지
            val event = detector.process(pcm, n, ptsUs)
            if (event != null) scope.launch(matchDispatcher) { onSpike(event) }

            // ② AAC 인코딩 → 오디오 링 버퍼
            bytes.clear()
            bytes.asShortBuffer().put(pcm, 0, n)
            bytes.limit(n * 2)
            feedAac(bytes, ptsUs, info)

            if (++chunk % 10 == 0) {
                CaptureBus.update { it.copy(rmsDb = detector.lastRmsDb, baselineDb = detector.baselineDb) }
            }
        }
    }

    private fun feedAac(data: ByteBuffer, ptsUs: Long, info: MediaCodec.BufferInfo) {
        val enc = audioEncoder ?: return
        try {
            var offsetBytes = 0
            val total = data.limit()
            while (offsetBytes < total) {
                val inIdx = enc.dequeueInputBuffer(10_000)
                if (inIdx < 0) break // 인코더가 밀렸으면 이번 조각은 버림 (피크 감지는 영향 없음)
                val inBuf = enc.getInputBuffer(inIdx) ?: break
                inBuf.clear()
                val len = min(inBuf.remaining(), total - offsetBytes)
                val slice = data.duplicate()
                slice.position(offsetBytes)
                slice.limit(offsetBytes + len)
                inBuf.put(slice)
                val pieceUs = ptsUs + offsetBytes.toLong() / (CHANNELS * 2) * 1_000_000L / SAMPLE_RATE
                enc.queueInputBuffer(inIdx, 0, len, pieceUs, 0)
                offsetBytes += len
            }
            while (true) {
                val outIdx = enc.dequeueOutputBuffer(info, 0)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> audioRing.format = enc.outputFormat
                    outIdx >= 0 -> {
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!isConfig && info.size > 0) {
                            val out = enc.getOutputBuffer(outIdx)
                            if (out != null) {
                                val b = ByteArray(info.size)
                                out.position(info.offset)
                                out.get(b, 0, info.size)
                                audioRing.add(EncodedSample(b, info.presentationTimeUs, true))
                            }
                        }
                        enc.releaseOutputBuffer(outIdx, false)
                    }
                    else -> break
                }
            }
        } catch (e: IllegalStateException) {
            Log.w(TAG, "aac", e)
        }
    }

    // ───────────────────────── 포그라운드 · 판 관리 (matchDispatcher) ─────────────────────────

    private fun onForegroundChanged(fg: Boolean, usageAccess: Boolean) {
        gameForeground = fg
        if (fg) {
            backgroundSinceMs = null
            foregroundSinceMs = System.currentTimeMillis()
            if (matchId == null) startMatch()
            setRecording(true)
        } else {
            backgroundSinceMs = System.currentTimeMillis()
            setRecording(false)
        }
        CaptureBus.update { it.copy(gameForeground = fg, usageAccess = usageAccess, recordingVideo = recordingActive) }
        log?.line(if (fg) "GAME_FOREGROUND" else "GAME_BACKGROUND")
        refreshNotification()
    }

    private fun setRecording(active: Boolean) {
        if (active == recordingActive) return
        val enc = videoEncoder ?: return
        applyVideoState(enc, active && !thermalPaused)
        recordingActive = active
        if (active) {
            videoRing.clear()
            audioRing.clear()
        }
        detector.resetBaseline()
    }

    /** 인코더·가상 화면을 실제로 켜고 끔 (끄면 GPU·인코더가 쉬어서 발열이 줄어요) */
    private var videoOn = false
    private fun applyVideoState(enc: MediaCodec, on: Boolean) {
        if (on == videoOn) return
        videoOn = on
        if (on) {
            virtualDisplay?.surface = inputSurface
            enc.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_SUSPEND, 0)
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } else {
            enc.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_SUSPEND, 1) })
            virtualDisplay?.surface = null
        }
    }

    private fun startMatch() {
        val id = "m" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        matchId = id
        matchActiveMs = 0
        clipIdx = 0
        markersThisMatch = 0
        clipsSavedThisMatch = 0
        savedClipIds.clear()
        detector.resetAll()
        log?.line("MATCH_START", note = id)
        CaptureBus.update { it.copy(matchId = id, markersThisMatch = 0, clipsSavedThisMatch = 0, matchElapsedSec = 0) }
    }

    private suspend fun tick() {
        val now = System.currentTimeMillis()
        if (lastTickMs != 0L && recordingActive) matchActiveMs += now - lastTickMs
        lastTickMs = now
        val bg = backgroundSinceMs
        when {
            matchId != null && !gameForeground && bg != null && now - bg >= BACKGROUND_ENDS_MATCH_MS ->
                endMatch("게임이 ${BACKGROUND_ENDS_MATCH_MS / 1000}초 넘게 백그라운드")
            matchId != null && matchActiveMs >= MATCH_MAX_MS -> {
                endMatch("${MATCH_MAX_MS / 60000}분 경과")
                if (gameForeground) startMatch()
            }
        }
        val vSec = videoRing.newestPtsUs()?.let { n -> videoRing.oldestPtsUs()?.let { o -> ((n - o) / 1_000_000).toInt() } } ?: 0
        CaptureBus.update {
            it.copy(
                matchElapsedSec = matchActiveMs / 1000,
                recordingVideo = recordingActive && !thermalPaused,
                ringSeconds = vSec,
                ringMegabytes = ((videoRing.sizeBytes + audioRing.sizeBytes) / 1_000_000).toInt(),
            )
        }
        if ((now / 1000) % 5 == 0L) refreshNotification()
    }

    private fun onSpike(e: AudioSpikeDetector.Event) {
        when (e) {
            is AudioSpikeDetector.Event.NewMarker -> {
                if (System.currentTimeMillis() - foregroundSinceMs < START_WARMUP_MS) {
                    log?.line("MARKER_SKIP", detector.lastRmsDb, detector.baselineDb, e.intensity, "게임 시작 직후(로고·로비)")
                    return
                }
                if (matchId == null) startMatch()
                val wallMs = System.currentTimeMillis() - (System.nanoTime() / 1000 - e.timeUs) / 1000
                val m = PendingMarker(e.markerId, e.timeUs, wallMs, e.intensity, 1)
                pending[e.markerId] = m
                markersThisMatch++
                m.job = scope.launch(matchDispatcher) {
                    delay(POST_ROLL_US / 1000 + 300)
                    extract(m, e.timeUs + POST_ROLL_US)
                }
                log?.line("MARKER", detector.lastRmsDb, detector.baselineDb, e.intensity, "id=${e.markerId}")
                CaptureBus.update { it.copy(markersThisMatch = markersThisMatch, lastMessage = "하이라이트 감지! (강도 ${(e.intensity * 100).roundToInt()})") }
            }
            is AudioSpikeDetector.Event.Merge -> {
                val p = pending[e.markerId]
                if (p != null) {
                    p.score = max(p.score, e.intensity)
                    p.merged++
                } else {
                    savedClipIds[e.markerId]?.let { id ->
                        scope.launch(Dispatchers.IO) { dao.mergePeak(id, e.intensity, System.currentTimeMillis()) }
                    }
                }
                log?.line("MERGE", detector.lastRmsDb, detector.baselineDb, e.intensity, "id=${e.markerId}")
            }
        }
    }

    /** 링 버퍼에서 T-22s ~ [endUs] 를 잘라 저장 (matchDispatcher 에서 호출) */
    private suspend fun extract(m: PendingMarker, endUs: Long) {
        pending.remove(m.markerId)
        val match = matchId ?: return
        val vFormat = videoRing.format
        val video = videoRing.snapshot(m.timeUs - PRE_ROLL_US, endUs)
        if (vFormat == null || video.isEmpty() || video.last().ptsUs - video.first().ptsUs < MIN_CLIP_US) {
            log?.line("CLIP_SKIP", score = m.score, note = "영상 부족 frames=${video.size}")
            return
        }
        val audio = audioRing.snapshot(video.first().ptsUs, endUs)
        val idx = clipIdx++
        val clip = ClipEntity(
            matchId = match,
            timestampMs = m.wallMs,
            clipIdx = idx,
            intensityScore = m.score,
            mergedPeakCount = m.merged,
            state = ClipState.CAPTURED,
            worldPresetId = settings.current.world.presetId,
        )
        val file = File(paths.rawClips, clip.fileName)
        try {
            val r = withContext(Dispatchers.IO) { ClipMuxer.write(file, vFormat, video, audioRing.format, audio) }
            val id = withContext(Dispatchers.IO) { dao.insert(clip.copy(rawPath = file.absolutePath)) }
            if (id > 0) savedClipIds[m.markerId] = id
            clipsSavedThisMatch++
            log?.line("CLIP", score = m.score, note = "${file.name} ${r.durationUs / 1_000_000}s v=${r.videoFrames} a=${r.audioFrames} merged=${m.merged}")
            CaptureBus.update { it.copy(clipsSavedThisMatch = clipsSavedThisMatch, lastMessage = "클립 저장 ${clipsSavedThisMatch}개") }
        } catch (e: Exception) {
            Log.e(TAG, "extract", e)
            file.delete()
            log?.line("CLIP_FAIL", score = m.score, note = e.message ?: "")
        }
    }

    /** 대기 중인 마커를 지금 있는 만큼으로 바로 저장 */
    private suspend fun flushPending() {
        val nowUs = System.nanoTime() / 1000
        pending.values.toList().forEach { p ->
            p.job?.cancel()
            extract(p, min(nowUs, p.timeUs + POST_ROLL_US))
        }
    }

    private suspend fun endMatch(reason: String) {
        val id = matchId ?: return
        flushPending()
        matchId = null
        matchActiveMs = 0
        log?.line("MATCH_END", note = "$id · $reason · clips=$clipsSavedThisMatch")
        com.allfiction.app.render.RenderGuard.markMatchEnded(applicationContext)
        val kept = withContext(Dispatchers.IO) { MatchFinalizer.finalize(applicationContext, id) }
        CaptureBus.update {
            it.copy(matchId = null, lastMessage = "판 종료 ($reason): 하이라이트 ${kept}개를 렌더 대기로 넘겼어요.")
        }
        refreshNotification()
    }

    // ───────────────────────── 발열 가드 ─────────────────────────

    private fun registerThermalGuard() {
        val pm = getSystemService(PowerManager::class.java)
        val l = PowerManager.OnThermalStatusChangedListener { status ->
            // SEVERE 부터 영상 인코딩을 실제로 멈추고(소리 감지는 계속), MODERATE 면 비트레이트를 낮춥니다
            val paused = status >= PowerManager.THERMAL_STATUS_SEVERE ||
                (thermalPaused && status >= PowerManager.THERMAL_STATUS_MODERATE)
            val moderate = status >= PowerManager.THERMAL_STATUS_MODERATE
            if (moderate != thermalModerate) {
                thermalModerate = moderate
                videoEncoder?.let { enc ->
                    runCatching {
                        enc.setParameters(Bundle().apply {
                            putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, if (moderate) (currentBitrate * 0.6).toInt() else currentBitrate)
                        })
                    }
                }
                log?.line(if (moderate) "THERMAL_BITRATE_DOWN" else "THERMAL_BITRATE_UP", note = "status=$status")
            }
            if (paused != thermalPaused) {
                thermalPaused = paused
                videoEncoder?.let { applyVideoState(it, recordingActive && !paused) }
                log?.line(if (paused) "THERMAL_PAUSE" else "THERMAL_RESUME", note = "status=$status")
                CaptureBus.update { it.copy(thermalThrottled = paused, lastMessage = if (paused) "기기가 뜨거워 영상 녹화를 잠시 멈췄어요" else "온도가 내려가 녹화를 재개했어요") }
            }
        }
        pm.addThermalStatusListener(mainExecutor, l)
        thermalListener = l
    }

    // ───────────────────────── 종료 ─────────────────────────

    private fun shutdown(message: String) {
        scope.launch(Dispatchers.IO) { shutdownBlocking(message) }
    }

    @Synchronized
    private fun shutdownBlocking(message: String, finalizeMatch: Boolean = true) {
        if (!running && projection == null) {
            stopSelf()
            return
        }
        // 대기 중인 클립 저장 + 판 마무리 (최대 15초)
        if (finalizeMatch) runBlocking {
            withTimeoutOrNull(15_000) {
                withContext(matchDispatcher) { endMatch("캡처 종료") }
            }
        }
        running = false
        recordingActive = false
        monitor?.stop()
        thermalListener?.let { getSystemService(PowerManager::class.java).removeThermalStatusListener(it) }
        thermalListener = null
        try { audioRecord?.stop() } catch (_: Exception) {}
        audioThread?.join(2_000)
        videoThread?.join(2_000)
        try { audioRecord?.release() } catch (_: Exception) {}
        try { audioEncoder?.stop() } catch (_: Exception) {}
        try { audioEncoder?.release() } catch (_: Exception) {}
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { videoEncoder?.stop() } catch (_: Exception) {}
        try { videoEncoder?.release() } catch (_: Exception) {}
        inputSurface?.release()
        val p = projection
        projection = null
        try { p?.stop() } catch (_: Exception) {}
        callbackThread?.quitSafely()
        audioRecord = null; audioEncoder = null; virtualDisplay = null; videoEncoder = null; inputSurface = null
        videoRing.clear(); audioRing.clear()
        log?.line("STOP", note = message)
        log?.close()
        log = null
        CaptureBus.update { CaptureSnapshot(running = false, lastMessage = message) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun fail(message: String) {
        CaptureBus.update { CaptureSnapshot(running = false, error = message) }
        running = true // shutdownBlocking 이 정리하도록
        shutdownBlocking(message)
        CaptureBus.update { it.copy(error = message) }
    }

    // ───────────────────────── 알림 ─────────────────────────

    private fun refreshNotification() {
        if (!running) return
        val s = CaptureBus.state.value
        val text = when {
            s.thermalThrottled -> "발열로 영상 녹화 일시정지 · 하이라이트 ${s.markersThisMatch}개"
            s.gameForeground -> "와일드 리프트 녹화 중 · 하이라이트 ${s.markersThisMatch}개 · 저장 ${s.clipsSavedThisMatch}개"
            else -> "와일드 리프트를 기다리는 중 (녹화 일시정지)"
        }
        nm.notify(Notifications.ID_CAPTURE, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, Notifications.CHANNEL_CAPTURE)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("ALL Fiction 하이라이트 캡처")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_save),
                    "이번 판 마무리",
                    PendingIntent.getService(this, 1, actionIntent(this, ACTION_END_MATCH), PendingIntent.FLAG_IMMUTABLE),
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                    "캡처 종료",
                    PendingIntent.getService(this, 2, actionIntent(this, ACTION_STOP), PendingIntent.FLAG_IMMUTABLE),
                ).build()
            )
            .build()
    }
}
