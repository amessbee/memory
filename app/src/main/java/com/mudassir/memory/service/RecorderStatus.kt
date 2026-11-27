package com.mudassir.memory.service

import kotlinx.coroutines.flow.MutableStateFlow

/** Process-wide recorder state shared by the service, the UI and the Quick Settings tile. */
object RecorderStatus {
    data class State(
        val running: Boolean = false,
        val sinceMs: Long = 0L,
        /** Set while recording is on but the microphone can't be opened (e.g. during a phone call). */
        val problem: String? = null,
    )

    val state = MutableStateFlow(State())

    /** Recent input loudness, 0..1. */
    val level = MutableStateFlow(0f)
}
