package com.mudassir.memory.ml

/** What each byte of a `.spk` file means. One byte per audio frame (~23 ms), aligned with the `.lvl` file. */
object SpeakerLabels {
    /** Not analysed (speaker colours off, or the analyser fell behind). */
    const val NONE: Byte = 0

    /** Analysed: no speech (silence, music, noise). */
    const val BACKGROUND: Byte = 1

    /** Speech whose speaker isn't known (yet, or the stretch was too short to tell). */
    const val SPEECH: Byte = 2

    /** Speech by the speaker shown in colour slot (label - FIRST_SPEAKER). */
    const val FIRST_SPEAKER: Int = 3

    const val MAX_COLORS = 12

    fun speaker(slot: Int): Byte = (FIRST_SPEAKER + slot).toByte()

    /** Colour slot of a label, or -1 if it isn't a speaker. */
    fun slotOf(label: Int): Int = if (label >= FIRST_SPEAKER) label - FIRST_SPEAKER else -1
}
