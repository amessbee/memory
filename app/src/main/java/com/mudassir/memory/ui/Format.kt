package com.mudassir.memory.ui

import android.content.Context
import android.text.format.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Wall-clock formatting that follows the phone's 12/24-hour setting. */
class TimeFormatter(context: Context) {
    private val is24 = DateFormat.is24HourFormat(context)
    private val full = SimpleDateFormat(if (is24) "H:mm:ss" else "h:mm:ss a", Locale.getDefault())
    private val short = SimpleDateFormat(if (is24) "H:mm" else "h:mm a", Locale.getDefault())
    private val tick = SimpleDateFormat(if (is24) "H:mm" else "h:mm", Locale.getDefault())
    private val tickSeconds = SimpleDateFormat(if (is24) "H:mm:ss" else "h:mm:ss", Locale.getDefault())
    private val day = SimpleDateFormat("EEE d MMM", Locale.getDefault())

    fun time(ms: Long, seconds: Boolean = true): String = (if (seconds) full else short).format(Date(ms))
    fun tick(ms: Long, seconds: Boolean): String = (if (seconds) tickSeconds else tick).format(Date(ms))
    fun dayAndTime(ms: Long): String = day.format(Date(ms)) + ", " + short.format(Date(ms))
}

object Fmt {
    /** "28 s", "4:05", "1:02:03". */
    fun duration(ms: Long): String {
        val total = ((ms + 500) / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return when {
            h > 0 -> String.format(Locale.US, "%d:%02d:%02d", h, m, s)
            m > 0 -> String.format(Locale.US, "%d:%02d", m, s)
            else -> "$s s"
        }
    }

    /** Rough span for labels: "45 s", "2 min", "1 h". */
    fun span(ms: Long): String = when {
        ms >= 3_600_000 -> "${(ms + 1_800_000) / 3_600_000} h"
        ms >= 60_000 -> "${(ms + 30_000) / 60_000} min"
        else -> "${(ms + 500) / 1000} s"
    }

    fun bytes(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> String.format(Locale.US, "%.1f MB", bytes / (1L shl 20).toDouble())
        bytes >= 1L shl 10 -> "${bytes shr 10} KB"
        else -> "$bytes B"
    }
}
