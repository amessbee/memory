package com.mudassir.memory.ui

import android.app.Application
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mudassir.memory.audio.WaveData
import com.mudassir.memory.data.SavedClip
import com.mudassir.memory.data.SavedClips
import com.mudassir.memory.edit.AudioCodec
import com.mudassir.memory.edit.AudioDoc
import com.mudassir.memory.edit.Effect
import com.mudassir.memory.edit.EditorPlayer
import com.mudassir.memory.edit.PcmSource
import com.mudassir.memory.edit.PcmWriter
import com.mudassir.memory.edit.Piece
import com.mudassir.memory.edit.Renderer
import com.mudassir.memory.edit.msToSamples
import com.mudassir.memory.edit.samplesToMs
import com.mudassir.memory.memoryApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/** What the editor was opened on. */
sealed interface EditTarget {
    val title: String

    data class Saved(val clip: SavedClip) : EditTarget {
        override val title: String get() = clip.name
    }

    /** A stretch of the recording (live buffer or trash), by wall-clock time. */
    data class Recording(val fromMs: Long, val toMs: Long, override val title: String) : EditTarget
}

/** The editor's document as a waveform, in ms from the start. */
private class DocWave(private val doc: AudioDoc) : WaveData {
    override fun peaks(fromMs: Long, toMs: Long, buckets: Int) = doc.peaks(msToSamples(fromMs), msToSamples(toMs), buckets)
    override fun labels(fromMs: Long, toMs: Long, buckets: Int) = ByteArray(buckets.coerceAtLeast(0))
    override fun gaps(fromMs: Long, toMs: Long) = emptyList<LongRange>()
}

/**
 * State of the audio editor. Positions shown to the user (view, selection, playhead) are ms from
 * the start of the edited audio; edits convert them to samples.
 */
class EditorViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application.memoryApp

    class Busy(val label: String, val progress: Float?)
    private class Snapshot(val doc: AudioDoc, val selStart: Long, val selEnd: Long)

    var target by mutableStateOf<EditTarget?>(null)
        private set
    val isOpen: Boolean get() = target != null

    var doc by mutableStateOf(AudioDoc.EMPTY)
        private set
    var wave: WaveData by mutableStateOf(DocWave(AudioDoc.EMPTY))
        private set
    var busy by mutableStateOf<Busy?>(null)
        private set
    var modified by mutableStateOf(false)
        private set

    var viewStart by mutableLongStateOf(0L)
        private set
    var viewEnd by mutableLongStateOf(0L)
        private set
    var selStart by mutableLongStateOf(0L)
        private set
    var selEnd by mutableLongStateOf(0L)
        private set
    private var stoppedAt by mutableLongStateOf(0L)

    private val undoStack = ArrayDeque<Snapshot>()
    private val redoStack = ArrayDeque<Snapshot>()
    private var history by mutableIntStateOf(0) // bumped so canUndo/canRedo recompose
    val canUndo: Boolean get() = history >= 0 && undoStack.isNotEmpty()
    val canRedo: Boolean get() = history >= 0 && redoStack.isNotEmpty()

    private var clipboard: List<Piece>? by mutableStateOf(null)
    val hasClipboard: Boolean get() = clipboard != null

    val player = EditorPlayer(viewModelScope)

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages

    private var session: File? = null
    private var sources = 0
    private var work: Job? = null
    private var cancelFlag: AtomicBoolean? = null

    val durationMs: Long get() = samplesToMs(doc.length)
    val selectionMs: Long get() = selEnd - selStart
    val selectsAll: Boolean get() = selStart <= 0 && selEnd >= durationMs

    /** Where play starts: the moving playhead while playing, else where it last stopped. */
    val playheadMs: Long get() = player.position?.let(::samplesToMs) ?: stoppedAt

    init {
        // Scratch files left by a session that didn't close (app killed).
        File(app.cacheDir, "editor").deleteRecursively()
    }

    // --- Opening and closing ----------------------------------------------------------------

    fun open(target: EditTarget) {
        close()
        this.target = target
        val dir = File(app.cacheDir, "editor/${System.nanoTime()}").apply { mkdirs() }
        session = dir
        launchWork("Opening…", onError = { close() }) { progress, cancelled ->
            val source = when (target) {
                is EditTarget.Saved -> AudioCodec.decode(app, target.clip.uri, File(dir, "clip.m4a"), ::newWriter, progress, cancelled)
                is EditTarget.Recording -> {
                    val tmp = File(dir, "range.m4a")
                    try {
                        app.exporter.writeM4a(target.fromMs, target.toMs, tmp)
                        AudioCodec.decode(tmp, ::newWriter, progress, cancelled)
                    } finally {
                        tmp.delete()
                    }
                }
            }
            withContext(Dispatchers.Main) {
                showDoc(AudioDoc(listOf(Piece(source, 0, source.length))))
                selectAll()
                setView(0, durationMs)
                stoppedAt = 0
                modified = false
            }
        }
    }

    fun close() {
        player.stop()
        cancelWork()
        target = null
        showDoc(AudioDoc.EMPTY)
        undoStack.clear()
        redoStack.clear()
        history++
        clipboard = null
        modified = false
        session?.deleteRecursively()
        session = null
    }

    private fun newWriter(): PcmWriter = PcmWriter(File(session ?: error("No editing session"), "source-${sources++}.pcm"))

    private fun showDoc(value: AudioDoc) {
        doc = value
        wave = DocWave(value)
    }

    // --- Long-running work (decoding, effects, saving) ------------------------------------------

    private fun launchWork(
        label: String,
        onError: () -> Unit = {},
        block: suspend (progress: (Float) -> Unit, cancelled: () -> Boolean) -> Unit,
    ) {
        if (busy != null) return
        player.stop()
        val flag = AtomicBoolean(false)
        cancelFlag = flag
        busy = Busy(label, null)
        work = viewModelScope.launch {
            try {
                withContext(Dispatchers.Default) {
                    var last = -1
                    block({ p ->
                        val percent = (p * 100).toInt()
                        if (percent != last && !flag.get()) {
                            last = percent
                            busy = Busy(label, p)
                        }
                    }, { flag.get() })
                }
            } catch (_: CancellationException) {
                // Cancelled by the user: nothing changed.
            } catch (e: Exception) {
                Log.w("Editor", "$label failed", e)
                if (!flag.get()) {
                    _messages.emit("$label failed: ${e.message ?: e.javaClass.simpleName}")
                    onError()
                }
            } finally {
                if (cancelFlag === flag) {
                    busy = null
                    cancelFlag = null
                }
            }
        }
    }

    private fun cancelWork() {
        cancelFlag?.set(true)
        cancelFlag = null
        work = null
        busy = null
    }

    /** The Cancel button while busy. Cancelling while opening closes the editor. */
    fun cancelBusy() {
        if (doc.isEmpty) close() else cancelWork()
    }

    // --- View ------------------------------------------------------------------------------

    private fun setView(start: Long, end: Long) {
        val total = durationMs
        val width = (end - start).coerceIn(min(MIN_VIEW_MS, max(total, 1)), max(total, 1))
        var s = start
        if (s + width > total) s = total - width
        if (s < 0) s = 0
        viewStart = s
        viewEnd = s + width
    }

    fun pan(deltaMs: Long) = setView(viewStart + deltaMs, viewEnd + deltaMs)

    fun zoom(factor: Float, anchorMs: Long) {
        if (factor <= 0f) return
        val width = viewEnd - viewStart
        val newWidth = (width / factor).toLong()
        val fraction = if (width > 0) (anchorMs - viewStart).toDouble() / width else 0.5
        val start = anchorMs - (newWidth * fraction).toLong()
        setView(start, start + newWidth)
    }

    private fun zoomAnchor(): Long = when {
        playheadMs in viewStart..viewEnd -> playheadMs
        selStart < viewEnd && selEnd > viewStart && !selectsAll -> (max(selStart, viewStart) + min(selEnd, viewEnd)) / 2
        else -> (viewStart + viewEnd) / 2
    }

    fun zoomIn() = zoom(2f, zoomAnchor())
    fun zoomOut() = zoom(0.5f, zoomAnchor())

    fun centerOn(ms: Long) {
        val half = (viewEnd - viewStart) / 2
        setView(ms - half, ms + half)
    }

    private fun clampView() = setView(viewStart, viewEnd)

    // --- Selection -------------------------------------------------------------------------

    fun setSelectionStart(ms: Long) {
        selStart = ms.coerceIn(0, max(0, selEnd - MIN_SELECTION_MS))
    }

    fun setSelectionEnd(ms: Long) {
        selEnd = ms.coerceIn(min(durationMs, selStart + MIN_SELECTION_MS), durationMs)
    }

    fun selectAll() {
        selStart = 0
        selEnd = durationMs
    }

    private fun select(fromSample: Long, toSample: Long) {
        selStart = samplesToMs(fromSample).coerceIn(0, durationMs)
        selEnd = samplesToMs(toSample).coerceIn(selStart, durationMs)
        if (selEnd - selStart < MIN_SELECTION_MS) selectAll()
    }

    private fun selectionSamples(): Pair<Long, Long> {
        val a = msToSamples(selStart).coerceIn(0, doc.length)
        val b = if (selEnd >= durationMs) doc.length else msToSamples(selEnd).coerceIn(a, doc.length)
        return a to b
    }

    // --- Playback --------------------------------------------------------------------------

    fun togglePlay() {
        if (player.playing) {
            stoppedAt = playheadMs
            player.stop()
        } else {
            val from = if (stoppedAt >= durationMs - 50) 0 else stoppedAt
            playFrom(from, durationMs)
        }
    }

    fun playSelection() = playFrom(selStart, selEnd)

    private fun playFrom(fromMs: Long, toMs: Long) {
        if (doc.isEmpty || busy != null) return
        stoppedAt = fromMs
        val to = if (toMs >= durationMs) doc.length else msToSamples(toMs)
        player.play(doc, msToSamples(fromMs), to) { end -> stoppedAt = samplesToMs(end) }
    }

    /** Tap on the waveform: move the playhead there (and keep playing from there if playing). */
    fun seek(ms: Long) {
        val to = ms.coerceIn(0, durationMs)
        if (player.playing) playFrom(to, durationMs) else stoppedAt = to
    }

    fun skip(deltaMs: Long) = seek(playheadMs + deltaMs)

    fun setListeningSpeed(speed: Float) = player.changeSpeed(speed)

    // --- Edits -----------------------------------------------------------------------------

    private fun commit(newDoc: AudioDoc, selFrom: Long, selTo: Long) {
        player.stop()
        undoStack.addLast(Snapshot(doc, selStart, selEnd))
        while (undoStack.size > MAX_UNDO) undoStack.removeFirst()
        redoStack.clear()
        history++
        showDoc(newDoc)
        select(selFrom, selTo)
        stoppedAt = stoppedAt.coerceIn(0, durationMs)
        clampView()
        modified = true
    }

    fun undo() = step(undoStack, redoStack)
    fun redo() = step(redoStack, undoStack)

    private fun step(from: ArrayDeque<Snapshot>, to: ArrayDeque<Snapshot>) {
        val snapshot = from.removeLastOrNull() ?: return
        player.stop()
        to.addLast(Snapshot(doc, selStart, selEnd))
        history++
        showDoc(snapshot.doc)
        selStart = snapshot.selStart.coerceIn(0, durationMs)
        selEnd = snapshot.selEnd.coerceIn(selStart, durationMs)
        stoppedAt = stoppedAt.coerceIn(0, durationMs)
        clampView()
        modified = true
    }

    /** Removes the selection. */
    fun delete() {
        val (a, b) = selectionSamples()
        if (a == 0L && b == doc.length) return message("That's everything. Select part of it, or use Keep to cut away the rest.")
        commit(doc.delete(a, b), 0, doc.length - (b - a))
        stoppedAt = samplesToMs(a)
    }

    /** Removes everything except the selection. */
    fun keep() {
        val (a, b) = selectionSamples()
        if (a == 0L && b == doc.length) return message("Select the part to keep first")
        commit(doc.keep(a, b), 0, b - a)
        stoppedAt = 0
    }

    fun copy() {
        val (a, b) = selectionSamples()
        clipboard = doc.slice(a, b)
        message("Copied ${Fmt.preciseDuration(samplesToMs(b - a))}")
    }

    /** Inserts what was copied at the playhead. */
    fun paste() {
        val pieces = clipboard ?: return
        val at = msToSamples(stoppedAt).coerceIn(0, doc.length)
        val length = pieces.sumOf { it.length }
        commit(doc.insert(at, pieces), at, at + length)
    }

    fun reverse() {
        val (a, b) = selectionSamples()
        renderSelection("Reverse", a, b) { source, writer, _, cancelled -> Renderer.reverse(source, a, b, writer, cancelled) }
    }

    /** Applies [effect] to the selection. */
    fun apply(label: String, effect: Effect) {
        val (a, b) = selectionSamples()
        renderSelection(label, a, b) { source, writer, progress, cancelled ->
            Renderer.render(source, a, b, effect, writer, progress, cancelled)
        }
    }

    /** Fades over the selection, or over the first/last 2 s when everything is selected. */
    fun fade(label: String, fadeIn: Boolean, effect: Effect) {
        var (a, b) = selectionSamples()
        if (a == 0L && b == doc.length) {
            val length = min(msToSamples(FADE_MS), doc.length / 4)
            if (fadeIn) b = length else a = doc.length - length
        }
        renderSelection(label, a, b) { source, writer, progress, cancelled ->
            Renderer.render(source, a, b, effect, writer, progress, cancelled)
        }
    }

    /** Renders [a, b) of the current document into a new source and puts it in place of [a, b). */
    private fun renderSelection(
        label: String,
        a: Long,
        b: Long,
        render: (AudioDoc, PcmWriter, (Float) -> Unit, () -> Boolean) -> Unit,
    ) {
        if (b <= a || busy != null) return
        val before = doc
        launchWork(label) { progress, cancelled ->
            val writer = newWriter()
            val source: PcmSource
            try {
                render(before, writer, progress, cancelled)
                source = writer.finish()
            } catch (e: Throwable) {
                writer.abandon()
                throw e
            }
            withContext(Dispatchers.Main) {
                if (doc !== before) return@withContext // closed or changed meanwhile
                commit(doc.replace(a, b, listOf(Piece(source, 0, source.length))), a, a + source.length)
            }
        }
    }

    // --- Saving ----------------------------------------------------------------------------

    val canReplace: Boolean get() = target is EditTarget.Saved

    fun defaultSaveName(): String = target?.title?.let { if (it.endsWith("(edited)")) it else "$it (edited)" } ?: "Edited moment"

    fun save(name: String, replace: Boolean) {
        val current = doc
        val original = (target as? EditTarget.Saved)?.clip
        launchWork("Saving") { progress, cancelled ->
            val tmp = File(session ?: return@launchWork, "save.m4a")
            try {
                val durationMs = AudioCodec.encodeM4a(current, tmp, progress, cancelled)
                val saved = if (replace && original != null) {
                    try {
                        SavedClips.replace(app, original, tmp, durationMs)
                    } catch (_: SecurityException) {
                        throw IllegalStateException("Android only lets Memory change clips it made itself. Save it as a new clip instead.")
                    }
                } else {
                    SavedClips.insert(app, tmp, name, durationMs)
                }
                withContext(Dispatchers.Main) {
                    if (target != null) {
                        target = EditTarget.Saved(saved)
                        modified = false
                    }
                    message(if (replace) "Replaced “${saved.name}”" else "Saved “${saved.name}” in your clips")
                }
            } finally {
                tmp.delete()
            }
        }
    }

    private fun message(text: String) {
        _messages.tryEmit(text)
    }

    override fun onCleared() = close()

    companion object {
        const val MIN_VIEW_MS = 500L
        const val MIN_SELECTION_MS = 100L
        const val FADE_MS = 2_000L
        const val MAX_UNDO = 100
    }
}
