package com.allfiction.app.collect

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.util.Log
import java.io.File
import kotlin.math.roundToInt

/**
 * 하이라이트 원본에서 '내 챔피언' 프레임을 몇 장 뽑습니다 (AI 모델 없이, 가벼운 작업).
 *
 * 와일드 리프트는 카메라가 내 챔피언을 화면 가운데 근처에 두므로, 싸움이 터지기 전의
 * 비교적 조용한 순간(원본 앞쪽)에서 가운데 영역만 잘라 JPEG 로 저장합니다.
 * 캐릭터만 정확히 오려내기(세그멘테이션)와 실사화는 웹앱이 PC에서 합니다.
 */
object ChampionFrameExtractor {
    private const val TAG = "ChampionFrames"
    /** 가운데 영역 크기 (가로 화면 기준 비율) */
    private const val CROP_W = 0.34f
    private const val CROP_H = 0.62f
    /** 화면 세로 중심보다 살짝 아래 (체력바 대신 몸통이 가운데 오도록) */
    private const val CENTER_Y = 0.54f

    /**
     * @param peakUs 원본에서 하이라이트 정점 위치 (0 이하면 '끝에서 8초 전' 규격으로 계산)
     * @return 저장한 파일들
     */
    fun extract(raw: File, peakUs: Long, outDir: File, baseName: String, count: Int = 3): List<File> {
        val r = MediaMetadataRetriever()
        val out = mutableListOf<File>()
        try {
            r.setDataSource(raw.absolutePath)
            val durUs = (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000
            if (durUs <= 0) return emptyList()
            val peakUs = if (peakUs > 0) peakUs else (durUs - 8_000_000L).coerceAtLeast(durUs / 2)
            // 정점 3~12초 전 (교전 직전) 구간에서 고르게
            val from = (peakUs - 12_000_000L).coerceAtLeast(500_000L)
            val to = (peakUs - 3_000_000L).coerceIn(from, durUs - 500_000L)
            outDir.mkdirs()
            for (i in 0 until count) {
                val t = if (count == 1) to else from + (to - from) * i / (count - 1)
                val frame = r.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: continue
                val crop = centerCrop(frame)
                if (crop !== frame) frame.recycle()
                val f = File(outDir, "${baseName}_$i.jpg")
                f.outputStream().use { crop.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                crop.recycle()
                out += f
            }
        } catch (e: Exception) {
            Log.w(TAG, "프레임 추출 실패 ${raw.name}", e)
        } finally {
            r.release()
        }
        return out
    }

    private fun centerCrop(src: Bitmap): Bitmap {
        val landscape = src.width >= src.height
        val w = (src.width * (if (landscape) CROP_W else CROP_H)).roundToInt()
        val h = (src.height * (if (landscape) CROP_H else CROP_W)).roundToInt()
        val x = ((src.width - w) / 2).coerceAtLeast(0)
        val y = (src.height * CENTER_Y - h / 2f).roundToInt().coerceIn(0, src.height - h)
        return Bitmap.createBitmap(src, x, y, w, h)
    }
}
