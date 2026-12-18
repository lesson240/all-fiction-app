package com.allfiction.app.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 렌더용 표준 오디오 형식: 48kHz */
const val MIX_RATE = 48_000

/** 48kHz 모노 float(-1~1) 오디오. 보이스·효과음 처리용. */
class MonoPcm(val samples: FloatArray, val sampleRate: Int = MIX_RATE) {
    val durationUs: Long get() = samples.size * 1_000_000L / sampleRate
}

/** 48kHz 스테레오 float 오디오 (L,R 분리 배열). 믹스 버스용. */
class StereoPcm(val left: FloatArray, val right: FloatArray) {
    val frames: Int get() = left.size
    val durationUs: Long get() = frames * 1_000_000L / MIX_RATE

    companion object {
        fun silence(frames: Int) = StereoPcm(FloatArray(frames), FloatArray(frames))
        fun ofDurationUs(us: Long) = silence((us * MIX_RATE / 1_000_000L).toInt())
    }
}

object Resampler {
    /** 선형 보간 리샘플 (보이스·효과음 품질로 충분) */
    fun resample(src: FloatArray, fromRate: Int, toRate: Int = MIX_RATE): FloatArray {
        if (fromRate == toRate || src.isEmpty()) return src
        val outLen = (src.size.toLong() * toRate / fromRate).toInt()
        val out = FloatArray(outLen)
        val step = fromRate.toDouble() / toRate
        for (i in 0 until outLen) {
            val pos = i * step
            val i0 = pos.toInt()
            val i1 = min(i0 + 1, src.size - 1)
            val f = (pos - i0).toFloat()
            out[i] = src[i0] * (1 - f) + src[i1] * f
        }
        return out
    }

    /** 속도 변경(피치도 같이 변함) – 슬로우 모션 구간의 게임 소리용 */
    fun changeSpeed(src: FloatArray, speed: Float): FloatArray =
        resample(src, (MIX_RATE * speed).roundToInt(), MIX_RATE)
}

/** 16bit PCM WAV 읽기·쓰기 */
object WavIO {
    fun writeMono(file: File, pcm: MonoPcm) {
        file.parentFile?.mkdirs()
        BufferedOutputStream(FileOutputStream(file)).use { out ->
            val data = pcm.samples.size * 2
            out.write(header(data, pcm.sampleRate, 1))
            val buf = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
            for (s in pcm.samples) {
                if (buf.remaining() < 2) { out.write(buf.array(), 0, buf.position()); buf.clear() }
                buf.putShort((s.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort())
            }
            out.write(buf.array(), 0, buf.position())
        }
    }

    /** WAV 를 모노 float 로 읽습니다 (스테레오는 평균). 16bit PCM 만 지원, 아니면 null. */
    fun readMono(file: File): MonoPcm? {
        RandomAccessFile(file, "r").use { raf ->
            val head = ByteArray(12)
            raf.readFully(head)
            if (String(head, 0, 4, Charsets.US_ASCII) != "RIFF" || String(head, 8, 4, Charsets.US_ASCII) != "WAVE") return null
            var channels = 1
            var rate = MIX_RATE
            var bits = 16
            var format = 1
            while (raf.filePointer + 8 <= raf.length()) {
                val ch = ByteArray(8)
                raf.readFully(ch)
                val id = String(ch, 0, 4, Charsets.US_ASCII)
                val size = ByteBuffer.wrap(ch, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                if (id == "fmt ") {
                    val f = ByteArray(size.toInt())
                    raf.readFully(f)
                    val bb = ByteBuffer.wrap(f).order(ByteOrder.LITTLE_ENDIAN)
                    format = bb.short.toInt()
                    channels = bb.short.toInt()
                    rate = bb.int
                    bb.int; bb.short
                    bits = bb.short.toInt()
                } else if (id == "data") {
                    if ((format != 1 && format != -2) || bits != 16) return null
                    val len = min(size, raf.length() - raf.filePointer).toInt()
                    val bytes = ByteArray(len)
                    raf.readFully(bytes)
                    val sb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val frames = sb.remaining() / channels
                    val out = FloatArray(frames)
                    for (i in 0 until frames) {
                        var acc = 0f
                        for (c in 0 until channels) acc += sb.get(i * channels + c) / 32768f
                        out[i] = acc / channels
                    }
                    return MonoPcm(out, rate)
                } else {
                    raf.seek(raf.filePointer + size + (size and 1))
                }
            }
        }
        return null
    }

    private fun header(dataBytes: Int, rate: Int, channels: Int): ByteArray =
        ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII)); putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII)); put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16); putShort(1); putShort(channels.toShort()); putInt(rate)
            putInt(rate * channels * 2); putShort((channels * 2).toShort()); putShort(16)
            put("data".toByteArray(Charsets.US_ASCII)); putInt(dataBytes)
        }.array()
}

