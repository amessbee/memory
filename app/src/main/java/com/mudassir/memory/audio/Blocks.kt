package com.mudassir.memory.audio

import java.util.TimeZone

/**
 * Clock-aligned blocks (e.g. 7:00–7:30, 7:30–8:00). Uses the zone's standard offset so the index
 * never jumps at daylight-saving changes; 15/30/60-minute blocks still line up with the wall clock.
 */
object Blocks {
    fun index(timeMs: Long, blockMs: Long, tz: TimeZone = TimeZone.getDefault()): Long =
        Math.floorDiv(timeMs + tz.rawOffset, blockMs)

    fun start(index: Long, blockMs: Long, tz: TimeZone = TimeZone.getDefault()): Long =
        index * blockMs - tz.rawOffset

    fun startOf(timeMs: Long, blockMs: Long, tz: TimeZone = TimeZone.getDefault()): Long =
        start(index(timeMs, blockMs, tz), blockMs, tz)
}
