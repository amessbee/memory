package com.mudassir.memory.ui

import android.content.Context
import android.text.format.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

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

    /** "Today", "Yesterday" or "Wed 26 Nov". */
    fun relativeDay(ms: Long): String {
        val cal = Calendar.getInstance()
        val today = startOfDay(cal, System.currentTimeMillis())
        cal.timeInMillis = today
        cal.add(Calendar.DAY_OF_YEAR, -1)
        val yesterday = cal.timeInMillis
        return when (startOfDay(cal, ms)) {
            today -> "Today"
            yesterday -> "Yesterday"
            else -> day.format(Date(ms))
        }
    }

    companion object {
        fun startOfDay(cal: Calendar, ms: Long): Long {
            cal.timeInMillis = ms
            cal.set(Calendar.HOUR_OF_DAY, 0)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            return cal.timeInMillis
        }
    }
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

    /** To a tenth of a second, for editing: "3.2 s", "1:05.3". */
    fun preciseDuration(ms: Long): String {
        val tenths = ((ms + 50) / 100).coerceAtLeast(0)
        val s = tenths / 10
        return if (s < 60) String.format(Locale.US, "%d.%d s", s, tenths % 10) else String.format(Locale.US, "%d:%02d.%d", s / 60, s % 60, tenths % 10)
    }

    /** A position within a clip: "0:05", "12:30", "1:02:03". */
    fun clock(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
    }

    /** Rough span for labels: "45 s", "2 min", "1 h". */
    fun span(ms: Long): String = when {
        ms >= 3_600_000 -> "${(ms + 1_800_000) / 3_600_000} h"
        ms >= 60_000 -> "${(ms + 30_000) / 60_000} min"
        else -> "${(ms + 500) / 1000} s"
    }

    /** "40 min", "5 h", "26 h". */
    fun hours(hours: Double): String = when {
        hours < 1 -> "${(hours * 60).roundToInt().coerceAtLeast(1)} min"
        else -> "${hours.roundToInt()} h"
    }

    fun bytes(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> String.format(Locale.US, "%.1f MB", bytes / (1L shl 20).toDouble())
        bytes >= 1L shl 10 -> "${bytes shr 10} KB"
        else -> "$bytes B"
    }
}
