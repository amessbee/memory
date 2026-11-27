package com.mudassir.memory.data

import android.content.Context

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

    private companion object {
        const val KEY_WANT_RECORDING = "want_recording"
        const val KEY_BLOCK_MINUTES = "block_minutes"
        const val KEY_STATUS_ICON = "status_icon"
    }
}