/** MediaExtractor + MediaCodec 으로 mp3/m4a/mp4/wav 등의 오디오를 48kHz 스테레오로 디코딩 */
object AudioDecoder {

    /** @param startUs,endUs 원본 기준 구간 (endUs < 0 이면 끝까지) */
    fun decode(file: File, startUs: Long = 0, endUs: Long = -1): StereoPcm? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            if (startUs > 0) extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()
            var outRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var outCh = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmEncoding = android.media.AudioFormat.ENCODING_PCM_16BIT
            val l = FloatArrayBuilder()
            val r = FloatArrayBuilder()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            try {
                while (!outputDone) {
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val buf = codec.getInputBuffer(inIdx)!!
                            val n = extractor.readSampleData(buf, 0)
                            val t = extractor.sampleTime
                            if (n < 0 || (endUs >= 0 && t > endUs + 200_000)) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, n, t, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val f = codec.outputFormat
                            outRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            outCh = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = f.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                        outIdx >= 0 -> {
                            val buf = codec.getOutputBuffer(outIdx)
                            val t = info.presentationTimeUs
                            if (buf != null && info.size > 0 && t + 50_000 >= startUs && (endUs < 0 || t <= endUs)) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                appendPcm(buf.slice().order(ByteOrder.LITTLE_ENDIAN), pcmEncoding, outCh, l, r)
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                        }
                    }
                }
            } finally {
                codec.stop()
                codec.release()
            }
            val left = Resampler.resample(l.build(), outRate)
            val right = Resampler.resample(r.build(), outRate)
            val n = min(left.size, right.size)
            return StereoPcm(left.copyOf(n), right.copyOf(n))
        } catch (_: Exception) {
            return null
        } finally {
            extractor.release()
        }
    }

    private fun appendPcm(buf: ByteBuffer, encoding: Int, ch: Int, l: FloatArrayBuilder, r: FloatArrayBuilder) {
        if (encoding == android.media.AudioFormat.ENCODING_PCM_FLOAT) {
            val fb = buf.asFloatBuffer()
            val frames = fb.remaining() / ch
            for (i in 0 until frames) {
                val a = fb.get(i * ch)
                l.add(a); r.add(if (ch > 1) fb.get(i * ch + 1) else a)
            }
        } else {
            val sb = buf.asShortBuffer()
            val frames = sb.remaining() / ch
            for (i in 0 until frames) {
                val a = sb.get(i * ch) / 32768f
                l.add(a); r.add(if (ch > 1) sb.get(i * ch + 1) / 32768f else a)
            }
        }
    }

    private class FloatArrayBuilder {
        private var data = FloatArray(48_000)
        private var size = 0
        fun add(v: Float) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = v
        }
        fun build(): FloatArray = data.copyOf(size)
    }
}

/**
 * Transformer 가 만든 '영상만 있는' MP4 에 직접 믹스한 오디오(AAC)를 붙여 최종 파일을 만듭니다.
 */
object AvMuxer {
    /**
     * 마지막 안전장치: 결과가 가로로 보이면(세로 쇼츠인데 1920×1080 + 회전 정보 없음 등) 회전 정보를 붙여 다시 담습니다.
     * 화면 내용은 세로로 그려진 채 90° 눕혀 인코딩된 경우라 재인코딩 없이 표시 회전(90°)만 붙이면 바로 섭니다.
     * @return 고쳤으면 true
     */
    fun ensurePortrait(file: File): Boolean {
        val r = android.media.MediaMetadataRetriever()
        val (w, h, rot) = try {
            r.setDataSource(file.absolutePath)
            Triple(
                r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return false,
                r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return false,
                r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0,
            )
        } finally { r.release() }
        val dispW = if (rot % 180 == 0) w else h
        val dispH = if (rot % 180 == 0) h else w
        if (dispH >= dispW) return false
        val fixed = File(file.parentFile, file.nameWithoutExtension + "_rot.mp4")
        val ex = MediaExtractor()
        val mux = MediaMuxer(fixed.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            ex.setDataSource(file.absolutePath)
            mux.setOrientationHint((rot + 90) % 360)
            val map = HashMap<Int, Int>()
            var maxSize = 1 shl 20
            for (t in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(t)
                if (f.containsKey(MediaFormat.KEY_ROTATION)) f.setInteger(MediaFormat.KEY_ROTATION, 0)
                map[t] = mux.addTrack(f)
                ex.selectTrack(t)
                if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) maxSize = max(maxSize, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
            }
            mux.start()
            val buf = ByteBuffer.allocate(max(maxSize, 4 * 1024 * 1024))
            val info = MediaCodec.BufferInfo()
            while (true) {
                buf.clear()
                val n = ex.readSampleData(buf, 0)
                if (n < 0) break
                val flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                info.set(0, n, ex.sampleTime, flags)
                mux.writeSampleData(map.getValue(ex.sampleTrackIndex), buf, info)
                ex.advance()
            }
            mux.stop()
        } finally {
            runCatching { mux.release() }
            ex.release()
        }
        if (!file.delete() || !fixed.renameTo(file)) { fixed.copyTo(file, overwrite = true); fixed.delete() }
        return true
    }

