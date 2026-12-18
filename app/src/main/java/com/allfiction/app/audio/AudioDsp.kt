package com.allfiction.app.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlin.random.Random

/** RBJ 쿡북 2차 IIR 필터 */
class Biquad private constructor(
    private val b0: Double, private val b1: Double, private val b2: Double,
    private val a1: Double, private val a2: Double,
) {
    private var x1 = 0.0; private var x2 = 0.0; private var y1 = 0.0; private var y2 = 0.0

    fun process(x: Float): Float {
        val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1; x1 = x.toDouble(); y2 = y1; y1 = y
        return y.toFloat()
    }

    fun processAll(src: FloatArray): FloatArray = FloatArray(src.size) { process(src[it]) }

    companion object {
        private fun make(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) =
            Biquad(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)

        fun highPass(freq: Double, rate: Int, q: Double = 0.7071): Biquad {
            val w = 2 * PI * freq / rate; val c = cos(w); val a = sin(w) / (2 * q)
            return make((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + a, -2 * c, 1 - a)
        }

        fun lowPass(freq: Double, rate: Int, q: Double = 0.7071): Biquad {
            val w = 2 * PI * freq / rate; val c = cos(w); val a = sin(w) / (2 * q)
            return make((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + a, -2 * c, 1 - a)
        }

        fun peaking(freq: Double, rate: Int, gainDb: Double, q: Double): Biquad {
            val A = 10.0.pow(gainDb / 40); val w = 2 * PI * freq / rate; val c = cos(w); val a = sin(w) / (2 * q)
            return make(1 + a * A, -2 * c, 1 - a * A, 1 + a / A, -2 * c, 1 - a / A)
        }

        fun highShelf(freq: Double, rate: Int, gainDb: Double): Biquad {
            val A = 10.0.pow(gainDb / 40); val w = 2 * PI * freq / rate; val c = cos(w); val s = sin(w)
            val alpha = s / 2 * sqrt(2.0)
            val sq = 2 * sqrt(A) * alpha
            return make(
                A * ((A + 1) + (A - 1) * c + sq), -2 * A * ((A - 1) + (A + 1) * c), A * ((A + 1) + (A - 1) * c - sq),
                (A + 1) - (A - 1) * c + sq, 2 * ((A - 1) - (A + 1) * c), (A + 1) - (A - 1) * c - sq,
            )
        }
    }
}

object AudioDsp {

    /**
     * 무전기 필터: 300Hz~3,400Hz 대역 통과(4차) + 중역 강조 + 약한 왜곡 + 무전 잡음.
     * @param mix 0 이면 원음 그대로 (필터를 아예 거치지 않음), 1 이면 완전한 무전기 소리
     */
    fun radioFilter(src: FloatArray, rate: Int, mix: Float, seed: Int = 7): FloatArray {
        if (mix <= 0.005f) return src
        val hp1 = Biquad.highPass(300.0, rate); val hp2 = Biquad.highPass(300.0, rate)
        val lp1 = Biquad.lowPass(3400.0, rate); val lp2 = Biquad.lowPass(3400.0, rate)
        val presence = Biquad.peaking(1800.0, rate, 5.0, 1.0)
        val noiseLp = Biquad.lowPass(3400.0, rate)
        val rnd = Random(seed)
        val noiseGain = 0.012f * mix
        val out = FloatArray(src.size)
        for (i in src.indices) {
            var w = lp2.process(lp1.process(hp2.process(hp1.process(src[i]))))
            w = presence.process(w)
            w = (tanh(w * 2.2) / tanh(2.2)).toFloat()         // 약한 클리핑 = 무전기 질감
            w += noiseLp.process((rnd.nextFloat() * 2 - 1)) * noiseGain
            out[i] = src[i] * (1 - mix) + w * mix
        }
        return out
    }

    /** 무전기 배경 잡음만 (보이스 앞뒤 여백 채우기용) */
    fun radioHiss(frames: Int, rate: Int, level: Float = 0.01f, seed: Int = 3): FloatArray {
        val hp = Biquad.highPass(300.0, rate); val lp = Biquad.lowPass(3400.0, rate)
        val rnd = Random(seed)
        return FloatArray(frames) { lp.process(hp.process(rnd.nextFloat() * 2 - 1)) * level * 4 }
    }

    fun peak(src: FloatArray): Float = src.maxOfOrNull { abs(it) } ?: 0f

    fun normalizePeak(src: FloatArray, target: Float = 0.89f): FloatArray {
        val p = peak(src)
        if (p < 1e-4f) return src
        val g = target / p
        return FloatArray(src.size) { src[it] * g }
    }

    /** 앞뒤 무음 잘라내기 */
    fun trimSilence(src: FloatArray, threshold: Float = 0.01f, padFrames: Int = 1200): FloatArray {
        val first = src.indexOfFirst { abs(it) > threshold }
        val last = src.indexOfLast { abs(it) > threshold }
        if (first < 0) return src
        return src.copyOfRange(max(0, first - padFrames), min(src.size, last + padFrames))
    }

    fun fade(src: FloatArray, inFrames: Int, outFrames: Int): FloatArray {
        val out = src.copyOf()
        for (i in 0 until min(inFrames, out.size)) out[i] *= i.toFloat() / inFrames
        for (i in 0 until min(outFrames, out.size)) out[out.size - 1 - i] *= i.toFloat() / outFrames
        return out
    }

    // ─────────── 라우드니스 (ITU-R BS.1770 / EBU R128 통합 라우드니스) ───────────

    /** 통합 라우드니스(LUFS). 400ms 블록, 75% 겹침, 절대(-70) + 상대(-10LU) 게이트. */
    fun integratedLufs(pcm: StereoPcm): Double {
        val rate = MIX_RATE
        fun kWeight(src: FloatArray): FloatArray {
            val shelf = Biquad.highShelf(1681.97, rate, 4.0)
            val hp = Biquad.highPass(38.13, rate, 0.5003)
            return FloatArray(src.size) { hp.process(shelf.process(src[it])) }
        }
        val l = kWeight(pcm.left)
        val r = kWeight(pcm.right)
        val block = (0.4 * rate).toInt()
        val hop = block / 4
        val powers = ArrayList<Double>()
        var start = 0
        while (start + block <= l.size) {
            var sum = 0.0
            for (i in start until start + block) sum += l[i] * l[i] + r[i] * r[i]
            powers += sum / block
            start += hop
        }
        if (powers.isEmpty()) return -70.0
        fun lufs(p: Double) = -0.691 + 10 * log10(max(p, 1e-12))
        val abs = powers.filter { lufs(it) > -70.0 }
        if (abs.isEmpty()) return -70.0
        val relGate = lufs(abs.average()) - 10.0
        val gated = abs.filter { lufs(it) > relGate }
        return lufs(if (gated.isEmpty()) abs.average() else gated.average())
    }

    /**
     * 목표 라우드니스로 맞추고 룩어헤드 피크 리미터(-1 dBFS)를 겁니다.
     * @return 적용한 게인(dB)
     */
    fun normalizeLoudness(pcm: StereoPcm, targetLufs: Float, ceiling: Float = 0.891f): Double {
        val current = integratedLufs(pcm)
        val gainDb = (targetLufs - current).coerceIn(-20.0, 20.0)
        val g = 10.0.pow(gainDb / 20).toFloat()
        for (i in 0 until pcm.frames) { pcm.left[i] *= g; pcm.right[i] *= g }
        limit(pcm, ceiling)
        return gainDb
    }

    /** 5ms 룩어헤드, 80ms 릴리스 리미터 */
    fun limit(pcm: StereoPcm, ceiling: Float) {
        val n = pcm.frames
        val look = (0.005 * MIX_RATE).toInt()
        val release = exp(-1.0 / (0.08 * MIX_RATE)).toFloat()
        // 각 위치에서 필요한 최소 게인
        val need = FloatArray(n) { i ->
            val p = max(abs(pcm.left[i]), abs(pcm.right[i]))
            if (p > ceiling) ceiling / p else 1f
        }
        // 룩어헤드: 앞으로 look 샘플 안의 최소값을 미리 적용
        val env = FloatArray(n)
        var g = 1f
        val window = ArrayDeque<Int>()
        for (i in n - 1 downTo 0) {
            while (window.isNotEmpty() && need[window.last()] >= need[i]) window.removeLast()
            window.addLast(i)
            while (window.first() > i + look) window.removeFirst()
            env[i] = need[window.first()]
        }
        for (i in 0 until n) {
            val target = env[i]
            g = if (target < g) target else target + (g - target) * release
            pcm.left[i] = (pcm.left[i] * g).coerceIn(-ceiling, ceiling)
            pcm.right[i] = (pcm.right[i] * g).coerceIn(-ceiling, ceiling)
        }
    }

    // ─────────── 효과음 합성 (assets/sfx 가 비었을 때 대체) ───────────

    fun synthSfx(name: String, rate: Int = MIX_RATE): FloatArray {
        val rnd = Random(name.hashCode())
        fun env(i: Int, n: Int, attack: Int = rate / 200) = min(1f, i.toFloat() / attack) * (1f - i.toFloat() / n)
        return when (name) {
            "radio_beep" -> { val n = (0.18 * rate).toInt(); FloatArray(n) { i -> (sin(2 * PI * 1400 * i / rate) * 0.35 * env(i, n)).toFloat() } }
            "bass_drop" -> {
                val n = (1.4 * rate).toInt(); var ph = 0.0
                FloatArray(n) { i ->
                    val t = i.toDouble() / rate
                    ph += 2 * PI * (90 * exp(-t * 2.2) + 32) / rate
                    (sin(ph) * 0.9 * exp(-t * 1.6) * min(1.0, t * 200)).toFloat()
                }
            }
            "glitch_transition" -> {
                val n = (0.45 * rate).toInt(); var hold = 0f
                FloatArray(n) { i -> if (i % (rate / 400 + rnd.nextInt(60)) == 0) hold = rnd.nextFloat() * 2 - 1; hold * 0.45f * env(i, n) }
            }
            "hud_scan" -> { val n = (0.6 * rate).toInt(); FloatArray(n) { i -> val f = 600 + 2400 * i.toDouble() / n; (sin(2 * PI * f * i / rate) * 0.22 * env(i, n)).toFloat() } }
            "heartbeat" -> {
                val n = (1.0 * rate).toInt()
                FloatArray(n) { i ->
                    val t = i.toDouble() / rate
                    val beat = exp(-((t - 0.1) * 30).pow(2)) + 0.7 * exp(-((t - 0.32) * 30).pow(2))
                    (sin(2 * PI * 55 * t) * beat * 0.9).toFloat()
                }
            }
            else -> FloatArray(0)
        }
    }

    fun dbToGain(db: Float): Float = 10.0.pow(db / 20.0).toFloat()
    fun gainToDb(g: Float): Float = (20 * log10(max(g, 1e-6f))).toFloat()
}
