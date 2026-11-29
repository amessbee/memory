package com.mudassir.memory.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material.icons.filled.ZoomOut
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.mudassir.memory.audio.SavedRanges
import com.mudassir.memory.service.RecorderStatus
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@Composable
fun RecordScreen(
    vm: ClipViewModel,
    status: RecorderStatus.State,
    blockMinutes: Int,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenTrash: () -> Unit,
    onEdit: (fromMs: Long, toMs: Long) -> Unit,
    contentPadding: PaddingValues,
) {
    val context = LocalContext.current
    val formatter = remember { TimeFormatter(context) }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { vm.refreshLoop() }
    }
    var showSaveDialog by remember { mutableStateOf(false) }
    val editing = vm.loaded && !vm.timeline.isEmpty

    Box(
        Modifier
            .fillMaxSize()
            .padding(contentPadding),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
                .padding(bottom = if (editing) SELECTION_BAR_HEIGHT else 0.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            StatusCard(
                status = status,
                blockMinutes = blockMinutes,
                formatter = formatter,
                saving = vm.saving,
                onStart = onStart,
                onStop = onStop,
                onQuickSave = { vm.saveLast(it) },
            )
            when {
                !vm.loaded -> Unit
                vm.timeline.isEmpty -> HowItWorks(blockMinutes)
                else -> ClipEditor(vm, formatter, onOpenTrash = onOpenTrash)
            }
        }
        if (editing) {
            SelectionBar(
                vm,
                formatter,
                onSave = { showSaveDialog = true },
                onEdit = { onEdit(vm.selStart, vm.selEnd) },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }

    if (showSaveDialog) {
        SaveClipDialog(
            initialName = vm.defaultNameForSelection(),
            durationMs = vm.selectionMs,
            onSave = {
                vm.saveSelection(it)
                showSaveDialog = false
            },
            onDismiss = { showSaveDialog = false },
        )
    }
}

@Composable
private fun StatusCard(
    status: RecorderStatus.State,
    blockMinutes: Int,
    formatter: TimeFormatter,
    saving: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onQuickSave: (Long) -> Unit,
) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RecordingDot(status.running && status.problem == null)
                Column(
                    Modifier
                        .weight(1f)
                        .padding(horizontal = 12.dp),
                ) {
                    Text(
                        if (status.running) "Recording" else "Not recording",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        when {
                            status.problem != null -> status.problem
                            status.running -> "Since ${formatter.time(status.sinceMs, false)} · older audio moves to the Trash tab"
                            else -> "Start once and leave it running in the background"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (status.problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (status.running) {
                    OutlinedButton(onClick = onStop) {
                        Icon(Icons.Filled.Stop, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Stop")
                    }
                } else {
                    Button(onClick = onStart) {
                        Icon(Icons.Filled.Mic, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Start")
                    }
                }
            }
            if (status.running) {
                // Sampled a few times a second and not animated: every redraw of this screen also redraws the
                // waveforms, so a meter animating at 60 fps kept the phone busy the whole time the app was open.
                var level by remember { mutableFloatStateOf(0f) }
                LaunchedEffect(Unit) {
                    while (true) {
                        level = (RecorderStatus.level.value * 20).roundToInt() / 20f
                        delay(250)
                    }
                }
                LinearProgressIndicator(
                    progress = { level },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 14.dp),
                )
                Text(
                    "Something funny just happened? Save the last…",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(top = 14.dp, bottom = 8.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(30 to "30 s", 60 to "1 min", 120 to "2 min", 300 to "5 min").forEach { (seconds, label) ->
                        FilledTonalButton(
                            onClick = { onQuickSave(seconds * 1000L) },
                            enabled = !saving,
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                            modifier = Modifier.weight(1f),
                        ) { Text(label) }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecordingDot(active: Boolean) {
    // Blinks in steps rather than a smooth pulse, which would redraw the screen 60 times a second.
    var dim by remember { mutableStateOf(false) }
    LaunchedEffect(active) {
        dim = false
        while (active) {
            delay(900)
            dim = !dim
        }
    }
    Box(
        Modifier
            .size(14.dp)
            .alpha(if (active && dim) 0.35f else 1f)
            .background(if (active) Color(0xFFE53935) else MaterialTheme.colorScheme.outline, CircleShape),
    )
}

@Composable
private fun HowItWorks(blockMinutes: Int) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("How it works", style = MaterialTheme.typography.titleMedium)
            Text(
                "Memory records quietly all the time. When something worth keeping happens, save it afterwards — " +
                    "from here, from the notification, or from the “Save moment” Quick Settings tile.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "The last $blockMinutes–${blockMinutes * 2} minutes are always here to clip. Older audio moves to the Trash tab, " +
                    "where you can still clip from it. Nothing is deleted until you empty the trash.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ClipEditor(vm: ClipViewModel, formatter: TimeFormatter, onOpenTrash: () -> Unit) {
    val savedRanges by SavedRanges.ranges.collectAsState()
    val timeline = vm.timeline
    val player = vm.player
    val archive = vm.archiveBlock

    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (archive == null) {
                Text("Find & clip", style = MaterialTheme.typography.titleMedium)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Older audio from the trash", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "${formatter.relativeDay(archive.first)}, " +
                                "${formatter.time(archive.first, false)}–${formatter.time(archive.last, false)}",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    TextButton(onClick = { vm.backToNow() }) {
                        Text("Back to now")
                        Icon(Icons.Filled.SkipNext, contentDescription = null)
                    }
                }
            }
            Text(
                "Tap the waveform to listen. Drag the round handles to choose what to keep.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (archive == null) {
                    AssistChip(onClick = { vm.selectLast(60_000) }, label = { Text("Last 1 min") })
                    AssistChip(onClick = { vm.selectLast(5 * 60_000) }, label = { Text("Last 5 min") })
                }
                vm.blocks().asReversed().forEach { block ->
                    val end = if (block.isCurrent) "now" else formatter.time(block.endMs, false)
                    AssistChip(
                        onClick = { vm.selectRange(block.startMs, block.endMs) },
                        label = { Text("${formatter.time(block.startMs, false)}–$end") },
                    )
                }
                if (archive == null) {
                    vm.recentTrash.forEach { block ->
                        AssistChip(
                            onClick = { vm.openTrashBlock(block.startMs, block.endMs) },
                            label = { Text("${formatter.time(block.startMs, false)}–${formatter.time(block.endMs, false)}") },
                            leadingIcon = { Icon(Icons.Filled.History, contentDescription = "From the trash", Modifier.size(18.dp)) },
                        )
                    }
                    if (vm.recentTrash.isNotEmpty()) {
                        AssistChip(onClick = onOpenTrash, label = { Text("Older…") })
                    }
                }
            }

            OverviewStrip(
                data = timeline,
                from = timeline.startMs,
                to = maxOf(timeline.endMs, timeline.startMs + 60_000),
                viewStart = vm.viewStart,
                viewEnd = vm.viewEnd,
                selStart = vm.selStart,
                selEnd = vm.selEnd,
                blockMs = vm.blockMs,
                savedRanges = savedRanges,
                tickLabel = { formatter.tick(it, false) },
                onSeek = { vm.centerOn(it) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
            )

            DetailWaveform(
                data = timeline,
                viewStart = vm.viewStart,
                viewEnd = vm.viewEnd,
                selStart = vm.selStart,
                selEnd = vm.selEnd,
                playheadMs = player.positionMs,
                savedRanges = savedRanges,
                tickLabel = formatter::tick,
                clockTicks = true,
                onPan = { vm.pan(it) },
                onZoom = { factor, anchor -> vm.zoom(factor, anchor) },
                onSelectionStart = { vm.setSelectionStart(it) },
                onSelectionEnd = { vm.setSelectionEnd(it) },
                onTap = { vm.playFrom(it) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(190.dp),
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { vm.zoomOut() }) { Icon(Icons.Filled.ZoomOut, contentDescription = "Zoom out") }
                Text(
                    "${Fmt.span(vm.viewEnd - vm.viewStart)} shown",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                IconButton(onClick = { vm.zoomIn() }) { Icon(Icons.Filled.ZoomIn, contentDescription = "Zoom in") }
                Spacer(Modifier.weight(1f))
                if (!vm.followLive && archive == null) {
                    TextButton(onClick = { vm.jumpToNow() }) {
                        Text("Now")
                        Icon(Icons.Filled.SkipNext, contentDescription = null)
                    }
                }
            }

            EdgeRow(
                label = "Start",
                time = formatter.time(vm.selStart),
                canMark = player.positionMs != null,
                onMinus = { vm.nudgeStart(-1_000) },
                onPlus = { vm.nudgeStart(1_000) },
                onMark = { vm.startAtPlayhead() },
            )
            EdgeRow(
                label = "End",
                time = formatter.time(vm.selEnd),
                canMark = player.positionMs != null,
                onMinus = { vm.nudgeEnd(-1_000) },
                onPlus = { vm.nudgeEnd(1_000) },
                onMark = { vm.endAtPlayhead() },
            )
        }
    }
}

private val SELECTION_BAR_HEIGHT = 76.dp

/** Always on screen while there's audio to clip, so Play and Save never scroll out of reach. */
@Composable
private fun SelectionBar(
    vm: ClipViewModel,
    formatter: TimeFormatter,
    onSave: () -> Unit,
    onEdit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val player = vm.player
    Surface(
        modifier = modifier.fillMaxWidth(),
        tonalElevation = 3.dp,
        shadowElevation = 8.dp,
    ) {
        Row(
            Modifier
                .height(SELECTION_BAR_HEIGHT)
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("${Fmt.duration(vm.selectionMs)} selected", style = MaterialTheme.typography.titleSmall)
                Text(
                    "${formatter.tick(vm.selStart, true)}–${formatter.tick(vm.selEnd, true)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            IconButton(onClick = onEdit, enabled = vm.selectionMs >= ClipViewModel.MIN_SELECTION_MS) {
                Icon(Icons.Filled.Tune, contentDescription = "Edit the selection")
            }
            FilledTonalButton(onClick = { vm.togglePlaySelection() }, contentPadding = PaddingValues(horizontal = 14.dp)) {
                Icon(if (player.active) Icons.Filled.Stop else Icons.Filled.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(4.dp))
                Text(if (player.active) "Stop" else "Play")
            }
            Button(
                onClick = onSave,
                enabled = !vm.saving && vm.selectionMs >= ClipViewModel.MIN_SELECTION_MS,
                contentPadding = PaddingValues(horizontal = 14.dp),
            ) {
                Icon(Icons.Filled.ContentCut, contentDescription = null)
                Spacer(Modifier.width(4.dp))
                Text(if (vm.saving) "Saving…" else "Save")
            }
        }
    }
}

@Composable
private fun EdgeRow(
    label: String,
    time: String,
    canMark: Boolean,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
    onMark: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(time, style = MaterialTheme.typography.bodyLarge)
        }
        TextButton(onClick = onMinus, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("−1 s") }
        TextButton(onClick = onPlus, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("+1 s") }
        TextButton(onClick = onMark, enabled = canMark, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Here") }
    }
}

@Composable
private fun SaveClipDialog(
    initialName: String,
    durationMs: Long,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save clip") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("${Fmt.duration(durationMs)} will be kept permanently in your phone's Recordings.")
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(name.ifBlank { initialName }) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
