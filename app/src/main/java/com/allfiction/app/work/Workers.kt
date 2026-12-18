package com.allfiction.app.work

import android.app.Notification
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.allfiction.app.capture.MatchFinalizer
import com.allfiction.app.core.AppPaths
import com.allfiction.app.core.Notifications
import com.allfiction.app.core.SettingsStore
import com.allfiction.app.data.AppDatabase
import com.allfiction.app.data.ClipState
import com.allfiction.app.render.RenderGuard
import com.allfiction.app.render.RenderPausedException
import com.allfiction.app.trend.TrendSyncManager
import com.allfiction.app.upload.QuotaExceededException
import com.allfiction.app.upload.YouTubeAuth
import com.allfiction.app.upload.YouTubeAuthException
import com.allfiction.app.upload.YouTubeClient
import com.allfiction.app.upload.YouTubeClient.Metadata
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.UUID
import com.allfiction.app.data.fileName

private fun pipelineNotification(context: Context, title: String, text: String, progress: Int? = null): Notification =
    Notification.Builder(context, Notifications.CHANNEL_PIPELINE)
        .setSmallIcon(android.R.drawable.stat_sys_upload)
        .setContentTitle(title)
        .setContentText(text)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .apply { if (progress != null) setProgress(100, progress, false) }
        .build()

private fun fgType(): Int =
    if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
    else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

/** 다음 날 0시 5분 (로컬 시간) */
internal fun nextDayStartMs(): Long = Calendar.getInstance().apply {
    add(Calendar.DAY_OF_YEAR, 1)
    set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 5); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
}.timeInMillis

internal fun todayStartMs(): Long = Calendar.getInstance().apply {
    set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
}.timeInMillis

/**
 * 게임 후 일괄 렌더. PENDING 이 없을 때까지 하나씩 렌더하고, 배터리·발열 가드에 걸리면 retry(백오프) 로 미룹니다.
 */
class RenderWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val dao = AppDatabase.get(applicationContext).clipDao()
        dao.recoverInProgress(System.currentTimeMillis())
        val guard = RenderGuard(applicationContext)
        val pipeline = ClipPipeline(applicationContext)
        guard.blockReason()?.let { reason ->
            PipelineStatus.post("렌더 대기: $reason")
            return Result.retry()
        }
        runCatching { setForeground(ForegroundInfo(Notifications.ID_RENDER, pipelineNotification(applicationContext, "ALL Fiction 렌더", "준비 중…", 0), fgType())) }
            .onFailure { Log.w(TAG, "foreground 실패 – 일반 작업으로 계속", it) }

        var done = 0
        while (true) {
            val clip = dao.nextPending() ?: break
            try {
                pipeline.renderOne(clip) { p ->
                    PipelineStatus.post("렌더 중 ${done + 1}번째 · $p%")
                    runCatching { setForegroundAsync(ForegroundInfo(Notifications.ID_RENDER, pipelineNotification(applicationContext, "ALL Fiction 렌더", "${done + 1}번째 클립 · $p%", p), fgType())) }
                }
                done++
            } catch (e: RenderPausedException) {
                PipelineStatus.post("렌더 일시정지: ${e.message}")
                return Result.retry()
            } catch (e: Exception) {
                PipelineStatus.post("렌더 실패: ${e.message?.take(120)}")
                // 다음 클립으로 계속 (실패 횟수는 ClipPipeline 이 기록)
            }
            if (guard.shouldThrottle()) delay(60_000) // 기기가 따뜻하면 쉬어 가기
            if (isStopped) return Result.retry()
        }
        PipelineStatus.post(if (done > 0) "렌더 완료 ${done}개" else "렌더할 클립이 없어요")
        if (done > 0 && SettingsStore.get(applicationContext).current.autoUpload) PipelineScheduler.enqueueUpload(applicationContext)
        return Result.success()
    }

    companion object { private const val TAG = "RenderWorker" }
}

/**
 * YouTube 비공개 업로드. 하루 상한(기본 6건)을 넘는 것은 RETRY_QUEUE 로 다음 날 넘깁니다.
 * 업로드가 끝난 원본·렌더 파일은 바로 지웁니다.
 */
class YouTubeUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val auth = YouTubeAuth(ctx)
        if (!auth.isConnected) {
            PipelineStatus.post("YouTube 가 연결되지 않아 업로드를 건너뛰었어요 (렌더 파일은 보관)")
            return Result.success()
        }
        val settings = SettingsStore.get(ctx).current
        val dao = AppDatabase.get(ctx).clipDao()
        val client = YouTubeClient(auth)
        val trends = TrendSyncManager(ctx)
        var uploadedToday = dao.uploadedSince(todayStartMs())
        val queue = dao.uploadable(System.currentTimeMillis())
        if (queue.isEmpty()) return Result.success()
        runCatching { setForeground(ForegroundInfo(Notifications.ID_UPLOAD, pipelineNotification(ctx, "ALL Fiction 업로드", "비공개로 올리는 중…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)) }

        for ((i, clip) in queue.withIndex()) {
            if (uploadedToday >= settings.dailyUploadCap) {
                deferToTomorrow(dao, queue.drop(i))
                PipelineStatus.post("오늘 상한 ${settings.dailyUploadCap}건 도달 → ${queue.size - i}개는 내일 올려요")
                PipelineScheduler.enqueueUpload(ctx, notBeforeMs = nextDayStartMs())
                break
            }
            val file = clip.renderedPath?.let { File(it) }
            if (file == null || !file.exists()) {
                dao.update(clip.copy(state = ClipState.FAILED, lastError = "렌더 파일이 없어요", updatedAt = System.currentTimeMillis()))
                continue
            }
            try {
                PipelineStatus.post("업로드 중 ${i + 1}/${queue.size}")
                val videoId = client.uploadPrivate(file, metadataFor(clip.title ?: clip.fileName, settings))
                val now = System.currentTimeMillis()
                val keepRaw = settings.rawRetentionDays > 0
                // TikTok: 초안 자동 전송 (실패해도 유튜브 업로드는 완료로 처리)
                var tiktokId: String? = null
                if (settings.tiktokMode == com.allfiction.app.core.TikTokMode.INBOX) {
                    val tAuth = com.allfiction.app.upload.TikTokAuth(ctx)
                    if (tAuth.isConnected) {
                        try {
                            tiktokId = com.allfiction.app.upload.TikTokClient(tAuth).uploadToInbox(file)
                            PipelineStatus.post("TikTok 받은편지함에 초안을 보냈어요 – TikTok 앱 알림에서 AI 표시 켜고 게시해 주세요")
                        } catch (e: Exception) {
                            Log.w("YouTubeUploadWorker", "tiktok", e)
                            PipelineStatus.post("TikTok 초안 전송 실패: ${e.message}")
                        }
                    }
                }
                // '공유로 보내기' 모드면 완성본을 며칠 남겨 두고 클립 화면에서 TikTok 으로 공유
                val keepForShare = settings.tiktokMode == com.allfiction.app.core.TikTokMode.SHARE
                dao.update(clip.copy(state = ClipState.UPLOADED, youtubeVideoId = videoId, uploadedAt = now, updatedAt = now, lastError = null,
                    renderedPath = if (keepForShare) file.absolutePath else null, rawPath = if (keepRaw) clip.rawPath else null))
                runCatching { com.allfiction.app.render.RecipeStore(applicationContext).markPublished(clip.fileName, youtubeVideoId = videoId, tiktokPublishId = tiktokId) }
                // 완성본은 폰 갤러리(Movies/ALLFiction)에 남겨 틱톡 등 다른 곳에도 올릴 수 있게 합니다
                if (settings.keepFinalInGallery) {
                    ClipPipeline(applicationContext).saveToGallery(file, "ALLFiction_${clip.matchId}_${clip.clipIdx}_$videoId.mp4")
                }
                if (!keepForShare) file.delete()
                if (!keepRaw) clip.rawPath?.let { File(it).delete() }
                uploadedToday++
                trends.upsertArchive(archiveRow(clip.copy(youtubeVideoId = videoId)))
            } catch (e: QuotaExceededException) {
                deferToTomorrow(dao, queue.drop(i))
                PipelineScheduler.enqueueUpload(ctx, notBeforeMs = nextDayStartMs())
                PipelineStatus.post("YouTube 일일 한도 초과 → 내일 다시 올려요")
                break
            } catch (e: YouTubeAuthException) {
                PipelineStatus.post(e.message ?: "YouTube 인증 오류")
                return Result.failure()
            } catch (e: Exception) {
                val attempts = clip.attempts + 1
                val failed = attempts >= 5
                dao.update(
                    clip.copy(
                        state = if (failed) ClipState.FAILED else ClipState.RETRY_QUEUE,
                        attempts = attempts,
                        notBeforeMs = System.currentTimeMillis() + 30 * 60_000L,
                        lastError = e.message?.take(300),
                        updatedAt = System.currentTimeMillis(),
                    )
                )
                PipelineScheduler.enqueueUpload(ctx, notBeforeMs = System.currentTimeMillis() + 30 * 60_000L)
            }
        }
        return Result.success()
    }

    private suspend fun deferToTomorrow(dao: com.allfiction.app.data.ClipDao, clips: List<com.allfiction.app.data.ClipEntity>) {
        val t = nextDayStartMs()
        clips.forEach { c ->
            if (c.state == ClipState.RENDERED || c.state == ClipState.RETRY_QUEUE) {
                dao.update(c.copy(state = ClipState.RETRY_QUEUE, notBeforeMs = t, updatedAt = System.currentTimeMillis()))
            }
        }
    }

    private fun metadataFor(title: String, s: com.allfiction.app.core.AppSettings): Metadata {
        val world = s.world
        val description = buildString {
            appendLine(world.synopsis)
            appendLine()
            appendLine("※ 이 영상은 와일드 리프트 플레이 장면에 AI 보이스와 AI 생성 이미지를 더한 픽션 연출입니다.")
            appendLine()
            appendLine(RIOT_DISCLAIMER)
            appendLine()
            append(world.hashtags.joinToString(" "))
        }
        val tags = world.hashtags.map { it.removePrefix("#") } + listOf("Wild Rift", "와일드리프트", "Cyberpunk", "AI")
        return Metadata(title, description, tags.distinct())
    }

    companion object {
        /** Riot 팬 콘텐츠 정책(Legal Jibber Jabber)이 요구하는 고지 문구 */
        const val RIOT_DISCLAIMER = "ALL Fiction was created under Riot Games' \"Legal Jibber Jabber\" policy using assets owned by Riot Games. Riot Games does not endorse or sponsor this project."

        fun archiveRow(c: com.allfiction.app.data.ClipEntity): JSONObject = JSONObject()
            .put("id", UUID.nameUUIDFromBytes((c.youtubeVideoId ?: c.fileName).toByteArray()).toString())
            .put("world_preset_id", c.worldPresetId ?: "unknown")
            .put("situation_tag", c.situationTag ?: "UNKNOWN")
            .put("emotion_tone", c.emotionTone ?: "COLD")
            .put("camera_angle", "front_34")
            .put("hook_id", c.hookId ?: "none")
            .put("bgm_id", c.bgmId ?: "none")
            .put("youtube_video_id", c.youtubeVideoId)
            .put("views_48h", c.views48h ?: 0)
            .put("reward_score", (c.rewardScore ?: 0f).toDouble())
    }
}

/**
 * 하루 2번 도는 정리·학습 작업.
 * - 72시간 지난 FAILED / 선별 탈락 정리, 하루 지난 테스트 렌더 정리, 오래된 임시 파일 삭제
 * - 판 마무리 안 된 CAPTURED 정리
 * - 업로드 48시간 뒤 조회수 측정 → 보상 계산 → 훅·BGM·연출 가중치 갱신 (EMA)
 * - 트렌드 동기화 (R2 · Supabase, 실패 시 로컬)
 */
class MaintenanceWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val dao = AppDatabase.get(ctx).clipDao()
        val now = System.currentTimeMillis()

        // 정리
        val expired = dao.expired(now - 72 * 3_600_000L)
        expired.forEach { c -> c.renderedPath?.let { File(it).delete() } }
        // 원본은 다른 행(다시 만들기)이 같이 쓰지 않을 때만 삭제
        expired.mapNotNull { it.rawPath }.groupingBy { it }.eachCount().forEach { (path, n) ->
            if (dao.countRaw(path) <= n) File(path).delete()
        }
        if (expired.isNotEmpty()) dao.deleteByIds(expired.map { it.id })
        val oldTests = (dao.byState(ClipState.TEST_DONE) + dao.byState(ClipState.RENDERED)).filter { it.isTestRender && it.updatedAt < now - 24 * 3_600_000L }
        oldTests.forEach { c -> c.rawPath?.let { File(it).delete() }; c.renderedPath?.let { File(it).delete() } }
        if (oldTests.isNotEmpty()) dao.deleteByIds(oldTests.map { it.id })
        AppPaths(ctx).work.listFiles()?.filter { it.lastModified() < now - 24 * 3_600_000L }?.forEach { it.deleteRecursively() }
        runCatching { MatchFinalizer.finalizeOrphans(ctx) }
        // 공유용으로 남겨 둔 완성본은 3일 뒤 정리
        dao.byState(ClipState.UPLOADED).filter { it.renderedPath != null && (it.uploadedAt ?: it.updatedAt) < now - 3 * 24 * 3_600_000L }.forEach { c ->
            c.renderedPath?.let { File(it).delete() }
            dao.update(c.copy(renderedPath = null, updatedAt = now))
        }
        // 보관 기간이 지난 원본 하이라이트 정리 (레시피는 남김)
        val keepDays = SettingsStore.get(ctx).current.rawRetentionDays
        val rawCutoff = now - keepDays * 24 * 3_600_000L
        (dao.byState(ClipState.UPLOADED)).filter { it.rawPath != null && (it.uploadedAt ?: it.updatedAt) < rawCutoff }.forEach { c ->
            dao.update(c.copy(rawPath = null, updatedAt = now))
            c.rawPath?.let { if (dao.countRaw(it) == 0) File(it).delete() }
        }
        // 웹앱 결과 확인 (드라이브 연결 시)
        PipelineScheduler.enqueueCloudSync(ctx)

        // 48시간 성과 → 자가 학습
        val auth = YouTubeAuth(ctx)
        val trends = TrendSyncManager(ctx)
        if (auth.isConnected) {
            val client = YouTubeClient(auth)
            val due = dao.awaitingMetrics(now - 48 * 3_600_000L)
            for (c in due) {
                val views = client.viewCount(c.youtubeVideoId ?: continue) ?: continue
                val avg = dao.averageViews48h() ?: views.toDouble().coerceAtLeast(1.0)
                val reward = trends.reward(views, avg, avgViewPct = null)
                val updated = c.copy(views48h = views, rewardScore = reward.toFloat(), updatedAt = now)
                dao.update(updated)
                listOfNotNull(c.hookId, c.bgmId, c.formatId).forEach { trends.applyReward(it, reward) }
                trends.upsertArchive(YouTubeUploadWorker.archiveRow(updated))
            }
        }
        val msg = runCatching { trends.sync() }.getOrElse { "트렌드 동기화 실패: ${it.message}" }
        Log.i("Maintenance", msg)
        return Result.success()
    }
}

