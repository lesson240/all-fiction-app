package com.allfiction.app

import android.content.Context

/** 버전 이름 (BuildConfig 생성을 켜지 않고 읽기) */
object BuildConfigCompat {
    fun versionName(context: Context): String =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "" }.getOrDefault("")
}
