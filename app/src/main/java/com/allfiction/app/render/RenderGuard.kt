package com.allfiction.app.render

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager

/** 렌더를 미뤄야 하는 이유 (배터리·발열). WorkManager 가 나중에 다시 시도합니다. */
class RenderPausedException(message: String) : Exception(message)

/**
 * 배터리·발열 보호 (기본 가드 — 실제 기기에서 써 보며 조금씩 다듬을 부분).
 * - 충전 중이 아니고 배터리 15% 이하 → 일시정지
 * - 기기 온도 상태가 SEVERE(심각) 이상 → 일시정지
 * - 와일드 리프트가 화면에 있거나 판 녹화 중 → 일시정지 (게임 프레임 보호)
 * - 판이 끝나고 10분 동안, 배터리 40°C 이상, 기기 온도 MODERATE 이상 → 일시정지 (식은 뒤 렌더)
 * - 그 밖에 MODERATE 이상이면 [shouldThrottle] = true (렌더 사이에 쉬어 가기)
 */
class RenderGuard(context: Context) {
    private val appContext = context.applicationContext
    private val pm = appContext.getSystemService(PowerManager::class.java)

    data class Status(val batteryPct: Int, val charging: Boolean, val thermal: Int, val batteryTempC: Int)

    fun status(): Status {
        val i: Intent? = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val plugged = (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else 100
        val temp = (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10
        return Status(pct, plugged, pm.currentThermalStatus, temp)
    }

    /** 멈춰야 하면 이유를, 괜찮으면 null */
    /** @param starting true = 새 렌더를 시작할 때 (더 엄격), false = 렌더 도중 점검 */
    fun blockReason(starting: Boolean = true): String? {
        val s = status()
        val cap = com.allfiction.app.capture.CaptureBus.state.value
        val sinceMatch = System.currentTimeMillis() - lastMatchEndMs(appContext)
        return when {
            cap.gameForeground || (cap.running && cap.matchId != null) ->
                "게임 중이에요 – 게임 성능을 위해 판이 끝나면 렌더해요"
            starting && sinceMatch in 0 until COOLDOWN_MS ->
                "판이 막 끝났어요 – 폰이 식도록 ${(COOLDOWN_MS - sinceMatch) / 60_000 + 1}분 뒤에 렌더해요"
            s.batteryTempC >= (if (starting) HOT_BATTERY_C else HOT_BATTERY_C + 3) ->
                "배터리 온도 ${s.batteryTempC}°C – 식으면 이어서 렌더해요"
            starting && s.thermal >= PowerManager.THERMAL_STATUS_MODERATE ->
                "기기가 따뜻해요 – 식으면 이어서 렌더해요"
            !s.charging && s.batteryPct <= 15 -> "배터리 ${s.batteryPct}% (15% 이하) – 충전하면 이어서 렌더해요"
            s.thermal >= PowerManager.THERMAL_STATUS_SEVERE -> "기기가 뜨거워요 – 식으면 이어서 렌더해요"
            else -> null
        }
    }

    companion object {
        /** 판이 끝나고 이만큼은 렌더하지 않고 식힘 */
        const val COOLDOWN_MS = 10 * 60_000L
        const val HOT_BATTERY_C = 40

        fun markMatchEnded(context: Context) =
            context.getSharedPreferences("render_guard", Context.MODE_PRIVATE).edit().putLong("match_end", System.currentTimeMillis()).apply()

        fun lastMatchEndMs(context: Context): Long =
            context.getSharedPreferences("render_guard", Context.MODE_PRIVATE).getLong("match_end", 0L)
    }

    fun shouldThrottle(): Boolean = status().thermal >= PowerManager.THERMAL_STATUS_MODERATE

    fun check() {
        blockReason(starting = false)?.let { throw RenderPausedException(it) }
    }
}
