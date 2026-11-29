package com.mudassir.memory.service

import android.content.Context
import com.mudassir.memory.data.TrashPolicy
import com.mudassir.memory.memoryApp
import com.mudassir.memory.ui.Fmt

/** Reminds the user to empty the trash, and stops the trash from filling the phone. */
object StorageWatch {
    /** Runs on a background thread when recording starts and whenever a new block begins. */
    @Synchronized
    fun check(context: Context) {
        val app = context.memoryApp
        val store = app.store
        val now = System.currentTimeMillis()

        val toFree = TrashPolicy.bytesToFree(store.freeBytes())
        if (toFree > 0 && store.trashBytes() > 0) {
            val freed = store.deleteOldestTrash(toFree)
            Notifications.showTrashCleaned(
                context,
                "Phone storage was almost full, so Memory deleted the oldest ${Fmt.bytes(freed)} of its trash " +
                    "to keep the phone working and keep recording.",
            )
        }

        val trashBytes = store.trashBytes()
        val freeBytes = store.freeBytes()
        if (!TrashPolicy.needsAttention(trashBytes, freeBytes, app.prefs.trashLimitBytes)) {
            Notifications.cancelTrashReminder(context)
            return
        }
        if (!TrashPolicy.shouldRemind(now, app.prefs.lastTrashReminderMs)) return
        app.prefs.lastTrashReminderMs = now

        val hours = store.listTrash().sumOf { it.endMs - it.startMs } / 3_600_000.0
        val amount = Fmt.bytes(trashBytes)
        if (freeBytes < TrashPolicy.LOW_FREE_BYTES) {
            Notifications.showTrashReminder(
                context,
                title = "Phone storage is running low",
                text = "Memory's trash is using $amount. Save anything you want to keep, then empty the trash.",
            )
        } else {
            Notifications.showTrashReminder(
                context,
                title = "Memory's trash is $amount",
                text = "That's about ${Fmt.hours(hours)} of older audio. Save anything you want to keep, then empty the trash.",
            )
        }
    }
}
