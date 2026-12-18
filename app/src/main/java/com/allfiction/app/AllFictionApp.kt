package com.allfiction.app

import android.app.Application
import android.util.Log
import com.allfiction.app.capture.MatchFinalizer
import com.allfiction.app.core.AppPaths
import com.allfiction.app.core.Notifications
import com.allfiction.app.core.SettingsStore
import com.allfiction.app.work.PipelineScheduler
import com.allfiction.app.data.AppDatabase
import com.allfiction.app.crash.CrashReporter
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AllFictionApp : Application() {

    /** 앱 전체 수명 동안 도는 백그라운드 작업용 */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e ->
        // 백그라운드 시작 작업이 실패해도 앱을 죽이지 않고 기록만 남김
        Log.e(TAG, "시작 작업 실패", e)
        CrashReporter.record(this, e, "앱 시작 백그라운드 작업", fatal = false)
    })

    override fun onCreate() {
        super.onCreate()
        CrashReporter.install(this)
        runCatching { Notifications.createChannels(this) }.onFailure { CrashReporter.record(this, it, "알림 채널", fatal = false) }
        runCatching { AppPaths(this) }.onFailure { CrashReporter.record(this, it, "폴더 만들기", fatal = false) }
        appScope.launch {
            // 강제 종료·재부팅으로 IN_PROGRESS 에 멈춘 렌더 작업을 PENDING 으로 복구
            val recovered = AppDatabase.get(this@AllFictionApp).clipDao()
                .recoverInProgress(System.currentTimeMillis())
            if (recovered > 0) Log.i(TAG, "IN_PROGRESS → PENDING 복구: ${recovered}개")
            runCatching { AppDatabase.get(this@AllFictionApp).clipDao().fixLegacyTestClips() }
            // 캡처 서비스가 판 마무리 전에 죽어서 CAPTURED 로 남은 판 정리
            runCatching { MatchFinalizer.finalizeOrphans(this@AllFictionApp) }
            // 정리·성과 측정·트렌드 동기화 (12시간마다) + 남은 렌더 대기 처리
            PipelineScheduler.schedulePeriodic(this@AllFictionApp)
            val settings = SettingsStore.get(this@AllFictionApp).current
            val dao = AppDatabase.get(this@AllFictionApp).clipDao()
            if (settings.autoRender && dao.nextPending() != null) PipelineScheduler.enqueueRender(this@AllFictionApp)
            if (settings.autoUpload && dao.uploadable(System.currentTimeMillis()).isNotEmpty()) PipelineScheduler.enqueueUpload(this@AllFictionApp)
        }
    }

    companion object {
        private const val TAG = "ALLFiction"
    }
}
