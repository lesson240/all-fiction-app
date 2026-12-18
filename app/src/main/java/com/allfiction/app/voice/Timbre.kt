package com.allfiction.app.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import com.allfiction.app.audio.MIX_RATE
import com.allfiction.app.audio.Resampler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 음색 입히기 (OpenVoice V2 음색 변환기, MIT, ONNX int8 ≈ 33MB).
 *
 * - 웹앱이 **본인·동의한 사람의 녹음**으로 만든 음색(256차원 값)을 `timbre.json` 으로 보내 줍니다.
 *   실존 가수·성우의 음색은 만들지 않아요 (웹앱이 동의 확인 + FLO 출처 차단).
 * - 폰은 모델을 처음 한 번 내려받고(와이파이 권장), 대사 TTS 를 만든 뒤 그 음색으로 바꿉니다.
 *   말·억양·타이밍은 그대로, 목소리 결만 바뀌어요.
 * - `strength` (0.5~1.0): 1.0 이면 만든 음색 그대로, 낮을수록 기본 TTS 결이 섞여 살짝 변형됩니다.
 */
object Timbre {
    const val SR = 22_050
    private const val N_FFT = 1024
    private const val HOP = 256
    private const val BINS = N_FFT / 2 + 1
    private const val SE_DIM = 256
    private const val NOISE_CH = 192

    /** 모델 출처: Hugging Face moonbox-dev/OpenVoiceV2-ONNX (커밋 고정 + SHA-256 검증) */
    private const val BASE = "https://huggingface.co/moonbox-dev/OpenVoiceV2-ONNX/resolve/1be2e319a10a88ff2d268eb1ec2977740df729f2/int8/"
    private data class ModelFile(val name: String, val size: Long, val sha256: String)
    private val FILES = listOf(
        ModelFile("ref_encoder.onnx", 836_521, "2e8b8b34c880b6f5759b31e7a8ee4ac0a5eeeca2362ec5d1270c10793703ad02"),
        ModelFile("converter.onnx", 32_664_984, "17c254cb33ca437f192d80e3bdc9cfdde39620aeb995a472345352e393955b64"),
    )
    val MODEL_MB: Int get() = (FILES.sumOf { it.size } / 1_000_000).toInt()

    data class State(
        val modelReady: Boolean = false,
        val downloadPct: Int = -1,
        val profileName: String? = null,
        val enabled: Boolean = false,
        val message: String? = null,
    )
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    /** [medianF0]: 음색을 뽑은 원래 녹음의 목소리 높이(Hz). 음색 모델은 높이를 안 바꿔서, TTS 높이를 여기에 맞춰요 */
    data class Profile(val name: String, val se: FloatArray, val strength: Float, val medianF0: Float? = null)

    private fun dir(ctx: Context) = File(ctx.applicationContext.filesDir, "models/openvoice_v2_int8")
    fun profileFile(ctx: Context) = File(ctx.applicationContext.filesDir, "assets/timbre.json")
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("timbre", Context.MODE_PRIVATE)

    fun isModelReady(ctx: Context): Boolean = FILES.all { File(dir(ctx), it.name).length() == it.size }

