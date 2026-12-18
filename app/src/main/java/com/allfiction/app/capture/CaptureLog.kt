package com.allfiction.app.capture

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 캡처 세션 기록 CSV (다운로드/ALLFiction/capture_날짜.csv).
 * 감도 조정에 쓰도록 마커·병합·클립 저장·판 종료를 한 줄씩 남기고, 매 줄 flush 합니다.
 * 열: kind, local_time, rms_db, baseline_db, score, note
 */
class CaptureLog private constructor(private val writer: BufferedWriter) {
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.KOREA)

    @Synchronized
    fun line(kind: String, rmsDb: Float = Float.NaN, baselineDb: Float = Float.NaN, score: Float = Float.NaN, note: String = "") {
        try {
            writer.write(
                "$kind,${timeFmt.format(Date())},${fmt(rmsDb)},${fmt(baselineDb)},${fmt(score)},${note.replace(',', ' ')}\n"
            )
            writer.flush()
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun close() {
        try { writer.close() } catch (_: Exception) {}
    }

    private fun fmt(v: Float) = if (v.isNaN()) "" else String.format(Locale.US, "%.1f", v)

    companion object {
        fun open(context: Context, header: String): CaptureLog? = try {
            val name = "capture_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".csv"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ALLFiction")
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            val os = uri?.let { resolver.openOutputStream(it) }
            os?.let {
                val w = BufferedWriter(OutputStreamWriter(it, Charsets.UTF_8))
                w.write("﻿")
                w.write("# ALL Fiction 캡처 기록 · ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE}\n")
                w.write("# $header\n")
                w.write("kind,local_time,rms_db,baseline_db,score,note\n")
                w.flush()
                CaptureLog(w)
            }
        } catch (_: Exception) {
            null
        }
    }
}