    /** 영상 파일의 표시 회전값 (0/90/180/270) */
    fun videoRotation(file: File, format: MediaFormat? = null): Int {
        if (format != null && format.containsKey(MediaFormat.KEY_ROTATION)) {
            return ((format.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360
        }
        val r = android.media.MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            val deg = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            ((deg % 360) + 360) % 360
        } catch (_: Exception) { 0 } finally { r.release() }
    }

    fun muxWithAudio(videoOnly: File, audio: StereoPcm, out: File, bitrate: Int = 192_000) {
        val extractor = MediaExtractor()
        extractor.setDataSource(videoOnly.absolutePath)
        val vTrack = (0 until extractor.trackCount).first {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        }
        extractor.selectTrack(vTrack)
        val vFormat = extractor.getTrackFormat(vTrack)
        // Transformer 가 세로 영상을 가로로 인코딩하고 회전 정보만 붙인 경우를 대비해 회전값을 그대로 옮깁니다
        val rotation = videoRotation(videoOnly, vFormat)

        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, MIX_RATE, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        enc.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()

        // 1) 오디오 전체를 AAC 로 인코딩해서 메모리에 모읍니다 (30초 ≈ 0.7MB)
        val aacSamples = ArrayList<Triple<ByteArray, Long, Int>>()
        var outAudioFormat: MediaFormat? = null
        val info = MediaCodec.BufferInfo()
        var frame = 0
        var inputDone = false
        var outputDone = false
        while (!outputDone) {
            if (!inputDone) {
                val inIdx = enc.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = enc.getInputBuffer(inIdx)!!.order(ByteOrder.LITTLE_ENDIAN)
                    buf.clear()
                    val maxFrames = min(buf.remaining() / 4, 1024)
                    val n = min(maxFrames, audio.frames - frame)
                    if (n <= 0) {
                        enc.queueInputBuffer(inIdx, 0, 0, frame * 1_000_000L / MIX_RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        for (i in 0 until n) {
                            buf.putShort((audio.left[frame + i].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort())
                            buf.putShort((audio.right[frame + i].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort())
                        }
                        enc.queueInputBuffer(inIdx, 0, n * 4, frame * 1_000_000L / MIX_RATE, 0)
                        frame += n
                    }
                }
            }
            val outIdx = enc.dequeueOutputBuffer(info, 10_000)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> outAudioFormat = enc.outputFormat
                outIdx >= 0 -> {
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        val b = ByteArray(info.size)
                        val ob = enc.getOutputBuffer(outIdx)!!
                        ob.position(info.offset); ob.get(b)
                        aacSamples += Triple(b, info.presentationTimeUs, info.flags)
                    }
                    enc.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
        }
        enc.stop()
        enc.release()

        // 2) 영상 샘플을 그대로 복사하면서 오디오와 시간순으로 섞어 씁니다
        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            if (rotation != 0) muxer.setOrientationHint(rotation)
            val mv = muxer.addTrack(vFormat)
            val ma = outAudioFormat?.let { muxer.addTrack(it) } ?: -1
            muxer.start()
            val vbuf = ByteBuffer.allocate(max(4 * 1024 * 1024, if (vFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) vFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0))
            var ai = 0
            val bi = MediaCodec.BufferInfo()
            while (true) {
                vbuf.clear()
                val n = extractor.readSampleData(vbuf, 0)
                if (n < 0) break
                val t = extractor.sampleTime
                while (ma >= 0 && ai < aacSamples.size && aacSamples[ai].second <= t) {
                    val (b, pts, _) = aacSamples[ai++]
                    bi.set(0, b.size, pts, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    muxer.writeSampleData(ma, ByteBuffer.wrap(b), bi)
                }
                val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                bi.set(0, n, t, flags)
                muxer.writeSampleData(mv, vbuf, bi)
                extractor.advance()
            }
            while (ma >= 0 && ai < aacSamples.size) {
                val (b, pts, _) = aacSamples[ai++]
                bi.set(0, b.size, pts, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                muxer.writeSampleData(ma, ByteBuffer.wrap(b), bi)
            }
            muxer.stop()
        } finally {
            muxer.release()
            extractor.release()
        }
    }
}
