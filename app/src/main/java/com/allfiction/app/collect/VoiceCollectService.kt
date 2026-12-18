package com.allfiction.app.collect

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.allfiction.app.MainActivity
import com.allfiction.app.core.AppPaths
import com.allfiction.app.core.Notifications
import com.allfiction.app.work.PipelineScheduler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/** 목소리 수집 모드 상태 (화면 표시용) */
data class VoiceCollectSnapshot(
    val running: Boolean = false,
    val elapsedSec: Int = 0,
    /** 실제로 소리가 있어서 저장된 길이 */
    val savedSec: Int = 0,
    val levelDb: Float = -90f,
    val warning: String? = null,
    val lastMessage: String? = null,
)

object VoiceCollectBus {
    private val _state = MutableStateFlow(VoiceCollectSnapshot())
    val state: StateFlow<VoiceCollectSnapshot> = _state
    fun update(block: (VoiceCollectSnapshot) -> VoiceCollectSnapshot) = _state.update(block)
}

/**
 * 목소리 수집 모드.
 *
 * 화면 공유 동의 1번 → 다른 앱에서 음악·영상·드라마를 틀면 그 소리를 녹음합니다.
 * 폰은 **녹음만** 합니다 (조용한 구간은 건너뛰고 5분 단위 m4a 로 저장). 목소리 분리·억양 학습은
 * 웹앱(PC)이 하므로 AI 모델이 폰에 없고, 배터리·발열 부담은 일반 녹음 수준입니다.
 *
 * 녹음을 막아 둔 앱(일부 음악 앱)은 무음으로 들어옵니다 → 20초 동안 완전 무음이면 경고합니다.
 */
class VoiceCollectService : Service() {

    companion object {
        private const val TAG = "VoiceCollect"
        const val ACTION_START = "com.allfiction.app.collect.START"
        const val ACTION_STOP = "com.allfiction.app.collect.STOP"
        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_RESULT_DATA = "resultData"
        private const val EXTRA_SOURCE = "sourcePackage"

        /** FLO (드림어스컴퍼니) 음악 앱 */
        const val FLO_PACKAGE = "skplanet.musicmate"

        /** 파일 이름에 붙는 출처 표시 (웹앱이 이걸 보고 ‘폰 · FLO’ 처럼 보여 줘요) */
        fun sourceTag(pkg: String?): String = when (pkg) {
            null -> ""
            FLO_PACKAGE -> "flo_"
            else -> "app_"
        }

        private const val SAMPLE_RATE = 48_000
        private const val CHANNELS = 2
        private const val CHUNK_FRAMES = SAMPLE_RATE / 10        // 100ms
        private const val BITRATE = 160_000
        /** 이보다 크면 '소리 있음' */
        private const val GATE_DB = -55f
        /** 이보다 작으면 디지털 무음 (녹음 차단 의심) */
        private const val SILENCE_DB = -85f
        private const val HANGOVER_CHUNKS = 15                   // 1.5초
        private const val SEGMENT_SEC = 300                      // 5분마다 파일 나눔
        private const val MAX_SESSION_SEC = 60 * 60              // 최대 1시간
        private const val MIN_SEGMENT_SEC = 5

        /** [sourcePackage] 를 주면 그 앱이 내는 소리만 녹음해요 (게임·알림·다른 앱 소리 제외). */
        fun startIntent(context: Context, resultCode: Int, data: Intent, sourcePackage: String? = null): Intent =
            Intent(context, VoiceCollectService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
                .putExtra(EXTRA_SOURCE, sourcePackage)

        fun stopIntent(context: Context): Intent =
            Intent(context, VoiceCollectService::class.java).setAction(ACTION_STOP)
    }

    @Volatile private var running = false
    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private val main = Handler(Looper.getMainLooper())
    private var sourcePackage: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start(intent)
            ACTION_STOP -> stopCollecting("목소리 수집을 마쳤어요.")
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopCollecting(null)
        super.onDestroy()
    }

