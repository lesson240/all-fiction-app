package com.allfiction.app.core

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.os.Process
import android.provider.Settings

/** 온보딩에서 안내하는 권한 상태 */
data class PermissionStatus(
    val recordAudio: Boolean,
    val notifications: Boolean,
    val batteryExempt: Boolean,
    val usageAccess: Boolean,
    val wildRiftInstalled: Boolean,
) {
    /** 필수 4종 중 런타임 확인이 가능한 3종 + 사용 정보 접근 (화면 캡처는 판마다 동의) */
    val allReady: Boolean get() = recordAudio && notifications && batteryExempt && usageAccess

    companion object {
        fun check(context: Context): PermissionStatus = PermissionStatus(
            recordAudio = granted(context, Manifest.permission.RECORD_AUDIO),
            notifications = granted(context, Manifest.permission.POST_NOTIFICATIONS),
            batteryExempt = context.getSystemService(PowerManager::class.java)
                .isIgnoringBatteryOptimizations(context.packageName),
            usageAccess = hasUsageAccess(context),
            wildRiftInstalled = isInstalled(context, WILD_RIFT_PACKAGE),
        )

        private fun granted(context: Context, perm: String) =
            context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

        fun hasUsageAccess(context: Context): Boolean {
            val appOps = context.getSystemService(AppOpsManager::class.java)
            val mode = appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
            )
            return if (mode == AppOpsManager.MODE_DEFAULT) {
                context.checkSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED
            } else {
                mode == AppOpsManager.MODE_ALLOWED
            }
        }

        fun isInstalled(context: Context, pkg: String): Boolean = try {
            context.packageManager.getApplicationInfo(pkg, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }

        /** 배터리 최적화 제외 요청 대화상자 */
        fun batteryExemptionIntent(context: Context): Intent =
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(Uri.parse("package:${context.packageName}"))

        /** 사용 정보 접근 설정 화면 (Android 10+ 는 앱 지정 화면으로 바로 이동 시도) */
        fun usageAccessIntent(context: Context): Intent =
            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                .setData(Uri.parse("package:${context.packageName}"))

        fun usageAccessFallbackIntent(): Intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
    }
}
