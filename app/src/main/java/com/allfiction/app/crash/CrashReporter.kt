package com.allfiction.app.crash

import android.content.Context
import android.os.Build
import android.util.Log
import com.allfiction.app.BuildConfigCompat
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 앱이 죽을 때 오류 내용을 파일로 남기고, 다음에 앱을 열면 [CrashActivity] 로 보여 줍니다.
 * PC 없이도 오류를 복사·공유해서 알려 줄 수 있게 하려는 용도예요.
 */
object CrashReporter {
    private const val TAG = "CrashReporter"
    private const val FILE = "crash/last_crash.txt"

    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE)

    /** Application.onCreate 맨 처음에 한 번 호출 */
    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            record(app, error, "스레드: ${thread.name}")
            previous?.uncaughtException(thread, error)
        }
    }

    /** 앱을 죽이지 않는 오류도 기록 (백그라운드 작업 등). 이미 기록된 앱 종료 오류는 덮어쓰지 않아요 */
    fun record(context: Context, error: Throwable, where: String, fatal: Boolean = true) {
        try {
            val f = file(context)
            if (!fatal && f.exists()) return
            f.parentFile?.mkdirs()
            val sw = StringWriter()
            error.printStackTrace(PrintWriter(sw))
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date())
            val text = buildString {
                appendLine("ALL Fiction ${BuildConfigCompat.versionName(context)} 오류 보고")
                appendLine("시간: $time")
                appendLine("기기: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                appendLine(where + if (fatal) " (앱 종료)" else " (앱은 계속 실행)")
                appendLine()
                append(sw.toString())
            }
            f.writeText(text)
        } catch (t: Throwable) {
            Log.e(TAG, "오류 기록 실패", t)
        }
    }

    fun pending(context: Context): String? =
        runCatching { file(context).takeIf { it.exists() }?.readText() }.getOrNull()

    fun clear(context: Context) {
        runCatching { file(context).delete() }
    }
}
