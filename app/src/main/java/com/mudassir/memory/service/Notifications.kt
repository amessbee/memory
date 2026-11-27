package com.mudassir.memory.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.mudassir.memory.MainActivity
import com.mudassir.memory.R

object Notifications {
    /** Same notification, two channels: Android only hides the status-bar icon for MIN importance. */
    const val CHANNEL_RECORDING = "recording"
    const val CHANNEL_RECORDING_QUIET = "recording_quiet"
    const val CHANNEL_ALERTS = "alerts"

    const val ID_RECORDING = 1
    const val ID_RESUME = 2

    fun createChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_RECORDING, "Recording", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while Memory is recording, with an icon in the status bar"
                    setShowBadge(false)
                },
                NotificationChannel(CHANNEL_RECORDING_QUIET, "Recording (no status bar icon)", NotificationManager.IMPORTANCE_MIN).apply {
                    description = "Shown while Memory is recording, tucked away at the bottom of the shade"
                    setShowBadge(false)
                },
                NotificationChannel(CHANNEL_ALERTS, "Recording paused", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Tells you when recording stopped and needs a tap to resume"
                },
            ),
        )
    }

    fun recording(context: Context, showStatusIcon: Boolean, blockMinutes: Int): Notification =
        NotificationCompat.Builder(context, if (showStatusIcon) CHANNEL_RECORDING else CHANNEL_RECORDING_QUIET)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle("Catching moments")
            .setContentText("Keeping the last $blockMinutes–${blockMinutes * 2} min · tap to clip")
            .setContentIntent(openAppIntent(context))
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(if (showStatusIcon) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_MIN)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "Save last 1 min", RecorderService.savePendingIntent(context, 60))
            .addAction(0, "Save last 5 min", RecorderService.savePendingIntent(context, 300))
            .build()

    /** Android 14+ won't let an app start the microphone from the background, so we ask for a tap. */
    fun showResumePrompt(context: Context, reason: String = "Tap to start catching moments again") {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle("Memory is not recording")
            .setContentText(reason)
            .setContentIntent(openAppIntent(context))
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(context).notify(ID_RESUME, notification)
    }

    fun cancelResumePrompt(context: Context) {
        NotificationManagerCompat.from(context).cancel(ID_RESUME)
    }

    private fun openAppIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}
