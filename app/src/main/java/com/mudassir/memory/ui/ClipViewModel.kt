package com.mudassir.memory.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mudassir.memory.audio.Blocks
import com.mudassir.memory.audio.Timeline
import com.mudassir.memory.audio.TimelineLoader
import com.mudassir.memory.audio.TrashBlock
import com.mudassir.memory.data.ClipNames
import com.mudassir.memory.data.NothingRecordedException
import com.mudassir.memory.memoryApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

data class BlockRange(val startMs: Long, val endMs: Long, val isCurrent: Boolean)

/**
 * State of the clip editor: what's loaded (the live buffer, or one block from the trash with its
 * neighbours), which part of it is on screen (the "view"), and which part is selected for saving.
 * All times are wall-clock milliseconds.
 */
class ClipViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application.memoryApp

    var timeline by mutableStateOf(Timeline.EMPTY)
        private set
    var viewStart by mutableLongStateOf(0L)
        private set
    var viewEnd by mutableLongStateOf(0L)
        private set
    var selStart by mutableLongStateOf(0L)
        private set
    var selEnd by mutableLongStateOf(0L)
        private set

    /** While true the view keeps sliding so "now" stays at the right edge. */
    var followLive by mutableStateOf(true)
        private set
    var saving by mutableStateOf(false)
        private set
    var loaded by mutableStateOf(false)
        private set

    /** The trashed block being looked at, or null while showing the live buffer. */
    var archiveBlock by mutableStateOf<LongRange?>(null)
        private set

    /** Most recently trashed blocks, newest first, offered as shortcuts below the live buffer. */
    var recentTrash by mutableStateOf<List<TrashBlock>>(emptyList())
        private set

    /** What [refresh] loads while [archiveBlock] is set: the block plus one block either side. */
    private var archiveWindow: LongRange? = null
    private var pendingSelection: LongRange? = null
    private var trashStamp = -1L
    private val loader = TimelineLoader()

    val player = PreviewPlayer(application, app.exporter, app.scope)

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages

    private var initialized = false

    /** Width the user asked for; the actual view is narrower while less than that has been recorded. */
    private var wantedWidth = DEFAULT_VIEW_MS

    val blockMs: Long get() = app.prefs.blockMs
    val selectionMs: Long get() = selEnd - selStart

    /** Re-reads the buffer every second while the screen is visible. */
    suspend fun refreshLoop(): Nothing {
        while (true) {
            refresh()
            delay(1_000)
        }
    }

    private suspend fun refresh() {
        val window = archiveWindow
        val store = app.store
        val block = blockMs
        val stamp = withContext(Dispatchers.IO) { store.trashDir.lastModified() }
        // Trashed audio never changes, so only reload it if the trash itself changed (emptied).
        if (window != null && loaded && stamp == trashStamp) return
        val trashChanged = stamp != trashStamp
        val (tl, trash) = withContext(Dispatchers.IO) {
            val segments = if (window == null) {
                store.list()
            } else {
                store.listAll().filter { it.endMs > window.first && it.startMs <= window.last }
            }
            val trash = if (window == null && trashChanged) {
                TrashBlock.group(store.listTrash(), block).takeLast(RECENT_TRASH).asReversed()
            } else {
                null
            }
            loader.load(segments) to trash
        }
        if (window != archiveWindow) return // switched between live and trash while loading
        trashStamp = stamp
        trash?.let { recentTrash = it }
        timeline = tl
        loaded = true
        if (tl.isEmpty) {
            if (window != null) {
                backToNow()
                _messages.emit("That audio was deleted when the trash was emptied")
            }
            return
        }
        pendingSelection?.let { selection ->
            pendingSelection = null
            initialized = true
            selectRange(selection.first, selection.last)
            return
        }
        if (!initialized) {
            initialized = true
            selEnd = tl.endMs
            selStart = max(tl.startMs, tl.endMs - DEFAULT_SELECTION_MS)
            followLive = true
            setView(tl.endMs - DEFAULT_VIEW_MS, tl.endMs)
            return
        }
        if (followLive) {
            setView(tl.endMs - wantedWidth, tl.endMs, remember = false)
        } else {
            setView(viewStart, viewEnd, remember = false)
        }
        clampSelection()
    }

    // --- View (what's on screen) -------------------------------------------------------------

    private fun setView(start: Long, end: Long, remember: Boolean = true) {
        if (remember) wantedWidth = (end - start).coerceAtLeast(MIN_VIEW_MS)
        val tl = timeline
        val width = (end - start).coerceIn(MIN_VIEW_MS, max(MIN_VIEW_MS, tl.durationMs))
        var s = start
        if (s + width > tl.endMs) s = tl.endMs - width
        if (s < tl.startMs) s = tl.startMs
        viewStart = s
        viewEnd = s + width
    }

    private fun updateFollow() {
        followLive = archiveWindow == null && viewEnd >= timeline.endMs - FOLLOW_TOLERANCE_MS
    }

    fun pan(deltaMs: Long) {
        setView(viewStart + deltaMs, viewEnd + deltaMs, remember = false)
        updateFollow()
    }

    fun zoom(factor: Float, anchorMs: Long) {
        if (factor <= 0f) return
        val width = viewEnd - viewStart
        val newWidth = (width / factor).toLong()
        val fraction = (anchorMs - viewStart).toDouble() / width
        val start = anchorMs - (newWidth * fraction).toLong()
        setView(start, start + newWidth)
        updateFollow()
    }

    fun zoomIn() = zoom(2f, zoomAnchor())
    fun zoomOut() = zoom(0.5f, zoomAnchor())

    private fun zoomAnchor(): Long = when {
        followLive -> viewEnd
        selStart < viewEnd && selEnd > viewStart -> (max(selStart, viewStart) + min(selEnd, viewEnd)) / 2
        else -> (viewStart + viewEnd) / 2
    }

    fun centerOn(timeMs: Long) {
        val half = (viewEnd - viewStart) / 2
        setView(timeMs - half, timeMs + half, remember = false)
        updateFollow()
    }

    fun jumpToNow() {
        if (archiveWindow != null) return backToNow()
        setView(timeline.endMs - wantedWidth, timeline.endMs, remember = false)
        followLive = true
    }

    // --- Trash ---------------------------------------------------------------------------------

    /** Shows a block from the trash, with the whole block selected. */
    fun openTrashBlock(startMs: Long, endMs: Long) {
        player.stop()
        val block = blockMs
        archiveBlock = startMs..endMs
        // The block itself plus one whole block either side, for moments that cross a boundary.
        val blockStart = Blocks.startOf(startMs, block)
        archiveWindow = (blockStart - block) until (blockStart + 2 * block)
        pendingSelection = startMs..endMs
        reload(followLive = false)
    }

    /** Back to the live buffer. */
    fun backToNow() {
        player.stop()
        archiveBlock = null
        archiveWindow = null
        pendingSelection = null
        initialized = false
        reload(followLive = true)
    }

    private fun reload(followLive: Boolean) {
        this.followLive = followLive
        timeline = Timeline.EMPTY
        loaded = false
        trashStamp = -1L
        viewModelScope.launch { refresh() }
    }

    // --- Selection (what will be saved) ------------------------------------------------------

    fun setSelectionStart(timeMs: Long) {
        selStart = timeMs.coerceIn(timeline.startMs, max(timeline.startMs, selEnd - MIN_SELECTION_MS))
    }

    fun setSelectionEnd(timeMs: Long) {
        selEnd = timeMs.coerceIn(min(timeline.endMs, selStart + MIN_SELECTION_MS), timeline.endMs)
    }

    fun nudgeStart(deltaMs: Long) = setSelectionStart(selStart + deltaMs)
    fun nudgeEnd(deltaMs: Long) = setSelectionEnd(selEnd + deltaMs)

    fun startAtPlayhead() {
        player.positionMs?.let { setSelectionStart(it) }
    }

    fun endAtPlayhead() {
        player.positionMs?.let { setSelectionEnd(it) }
    }

    fun selectLast(ms: Long) {
        val end = timeline.endMs
        selectRange(end - ms, end)
    }

    fun selectRange(startMs: Long, endMs: Long) {
        selStart = max(timeline.startMs, startMs)
        selEnd = min(timeline.endMs, endMs)
        clampSelection()
        val pad = max(1_500L, (selEnd - selStart) / 8)
        setView(selStart - pad, selEnd + pad)
        updateFollow()
    }

    private fun clampSelection() {
        val tl = timeline
        var s = selStart.coerceIn(tl.startMs, tl.endMs)
        var e = selEnd.coerceIn(tl.startMs, tl.endMs)
        if (e - s < MIN_SELECTION_MS) {
            if (e + MIN_SELECTION_MS <= tl.endMs) e = s + MIN_SELECTION_MS else s = max(tl.startMs, e - MIN_SELECTION_MS)
        }
        selStart = s
        selEnd = e
    }

    /** Clock-aligned blocks that have audio in them, oldest first. */
    fun blocks(): List<BlockRange> {
        val tl = timeline
        if (tl.isEmpty) return emptyList()
        val block = blockMs
        val nowIndex = Blocks.index(System.currentTimeMillis(), block)
        return tl.segments.map { Blocks.index(it.startMs, block) }.distinct().sorted().map { index ->
            val start = Blocks.start(index, block)
            BlockRange(max(start, tl.startMs), min(start + block, tl.endMs), isCurrent = index == nowIndex)
        }
    }

    // --- Playback ----------------------------------------------------------------------------

    fun playFrom(timeMs: Long) {
        player.play(timeMs, min(timeline.endMs, timeMs + TAP_PLAY_MS))
    }

    fun togglePlaySelection() {
        if (player.active) player.stop() else player.play(selStart, selEnd)
    }

    fun stopPlayback() = player.stop()

    // --- Saving ------------------------------------------------------------------------------

    fun defaultNameForSelection(): String = ClipNames.default(selStart)

    fun saveSelection(name: String) = save(selStart, selEnd, name)

    fun saveLast(ms: Long) {
        val now = System.currentTimeMillis()
        save(now - ms, now, ClipNames.default(now - ms))
    }

    private fun save(fromMs: Long, toMs: Long, name: String) {
        if (saving) return
        saving = true
        app.scope.launch {
            val message = try {
                val clip = app.exporter.saveToLibrary(fromMs, toMs, name)
                "Saved “${clip.name}” (${Fmt.duration(clip.durationMs)})"
            } catch (_: NothingRecordedException) {
                "Nothing was recorded in that time"
            } catch (e: Exception) {
                "Couldn't save: ${e.message}"
            }
            saving = false
            _messages.emit(message)
        }
    }

    override fun onCleared() {
        player.stop()
    }

    companion object {
        const val MIN_VIEW_MS = 10_000L
        const val DEFAULT_VIEW_MS = 2 * 60_000L
        const val DEFAULT_SELECTION_MS = 60_000L
        const val MIN_SELECTION_MS = 500L
        const val TAP_PLAY_MS = 5 * 60_000L
        const val FOLLOW_TOLERANCE_MS = 1_000L
        const val RECENT_TRASH = 2
    }
}
