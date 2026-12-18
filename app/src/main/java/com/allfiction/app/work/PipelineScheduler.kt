package com.allfiction.app.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.TimeUnit

/** 렌더·업로드 진행 상황 한 줄 (화면 표시용) */
object PipelineStatus {
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message
    fun post(text: String) { _message.value = text }
}

/** 게임 후 일괄 처리(렌더 → 업로드) 예약 창구 */
object PipelineScheduler {
    private const val RENDER = "allfiction-render"
    private const val UPLOAD = "allfiction-upload"
    private const val UPLOAD_LATER = "allfiction-upload-later"
    private const val MAINTENANCE = "allfiction-maintenance"
    private const val CLOUD = "allfiction-cloud"

    fun onMatchFinalized(context: Context) = enqueueRender(context)

    fun enqueueRender(context: Context) {
        val req = OneTimeWorkRequestBuilder<RenderWorker>()
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            .build()
        // 이미 돌고 있으면 그 작업이 새 PENDING 까지 이어서 처리합니다
        WorkManager.getInstance(context).enqueueUniqueWork(RENDER, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    fun enqueueUpload(context: Context, notBeforeMs: Long = 0) {
        val delayMs = (notBeforeMs - System.currentTimeMillis()).coerceAtLeast(0)
        val req = OneTimeWorkRequestBuilder<YouTubeUploadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
            .build()
        // 지금 올릴 것은 이어 붙이고, 나중(내일·30분 뒤)에 올릴 것은 예약을 하나로 유지
        if (delayMs > 0) {
            WorkManager.getInstance(context).enqueueUniqueWork(UPLOAD_LATER, ExistingWorkPolicy.REPLACE, req)
        } else {
            WorkManager.getInstance(context).enqueueUniqueWork(UPLOAD, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
        }
    }

    fun schedulePeriodic(context: Context) {
        val req = PeriodicWorkRequestBuilder<MaintenanceWorker>(12, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(MAINTENANCE, ExistingPeriodicWorkPolicy.KEEP, req)
    }

    /** 드라이브로 수집물 올리기 + 웹앱 결과 받기 (네트워크 연결 시) */
    fun enqueueCloudSync(context: Context) {
        val req = OneTimeWorkRequestBuilder<CloudSyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(CLOUD, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    fun runMaintenanceNow(context: Context) {
        WorkManager.getInstance(context).enqueue(OneTimeWorkRequestBuilder<MaintenanceWorker>().build())
    }
}