/** 드라이브 동기화: 수집물 올리기 → 웹앱 결과 받기. 가벼운 네트워크 작업이라 포그라운드 승격 없이 돕니다. */
class CloudSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val sync = com.allfiction.app.cloud.CloudSync(applicationContext)
        if (!sync.driveReady) {
            sync.refreshStatus("드라이브 미연결 – '연동' 탭에서 Google 연결을 다시 해 주세요")
            return Result.success()
        }
        return try {
            val up = sync.push()
            val got = sync.pull()
            val msg = buildList {
                if (up > 0) add("드라이브로 ${up}개 보냄")
                if (got.isNotEmpty()) add("웹앱 결과 반영: ${got.joinToString(", ")}")
            }.joinToString(" · ").ifBlank { "웹앱과 동기화 완료 (새 항목 없음)" }
            sync.refreshStatus(msg)
            Result.success()
        } catch (e: YouTubeAuthException) {
            sync.refreshStatus("Google 연결이 끊겼어요: ${e.message}")
            Result.success()
        } catch (e: Exception) {
            Log.w("CloudSyncWorker", "cloud sync", e)
            sync.refreshStatus("동기화 실패 (나중에 다시 시도): ${e.message}")
            if (runAttemptCount < 5) Result.retry() else Result.failure()
        }
    }
}
