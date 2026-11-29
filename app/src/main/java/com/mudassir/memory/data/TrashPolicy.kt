package com.mudassir.memory.data

/** When to remind the user about the trash, and when the phone is too full to keep all of it. */
object TrashPolicy {
    /** Below this much free space, remind even if the trash is under the user's limit. */
    const val LOW_FREE_BYTES = 2L shl 30 // 2 GB

    /** Below this much free space, delete the oldest trash so the phone (and recording) keeps working. */
    const val CRITICAL_FREE_BYTES = 1L shl 30 // 1 GB

    /** How much free space to get back to after deleting for [CRITICAL_FREE_BYTES]. */
    const val TARGET_FREE_BYTES = 3L shl 29 // 1.5 GB

    /** Ignore low phone storage while the trash is too small to make a difference. */
    const val MIN_TRASH_FOR_LOW_SPACE = 100L shl 20 // 100 MB

    const val REMIND_EVERY_MS = 24 * 60 * 60_000L

    /** Limits offered in Settings, in MB. */
    val LIMIT_OPTIONS_MB = listOf(500, 1024, 2048, 5120)

    fun needsAttention(trashBytes: Long, freeBytes: Long, limitBytes: Long): Boolean =
        trashBytes >= limitBytes || (freeBytes < LOW_FREE_BYTES && trashBytes >= MIN_TRASH_FOR_LOW_SPACE)

    /** Bytes of trash to delete right now: zero unless the phone is nearly full. */
    fun bytesToFree(freeBytes: Long): Long =
        if (freeBytes < CRITICAL_FREE_BYTES) TARGET_FREE_BYTES - freeBytes else 0L

    fun shouldRemind(nowMs: Long, lastReminderMs: Long): Boolean = nowMs - lastReminderMs >= REMIND_EVERY_MS
}
