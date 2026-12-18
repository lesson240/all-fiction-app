package com.allfiction.app.capture

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/** 인코딩된 샘플 1개 (H.264 프레임 또는 AAC 프레임) */
class EncodedSample(
    val data: ByteArray,
    val ptsUs: Long,
    val isKeyFrame: Boolean,
)

/**
 * 인코딩된 샘플을 최근 [maxDurationUs] 만큼만 RAM 에 들고 있는 순환 버퍼.
 * 오래된 것부터 버리되, 영상 트랙은 맨 앞이 항상 키프레임이 되도록(GOP 정렬) 잘라냅니다.
 */
class EncodedRingBuffer(
    private val maxDurationUs: Long,
    private val alignToKeyFrames: Boolean,
) {
    private val samples = ArrayDeque<EncodedSample>()
    private var bytes = 0L

    @Volatile var format: MediaFormat? = null

    val sizeBytes: Long @Synchronized get() = bytes
    val count: Int @Synchronized get() = samples.size

    @Synchronized
    fun add(sample: EncodedSample) {
        samples.addLast(sample)
        bytes += sample.data.size
        trim(sample.ptsUs)
    }

    @Synchronized
    fun clear() {
        samples.clear()
        bytes = 0
    }

    /** 버퍼에 남아 있는 가장 오래된 시각 (없으면 null) */
    @Synchronized
    fun oldestPtsUs(): Long? = samples.firstOrNull()?.ptsUs

    @Synchronized
    fun newestPtsUs(): Long? = samples.lastOrNull()?.ptsUs

    private fun trim(newestUs: Long) {
        while (samples.size > 1 && newestUs - samples.first().ptsUs > maxDurationUs) {
            bytes -= samples.removeFirst().data.size
        }
        if (alignToKeyFrames) {
            // 맨 앞을 다음 키프레임까지 버려서 언제 잘라도 디코딩 가능한 상태로 유지
            while (samples.size > 1 && !samples.first().isKeyFrame && samples.any { it.isKeyFrame }) {
                bytes -= samples.removeFirst().data.size
            }
        }
    }

    /**
     * [fromUs, toUs] 구간을 복사해 돌려줍니다.
     * 영상 트랙이면 [fromUs] 직전(또는 버퍼에 있는 첫) 키프레임부터 시작합니다.
     */
    @Synchronized
    fun snapshot(fromUs: Long, toUs: Long): List<EncodedSample> {
        if (samples.isEmpty()) return emptyList()
        val list = samples.toList()
        var start = 0
        if (alignToKeyFrames) {
            val lastKeyBefore = list.indexOfLast { it.isKeyFrame && it.ptsUs <= fromUs }
            start = if (lastKeyBefore >= 0) lastKeyBefore else list.indexOfFirst { it.isKeyFrame }
            if (start < 0) return emptyList()
        } else {
            start = list.indexOfFirst { it.ptsUs >= fromUs }.let { if (it < 0) list.size else it }
        }
        return list.subList(start, list.size).filter { it.ptsUs <= toUs }
    }
}

/** 링 버퍼에서 꺼낸 영상·오디오 샘플을 MP4 로 저장합니다. */
object ClipMuxer {

    data class Result(val file: File, val durationUs: Long, val videoFrames: Int, val audioFrames: Int)

    fun write(
        out: File,
        videoFormat: MediaFormat,
        video: List<EncodedSample>,
        audioFormat: MediaFormat?,
        audio: List<EncodedSample>,
    ): Result {
        require(video.isNotEmpty()) { "영상 샘플이 없습니다" }
        val baseUs = video.first().ptsUs
        val endUs = video.maxOf { it.ptsUs }
        out.parentFile?.mkdirs()
        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var ok = false
        var audioCount = 0
        try {
            val vTrack = muxer.addTrack(videoFormat)
            val usableAudio = if (audioFormat != null) audio.filter { it.ptsUs in baseUs..endUs } else emptyList()
            val aTrack = if (audioFormat != null && usableAudio.isNotEmpty()) muxer.addTrack(audioFormat) else -1
            muxer.start()
            val info = MediaCodec.BufferInfo()
            // 두 트랙을 시간순으로 섞어서 쓰면 플레이어 호환성이 좋아집니다
            var vi = 0
            var ai = 0
            while (vi < video.size || (aTrack >= 0 && ai < usableAudio.size)) {
                val takeVideo = aTrack < 0 || ai >= usableAudio.size ||
                    (vi < video.size && video[vi].ptsUs <= usableAudio[ai].ptsUs)
                val s = if (takeVideo) video[vi++] else usableAudio[ai++]
                info.set(
                    0, s.data.size, s.ptsUs - baseUs,
                    if (s.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
                )
                muxer.writeSampleData(if (takeVideo) vTrack else aTrack, ByteBuffer.wrap(s.data), info)
                if (!takeVideo) audioCount++
            }
            ok = true
        } finally {
            try { muxer.stop() } catch (_: Exception) {}
            muxer.release()
            if (!ok) out.delete()
        }
        return Result(out, endUs - baseUs, video.size, audioCount)
    }
}
