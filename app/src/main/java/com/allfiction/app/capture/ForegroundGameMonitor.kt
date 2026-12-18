package com.allfiction.app.capture

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import com.allfiction.app.core.PermissionStatus
import com.allfiction.app.core.WILD_RIFT_PACKAGE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 와일드 리프트가 지금 화면 맨 앞에 있는지 감시합니다.
 *
 * 사용 정보 접근(UsageStatsManager) 이벤트를 1.5초마다 읽어서, 가장 최근에 화면에 올라온(RESUMED)
 * 앱이 와일드 리프트인지 봅니다. 알림창을 잠깐 내리거나 게임 부스터 패널이 뜨는 정도로
 * 녹화가 끊기지 않도록, 백그라운드 판정은 [backgroundDebounceMs] 동안 이어질 때만 내립니다.
 *
 * 사용 정보 접근 권한이 없으면 항상 '포그라운드'로 간주합니다 (= 계속 녹화).
 */
class ForegroundGameMonitor(
    context: Context,
    private val targetPackage: String = WILD_RIFT_PACKAGE,
    private val pollIntervalMs: Long = 1_500,
    private val backgroundDebounceMs: Long = 3_000,
) {
    data class State(
        val gameForeground: Boolean,
        val usageAccess: Boolean,
        val lastForegroundPackage: String?,
        /** 게임이 마지막으로 백그라운드로 간 시각 (elapsed ms 아님, 벽시계 ms) */
        val backgroundSinceMs: Long?,
    )

    private val appContext = context.applicationContext
    private val usm = appContext.getSystemService(UsageStatsManager::class.java)
    private val _state = MutableStateFlow(State(false, PermissionStatus.hasUsageAccess(appContext), null, null))
    val state: StateFlow<State> = _state

    private var job: Job? = null
    private var lastQueryMs = 0L
    private var lastResumedPackage: String? = null
    private var rawForeground = false
    private var rawChangedAtMs = 0L

    fun start(scope: CoroutineScope) {
        if (job != null) return
        val now = System.currentTimeMillis()
        // 처음에는 최근 6시간 이벤트로 현재 맨 앞 앱을 알아냅니다
        lastQueryMs = now - 6 * 60 * 60 * 1000L
        job = scope.launch {
            while (isActive) {
                tick()
                delay(pollIntervalMs)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        val access = PermissionStatus.hasUsageAccess(appContext)
        if (!access) {
            _state.value = State(gameForeground = true, usageAccess = false, lastForegroundPackage = null, backgroundSinceMs = null)
            return
        }
        try {
            val events = usm.queryEvents(lastQueryMs, now)
            val e = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(e)
                when (e.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> lastResumedPackage = e.packageName
                    UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED ->
                        if (e.packageName == lastResumedPackage && e.packageName == targetPackage) {
                            // 게임이 멈췄지만 다른 앱 RESUMED 가 아직 안 온 경우 (홈 화면 등)
                            lastResumedPackage = null
                        }
                }
            }
            lastQueryMs = now - 1 // 경계 이벤트 누락 방지
        } catch (_: Exception) {
            // 일부 기기에서 잠금 직후 queryEvents 가 실패할 수 있음 → 이전 판단 유지
        }

        val fg = lastResumedPackage == targetPackage
        if (fg != rawForeground) {
            rawForeground = fg
            rawChangedAtMs = now
        }
        val prev = _state.value
        val decided = when {
            fg -> true
            !prev.gameForeground -> false
            else -> now - rawChangedAtMs < backgroundDebounceMs // 잠깐 가려진 건 무시
        }
        _state.value = State(
            gameForeground = decided,
            usageAccess = true,
            lastForegroundPackage = lastResumedPackage,
            backgroundSinceMs = if (decided) null else (prev.backgroundSinceMs ?: rawChangedAtMs),
        )
    }
}
