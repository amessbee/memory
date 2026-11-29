package com.mudassir.memory.data

import android.content.Context
import com.mudassir.memory.ml.SpeakerLabels
import com.mudassir.memory.ml.SpeakerTagger

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("memory_prefs", Context.MODE_PRIVATE)

    /** True from the moment the user taps Start until they tap Stop; used to resume after reboots. */
    var wantRecording: Boolean
        get() = sp.getBoolean(KEY_WANT_RECORDING, false)
        set(value) = sp.edit().putBoolean(KEY_WANT_RECORDING, value).apply()

    var blockMinutes: Int
        get() = sp.getInt(KEY_BLOCK_MINUTES, 30)
        set(value) = sp.edit().putInt(KEY_BLOCK_MINUTES, value).apply()

    val blockMs: Long get() = blockMinutes * 60_000L

    var showStatusIcon: Boolean
        get() = sp.getBoolean(KEY_STATUS_ICON, true)
        set(value) = sp.edit().putBoolean(KEY_STATUS_ICON, value).apply()

    /** Remind the user to empty the trash once it is bigger than this. */
    var trashLimitMb: Int
        get() = sp.getInt(KEY_TRASH_LIMIT_MB, 1024)
        set(value) = sp.edit().putInt(KEY_TRASH_LIMIT_MB, value).apply()

    val trashLimitBytes: Long get() = trashLimitMb * (1L shl 20)

    /** Colour the waveform by who is speaking (on-device speech models). */
    var speakerColors: Boolean
        get() = sp.getBoolean(KEY_SPEAKER_COLORS, true)
        set(value) = sp.edit().putBoolean(KEY_SPEAKER_COLORS, value).apply()

    /** Stop colouring voices while Battery Saver is on. Off by default: some people keep it on all the time. */
    var pauseColorsOnBatterySaver: Boolean
        get() = sp.getBoolean(KEY_PAUSE_ON_BATTERY_SAVER, false)
        set(value) = sp.edit().putBoolean(KEY_PAUSE_ON_BATTERY_SAVER, value).apply()

    /** At most this many speaker colours at a time (2–12). */
    var maxColors: Int
        get() = sp.getInt(KEY_MAX_COLORS, SpeakerLabels.MAX_COLORS)
        set(value) = sp.edit().putInt(KEY_MAX_COLORS, value.coerceIn(2, SpeakerLabels.MAX_COLORS)).apply()

    /** How closely two runs of speech must match to count as the same person (0.40–0.60). */
    var voiceMatchThreshold: Float
        get() = sp.getFloat(KEY_VOICE_THRESHOLD, SpeakerTagger.DEFAULT_THRESHOLD)
            .coerceIn(SpeakerTagger.MIN_THRESHOLD, SpeakerTagger.MAX_THRESHOLD)
        set(value) = sp.edit().putFloat(KEY_VOICE_THRESHOLD, value).apply()

    val speakerSettings: SpeakerTagger.Settings get() = SpeakerTagger.Settings(maxColors, voiceMatchThreshold)

    var lastTrashReminderMs: Long
        get() = sp.getLong(KEY_LAST_TRASH_REMINDER, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_TRASH_REMINDER, value).apply()

    private companion object {
        const val KEY_WANT_RECORDING = "want_recording"
        const val KEY_BLOCK_MINUTES = "block_minutes"
        const val KEY_STATUS_ICON = "status_icon"
        const val KEY_TRASH_LIMIT_MB = "trash_limit_mb"
        const val KEY_LAST_TRASH_REMINDER = "last_trash_reminder"
        const val KEY_SPEAKER_COLORS = "speaker_colors"
        const val KEY_MAX_COLORS = "max_colors"
        const val KEY_PAUSE_ON_BATTERY_SAVER = "pause_colors_on_battery_saver"
        // v2: voices are now compared over whole runs of speech, which needs a different scale, so a
        // value chosen for version 1.1 (1.5 s voiceprints) is not carried over.
        const val KEY_VOICE_THRESHOLD = "voice_threshold_v2"
    }
}
