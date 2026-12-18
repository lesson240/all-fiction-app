package com.allfiction.app.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

object Notifications {
    const val CHANNEL_CAPTURE = "capture"
    const val CHANNEL_PIPELINE = "pipeline"
    const val CHANNEL_ALERTS = "alerts"

    const val ID_CAPTURE = 1001
    const val ID_RENDER = 1002
    const val ID_UPLOAD = 1003
    const val ID_ALERT = 1004
    const val ID_VOICE_COLLECT = 1005
    const val ID_CLOUD = 1006

    fun createChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_CAPTURE, "게임 캡처", NotificationManager.IMPORTANCE_LOW),
                NotificationChannel(CHANNEL_PIPELINE, "렌더·업로드", NotificationManager.IMPORTANCE_LOW),
                NotificationChannel(CHANNEL_ALERTS, "알림", NotificationManager.IMPORTANCE_DEFAULT),
            )
        )
    }
}
