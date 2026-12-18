package com.allfiction.app.capture

import android.content.Context
import android.util.Log
import com.allfiction.app.core.SettingsStore
import com.allfiction.app.data.AppDatabase
import com.allfiction.app.work.PipelineScheduler
import java.io.File

/**
 * 판이 끝났을 때(게임 종료·장시간 백그라운드·캡처 종료) 호출합니다.
 * 이번 판 CAPTURED 클립 중 강도 상위 N개(기본 3개)만 PENDING 으로 올리고
 * 나머지는 DISCARDED 로 바꾼 뒤 원본 파일을 지웁니다.
 */
object MatchFinalizer {
    private const val TAG = "MatchFinalizer"

    suspend fun finalize(context: Context, matchId: String): Int {
        val settings = SettingsStore.get(context).current
        val dao = AppDatabase.get(context).clipDao()
        val keep = if (settings.testRenderMode) 1 else settings.clipsPerMatch
        // 로딩 로고·로비·결과 화면처럼 화면이 거의 안 움직이는 클립은 먼저 걸러냅니다 (게임 끝난 뒤라 발열 영향 적음)
        dropStaticClips(dao, matchId)
        val result = dao.selectTopForMatch(matchId, keep)
        result.dropped.forEach { c -> c.rawPath?.let { File(it).delete() } }
        if (settings.testRenderMode) {
            result.kept.forEach { c -> dao.get(c.id)?.let { dao.update(it.copy(isTestRender = true)) } }
        }
        Log.i(TAG, "판 $matchId 종료: ${result.kept.size}개 선별, ${result.dropped.size}개 탈락")
        if (result.kept.isNotEmpty() && settings.autoRender) {
            PipelineScheduler.onMatchFinalized(context)
        }
        return result.kept.size
    }

    private suspend fun dropStaticClips(dao: com.allfiction.app.data.ClipDao, matchId: String) {
        val captured = dao.byMatch(matchId).filter { it.state == com.allfiction.app.data.ClipState.CAPTURED }
        if (captured.isEmpty()) return
        val scores = captured.associateWith { c -> c.rawPath?.let { motionScore(File(it)) } }
        val known = scores.values.filterNotNull().sorted()
        if (known.isEmpty()) return
        val median = known[known.size / 2]
        val now = System.currentTimeMillis()
        for ((c, m) in scores) {
            if (m == null) continue
            // 절대 기준(평균 밝기 차 2.5 미만) 또는 이번 판 중앙값의 30% 미만이면 정지 화면으로 봄
            if (m < 2.5f || (known.size >= 4 && m < median * 0.3f)) {
                if (dao.compareAndSetState(c.id, com.allfiction.app.data.ClipState.CAPTURED, com.allfiction.app.data.ClipState.DISCARDED, now) == 1) {
                    dao.get(c.id)?.let { dao.update(it.copy(lastError = "화면 움직임이 적어 제외 (로딩·로비 화면으로 보임, 움직임 ${"%.1f".format(m)})")) }
                    c.rawPath?.let { File(it).delete() }
                }
            }
        }
    }

    /** 클립 안 8장면의 평균 밝기 차 (0~255). 실제 교전은 카메라가 계속 움직여 값이 큼 */
    fun motionScore(file: File): Float? {
        if (!file.exists()) return null
        val r = android.media.MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            val durUs = (r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: return null) * 1000
            var prev: IntArray? = null
            var sum = 0f; var n = 0
            for (i in 0 until 8) {
                val t = durUs * (i + 1) / 10
                val bmp = r.getScaledFrameAtTime(t, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 96, 54) ?: continue
                val px = IntArray(bmp.width * bmp.height)
                bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                bmp.recycle()
                val luma = IntArray(px.size) { k -> val p = px[k]; ((p shr 16 and 255) * 3 + (p shr 8 and 255) * 6 + (p and 255)) / 10 }
                prev?.let { pv -> if (pv.size == luma.size) { var d = 0L; for (k in luma.indices) d += kotlin.math.abs(luma[k] - pv[k]); sum += d.toFloat() / luma.size; n++ } }
                prev = luma
            }
            if (n == 0) null else sum / n
        } catch (e: Exception) {
            Log.w(TAG, "motion ${file.name}", e); null
        } finally { r.release() }
    }

    /** 서비스가 판 종료 처리 전에 죽어서 CAPTURED 로 남은 판들을 정리합니다. */
    suspend fun finalizeOrphans(context: Context, olderThanMs: Long = 30 * 60 * 1000L) {
        if (CaptureBus.state.value.running) return
        val dao = AppDatabase.get(context).clipDao()
        val cutoff = System.currentTimeMillis() - olderThanMs
        dao.orphanCapturedMatches(cutoff).forEach { finalize(context, it) }
    }
}