    fun refresh(ctx: Context, message: String? = null) {
        _state.update {
            it.copy(
                modelReady = isModelReady(ctx),
                profileName = loadProfile(ctx)?.name,
                enabled = prefs(ctx).getBoolean("enabled", true),
                message = message ?: it.message,
            )
        }
    }

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("enabled", on).apply()
        refresh(ctx)
    }

    /** 영상 대사에 쓸지: 사용자가 켜 두었고, 음색과 모델이 모두 있을 때 */
    fun isActive(ctx: Context): Boolean =
        prefs(ctx).getBoolean("enabled", true) && isModelReady(ctx) && profileFile(ctx).exists()

    fun loadProfile(ctx: Context): Profile? = runCatching {
        parseProfile(JSONObject(profileFile(ctx).readText()))
    }.getOrNull()

    /** timbre.json: `{ "name": "…", "se": [256개], "strength": 0.85, "consent": true }` */
    fun parseProfile(j: JSONObject): Profile? {
        if (!j.optBoolean("consent", false)) return null
        val arr = j.optJSONArray("se") ?: return null
        if (arr.length() != SE_DIM) return null
        val se = FloatArray(SE_DIM) { arr.getDouble(it).toFloat() }
        if (se.any { it.isNaN() || it.isInfinite() }) return null
        val f0 = j.optDouble("medianF0", Double.NaN).toFloat().takeIf { it in 60f..500f }
        return Profile(j.optString("name", "새 보이스"), se, j.optDouble("strength", 0.85).toFloat().coerceIn(0.5f, 1f), f0)
    }

    // ───────── 모델 내려받기 ─────────

    private val downloadLock = Mutex()

    suspend fun downloadModel(ctx: Context) = downloadLock.withLock {
        withContext(Dispatchers.IO) {
            val d = dir(ctx).apply { mkdirs() }
            val total = FILES.sumOf { it.size }
            var before = 0L
            try {
                for (f in FILES) {
                    val out = File(d, f.name)
                    if (out.length() == f.size) { before += f.size; continue }
                    val tmp = File(d, f.name + ".part")
                    fetch(BASE + f.name, tmp, f.sha256) { done ->
                        val pct = ((before + done) * 100 / total).toInt()
                        _state.update { it.copy(downloadPct = pct, message = "음색 모델 받는 중 $pct%") }
                    }
                    if (tmp.length() != f.size) { tmp.delete(); error("크기가 맞지 않아요") }
                    if (!tmp.renameTo(out)) error("저장 실패")
                    before += f.size
                }
                _state.update { it.copy(downloadPct = -1) }
                refresh(ctx, "음색 모델 준비 완료")
            } catch (e: Exception) {
                _state.update { it.copy(downloadPct = -1, message = "음색 모델 받기 실패: ${e.message}") }
                throw e
            }
        }
    }

    private fun fetch(url0: String, out: File, sha256: String, onBytes: (Long) -> Unit) {
        var url = URL(url0)
        var conn: HttpURLConnection
        var hops = 0
        while (true) {
            conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false; connectTimeout = 15_000; readTimeout = 30_000
            }
            val code = conn.responseCode
            if (code in 300..399 && hops++ < 5) {
                url = URL(url, conn.getHeaderField("Location")); conn.disconnect(); continue
            }
            if (code !in 200..299) error("HTTP $code")
            break
        }
        val md = MessageDigest.getInstance("SHA-256")
        try {
            conn.inputStream.use { input ->
                out.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var last = 0L
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        o.write(buf, 0, n); md.update(buf, 0, n); done += n
                        if (done - last > 512 * 1024) { last = done; onBytes(done) }
                    }
                }
            }
        } finally { conn.disconnect() }
        val got = md.digest().joinToString("") { "%02x".format(it) }
        if (!got.equals(sha256, ignoreCase = true)) { out.delete(); error("파일 검증(SHA-256) 실패") }
    }

    // ───────── 변환 ─────────

    private val runLock = Mutex()
    private var env: OrtEnvironment? = null
    private var refEnc: OrtSession? = null
    private var conv: OrtSession? = null

    private fun sessions(ctx: Context): Pair<OrtSession, OrtSession> {
        val e = env ?: OrtEnvironment.getEnvironment().also { env = it }
        val opts = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
        val r = refEnc ?: e.createSession(File(dir(ctx), "ref_encoder.onnx").absolutePath, opts).also { refEnc = it }
        val c = conv ?: e.createSession(File(dir(ctx), "converter.onnx").absolutePath, opts).also { conv = it }
        return r to c
    }

    /** 메모리 정리 (렌더가 끝난 뒤 등) */
    suspend fun release() = runLock.withLock {
        runCatching { refEnc?.close() }; runCatching { conv?.close() }
        refEnc = null; conv = null
    }

    /**
     * [pcm] (MIX_RATE 모노) 을 사용자의 음색으로 바꿔 MIX_RATE 로 돌려줘요. 실패하면 원래 소리를 그대로 돌려줘요.
     * [profile] 을 주지 않으면 저장된 timbre.json 을 씁니다.
     */
    suspend fun convertPcm(ctx: Context, pcm: FloatArray, profile: Profile? = loadProfile(ctx), seed: Long = 0): FloatArray {
        val p = profile ?: return pcm
        if (!isModelReady(ctx) || pcm.size < MIX_RATE / 5) return pcm
        return runCatching {
            runLock.withLock {
                withContext(Dispatchers.Default) {
                    val (r, c) = sessions(ctx)
                    val src = Resampler.resample(lowPass(pcm, MIX_RATE, 10_000f), MIX_RATE, SR)
                    val spec = spectrogram(src)                 // [BINS][T]
                    val srcSe = embed(r, spec)
                    // 강도: 기본 TTS 음색에서 만든 음색 쪽으로 얼마나 옮길지 (1 = 그대로)
                    val tgt = FloatArray(SE_DIM) { srcSe[it] + (p.se[it] - srcSe[it]) * p.strength }
                    val y = convert(c, spec, srcSe, tgt, seed)
                    val out = Resampler.resample(y, SR, MIX_RATE)
                    out
                }
            }
        }.getOrElse { pcm }
    }

    /** 웹앱과 같은 방식으로 음색 값을 뽑아요 (폰에서 확인용). */
    suspend fun embedPcm(ctx: Context, pcm: FloatArray, rate: Int): FloatArray = runLock.withLock {
        withContext(Dispatchers.Default) {
            val (r, _) = sessions(ctx)
            embed(r, spectrogram(Resampler.resample(lowPass(pcm, rate, 10_000f), rate, SR)))
        }
    }

    private fun embed(s: OrtSession, spec: Array<FloatArray>): FloatArray {
        val t = spec[0].size
        // ref_encoder 입력: [1, T, 513]
        val buf = FloatBuffer.allocate(t * BINS)
        for (i in 0 until t) for (b in 0 until BINS) buf.put(spec[b][i])
        buf.rewind()
        val e = env!!
        OnnxTensor.createTensor(e, buf, longArrayOf(1, t.toLong(), BINS.toLong())).use { x ->
            s.run(mapOf("spec" to x)).use { res ->
                val out = (res[0] as OnnxTensor).floatBuffer
                return FloatArray(SE_DIM) { out.get(it) }
            }
        }
    }

    private fun convert(s: OrtSession, spec: Array<FloatArray>, srcSe: FloatArray, tgtSe: FloatArray, seed: Long): FloatArray {
        val t = spec[0].size
        val e = env!!
        val specBuf = FloatBuffer.allocate(BINS * t)
        for (b in 0 until BINS) specBuf.put(spec[b])
        specBuf.rewind()
        val rnd = java.util.Random(seed)
        val noise = FloatBuffer.allocate(NOISE_CH * t)
        repeat(NOISE_CH * t) { noise.put(rnd.nextGaussian().toFloat()) }
        noise.rewind()
        val shapeSe = longArrayOf(1, SE_DIM.toLong(), 1)
        OnnxTensor.createTensor(e, specBuf, longArrayOf(1, BINS.toLong(), t.toLong())).use { xs ->
            OnnxTensor.createTensor(e, noise, longArrayOf(1, NOISE_CH.toLong(), t.toLong())).use { xn ->
                OnnxTensor.createTensor(e, FloatBuffer.wrap(srcSe), shapeSe).use { a ->
                    OnnxTensor.createTensor(e, FloatBuffer.wrap(tgtSe), shapeSe).use { b ->
                        s.run(mapOf("spec" to xs, "noise" to xn, "src_se" to a, "tgt_se" to b)).use { res ->
                            val out = (res[0] as OnnxTensor).floatBuffer
                            return FloatArray(out.remaining()) { out.get(it) }
                        }
                    }
                }
            }
        }
    }

    // ───────── 신호 처리 (OpenVoice spectrogram_torch(center=False) 와 같게) ─────────

    /** 반사 패딩 384 + 주기 Hann 1024 + hop 256, sqrt(re²+im²+1e-6) → [513][T] */
    fun spectrogram(wav: FloatArray): Array<FloatArray> {
        val pad = (N_FFT - HOP) / 2
        val x0 = if (wav.size < N_FFT) wav.copyOf(N_FFT) else wav
        val n = x0.size
        val x = FloatArray(n + 2 * pad) { i ->
            val j = i - pad
            when {
                j < 0 -> x0[-j]
                j >= n -> x0[2 * n - 2 - j]
                else -> x0[j]
            }
        }
        val frames = 1 + (x.size - N_FFT) / HOP
        val win = FloatArray(N_FFT) { (0.5 - 0.5 * cos(2 * PI * it / N_FFT)).toFloat() }
        val out = Array(BINS) { FloatArray(frames) }
        val re = DoubleArray(N_FFT)
        val im = DoubleArray(N_FFT)
        for (f in 0 until frames) {
            val off = f * HOP
            for (k in 0 until N_FFT) { re[k] = (x[off + k] * win[k]).toDouble(); im[k] = 0.0 }
            fft(re, im)
            for (b in 0 until BINS) out[b][f] = sqrt(re[b] * re[b] + im[b] * im[b] + 1e-6).toFloat()
        }
        return out
    }

    /** 제자리 radix-2 FFT (길이 2의 거듭제곱) */
    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len
            val wr = cos(ang); val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until len / 2) {
                    val a = i + k; val b = a + len / 2
                    val tr = re[b] * cr - im[b] * ci
                    val ti = re[b] * ci + im[b] * cr
                    re[b] = re[a] - tr; im[b] = im[a] - ti
                    re[a] += tr; im[a] += ti
                    val ncr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr; cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
    }

    /** 내려 샘플하기 전 겹침(에일리어싱) 방지용 저역 통과 (윈도 sinc 63탭) */
    private fun lowPass(x: FloatArray, rate: Int, cutoff: Float): FloatArray {
        val taps = 63
        val fc = cutoff / rate
        if (fc >= 0.5f) return x
        val h = FloatArray(taps) { i ->
            val m = i - taps / 2
            val sinc = if (m == 0) 2 * fc.toDouble() else sin(2 * PI * fc * m) / (PI * m)
            (sinc * (0.54 - 0.46 * cos(2 * PI * i / (taps - 1)))).toFloat()
        }
        val sum = h.sum(); for (i in h.indices) h[i] /= sum
        val out = FloatArray(x.size)
        for (i in x.indices) {
            var acc = 0f
            for (k in 0 until taps) {
                val j = i + k - taps / 2
                if (j >= 0 && j < x.size) acc += x[j] * h[k]
            }
            out[i] = acc
        }
        return out
    }
}
