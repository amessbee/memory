package com.mudassir.memory.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.mudassir.memory.memoryApp

/**
 * After a reboot or app update, resume recording if it was on. Android 14+ forbids starting the
 * microphone from here, so on those versions we post a "tap to resume" notification instead.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!context.memoryApp.prefs.wantRecording) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Notifications.showResumePrompt(context)
        } else {
            runCatching { RecorderService.start(context) }
                .onFailure { Notifications.showResumePrompt(context) }
        }
    }
}