    private fun start(intent: Intent) {
        if (running) return
        startForeground(Notifications.ID_VOICE_COLLECT, notification("준비 중…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data = intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        if (code != Activity.RESULT_OK || data == null) return fail("화면 공유 동의 정보가 없어요.")
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return fail("오디오 녹음 권한이 없어요.")
        val mp = runCatching { getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data) }.getOrNull()
            ?: return fail("화면 공유를 시작하지 못했어요. 다시 눌러 주세요.")
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { if (running) main.post { stopCollecting("시스템이 화면 공유를 중단했어요.") } }
        }, main)

        val source = intent.getStringExtra(EXTRA_SOURCE)
        sourcePackage = source
        val builder = AudioPlaybackCaptureConfiguration.Builder(mp)
        if (source != null) {
            // 그 앱의 소리만 (UID 로 거름). 설치 안 되어 있으면 멈춰요.
            val uid = runCatching { packageManager.getApplicationInfo(source, 0).uid }.getOrNull()
                ?: run { runCatching { mp.stop() }; return fail("${appLabel(source)} 앱이 설치되어 있지 않아요.") }
            builder.addMatchingUid(uid)
        } else {
            builder.addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
        }
        val config = builder.build()
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
                )
                .setBufferSizeInBytes(max(minBuf, CHUNK_FRAMES * CHANNELS * 2 * 4))
                .setAudioPlaybackCaptureConfig(config)
                .build()
        } catch (e: Exception) {
            return fail("녹음 장치를 열지 못했어요: ${e.message}")
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) return fail("녹음 장치 초기화 실패")
        record = rec
        running = true
        val hint = if (source != null) "${appLabel(source)}에서 음악을 틀어 주세요. 그 앱 소리만 녹음해요." else "다른 앱에서 음악·영상을 틀어 주세요"
        VoiceCollectBus.update { VoiceCollectSnapshot(running = true, lastMessage = hint) }
        updateNotification(hint)
        rec.startRecording()
        thread = Thread({ loop(rec) }, "voice-collect").also { it.start() }
    }

    private fun loop(rec: AudioRecord) {
        val dir = AppPaths(this).collectVoice
        val pcm = ShortArray(CHUNK_FRAMES * CHANNELS)
        var writer: SegmentWriter? = null
        var hangover = 0
        var chunks = 0
        var savedChunks = 0
        var loudestDb = -120f
        var warned = false
        try {
            while (running) {
                val n = rec.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
                if (n < 0) break
                if (n == 0) continue
                chunks++
                val db = rmsDb(pcm, n)
                loudestDb = max(loudestDb, db)
                if (db > GATE_DB) hangover = HANGOVER_CHUNKS else if (hangover > 0) hangover--
                if (hangover > 0) {
                    val w = writer ?: SegmentWriter(File(dir, "voice_${sourceTag(sourcePackage)}${stamp()}.m4a")).also { writer = it }
                    w.write(pcm, n)
                    savedChunks++
                    if (w.seconds >= SEGMENT_SEC) {
                        w.finish(); writer = null
                        PipelineScheduler.enqueueCloudSync(this)
                    }
                }
                // 20초 동안 완전 무음 → 녹음 차단 의심
                if (!warned && chunks == 200 && loudestDb < SILENCE_DB) {
                    warned = true
                    val who = sourcePackage?.let { appLabel(it) } ?: "재생 중인 앱"
                    val msg = "20초 동안 소리가 전혀 안 잡혀요. 음악이 재생 중이라면 ${who}이(가) 녹음을 막아 둔 거예요(저작권 보호). " +
                        "이 경우 폰에서는 녹음할 방법이 없어요. 갖고 있는 음원 파일을 ‘파일 가져오기’로 넣어 주세요."
                    VoiceCollectBus.update { it.copy(warning = msg) }
                    main.post { updateNotification("소리가 안 잡혀요 – 녹음을 막은 앱일 수 있어요") }
                }
                if (chunks % 10 == 0) {
                    val sec = chunks / 10
                    VoiceCollectBus.update { it.copy(elapsedSec = sec, savedSec = savedChunks / 10, levelDb = db) }
                    if (sec % 30 == 0) main.post { updateNotification("녹음 ${sec / 60}분 ${sec % 60}초 · 저장 ${savedChunks / 10}초") }
                    if (sec >= MAX_SESSION_SEC) {
                        main.post { stopCollecting("1시간이 지나 자동으로 멈췄어요.") }
                        break
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "loop", e)
            VoiceCollectBus.update { it.copy(warning = "녹음 오류: ${e.message}") }
        } finally {
            writer?.let { w ->
                runCatching { w.finish() }
                if (w.seconds < MIN_SEGMENT_SEC) w.file.delete()
            }
            PipelineScheduler.enqueueCloudSync(this)
        }
    }

    private fun stopCollecting(message: String?) {
        if (!running && record == null) return
        running = false
        runCatching { record?.stop() }
        thread?.join(2_000)
        thread = null
        runCatching { record?.release() }
        record = null
        runCatching { projection?.stop() }
        projection = null
        VoiceCollectBus.update { it.copy(running = false, lastMessage = message ?: it.lastMessage) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun fail(message: String) {
        VoiceCollectBus.update { VoiceCollectSnapshot(running = false, warning = message) }
        running = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun rmsDb(pcm: ShortArray, n: Int): Float {
        var sum = 0.0
        for (i in 0 until n) { val v = pcm[i] / 32768.0; sum += v * v }
        val rms = sqrt(sum / max(1, n))
        return if (rms <= 1e-9) -120f else (20 * log10(rms)).toFloat()
    }

    private fun appLabel(pkg: String): String = when (pkg) {
        FLO_PACKAGE -> "FLO"
        else -> runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun notification(text: String): Notification =
        Notification.Builder(this, Notifications.CHANNEL_CAPTURE)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("ALL Fiction 목소리 수집")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, 10, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(
                Notification.Action.Builder(null, "수집 끝내기",
                    PendingIntent.getService(this, 11, stopIntent(this), PendingIntent.FLAG_IMMUTABLE)).build()
            )
            .build()

    private fun updateNotification(text: String) {
        if (!running) return
        getSystemService(android.app.NotificationManager::class.java).notify(Notifications.ID_VOICE_COLLECT, notification(text))
    }

    /** PCM → AAC(m4a) 한 파일 */
    private class SegmentWriter(val file: File) {
        private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        private val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        private var track = -1
        private var framesIn = 0L
        private val info = MediaCodec.BufferInfo()
        val seconds: Int get() = (framesIn / SAMPLE_RATE).toInt()

        init {
            file.parentFile?.mkdirs()
            val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_FRAMES * CHANNELS * 2)
            }
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        }

        fun write(pcm: ShortArray, n: Int) {
            var off = 0
            while (off < n) {
                val idx = codec.dequeueInputBuffer(10_000)
                if (idx < 0) { drain(false); continue }
                val buf = codec.getInputBuffer(idx)!!.order(ByteOrder.LITTLE_ENDIAN)
                buf.clear()
                val count = minOf(buf.remaining() / 2, n - off) / CHANNELS * CHANNELS
                buf.asShortBuffer().put(pcm, off, count)
                codec.queueInputBuffer(idx, 0, count * 2, framesIn * 1_000_000L / SAMPLE_RATE, 0)
                framesIn += count / CHANNELS
                off += count
                drain(false)
            }
        }

        fun finish() {
            val idx = codec.dequeueInputBuffer(50_000)
            if (idx >= 0) codec.queueInputBuffer(idx, 0, 0, framesIn * 1_000_000L / SAMPLE_RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)
            runCatching { codec.stop() }
            codec.release()
            if (track >= 0) runCatching { muxer.stop() }
            muxer.release()
            if (track < 0) file.delete()
        }

        private fun drain(untilEos: Boolean) {
            var tries = 0
            while (true) {
                val out = codec.dequeueOutputBuffer(info, if (untilEos) 10_000 else 0)
                when {
                    out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat); muxer.start()
                    }
                    out >= 0 -> {
                        val b: ByteBuffer = codec.getOutputBuffer(out)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0 && track >= 0) {
                            b.position(info.offset); b.limit(info.offset + info.size)
                            muxer.writeSampleData(track, b, info)
                        }
                        codec.releaseOutputBuffer(out, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                    else -> if (!untilEos || ++tries > 100) return
                }
            }
        }
    }
}
