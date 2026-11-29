package com.mudassir.memory.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.TrendingDown
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Compress
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.Forward5
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Height
import androidx.compose.material.icons.filled.NoiseControlOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Replay5
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material.icons.filled.ZoomOut
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mudassir.memory.edit.Fade
import com.mudassir.memory.edit.Gain
import com.mudassir.memory.edit.Loudness
import com.mudassir.memory.edit.NoiseReduction
import com.mudassir.memory.edit.Normalize
import com.mudassir.memory.edit.Pitch
import com.mudassir.memory.edit.Silence
import com.mudassir.memory.edit.Speed
import java.util.Locale
import kotlin.math.roundToInt

private enum class EffectDialog { Volume, Loudness, Speed, Pitch, Noise }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(vm: EditorViewModel) {
    val snackbar = remember { SnackbarHostState() }
    var dialog by remember { mutableStateOf<EffectDialog?>(null) }
    var saving by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }

    LaunchedEffect(vm) { vm.messages.collect { snackbar.showSnackbar(it) } }

    val leave = {
        when {
            vm.busy != null -> vm.cancelBusy()
            vm.modified -> confirmDiscard = true
            else -> vm.close()
        }
    }
    BackHandler(onBack = leave)

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = leave) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Close editor") }
                },
                title = {
                    Column {
                        Text("Edit", style = MaterialTheme.typography.titleMedium)
                        Text(
                            vm.target?.title.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = vm::undo, enabled = vm.canUndo && vm.busy == null) {
                        Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Undo")
                    }
                    IconButton(onClick = vm::redo, enabled = vm.canRedo && vm.busy == null) {
                        Icon(Icons.AutoMirrored.Filled.Redo, contentDescription = "Redo")
                    }
                    TextButton(onClick = { saving = true }, enabled = !vm.doc.isEmpty && vm.busy == null) { Text("Save") }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (!vm.doc.isEmpty) EditorBody(vm, onDialog = { dialog = it })
            vm.busy?.let { BusyOverlay(it, onCancel = vm::cancelBusy) }
        }
    }

    when (dialog) {
        EffectDialog.Volume -> SliderDialog(
            title = "Volume",
            initial = 6f,
            range = -20f..20f,
            steps = 39,
            label = { db -> (if (db > 0) "+" else "") + "${db.roundToInt()} dB" },
            hint = "Louder or quieter. Peaks are kept from distorting.",
            onApply = { vm.apply("Volume", Gain(it.roundToInt().toDouble())) },
            onDismiss = { dialog = null },
        )
        EffectDialog.Speed -> SliderDialog(
            title = "Change speed",
            initial = 1.25f,
            range = 0.5f..2f,
            steps = 29,
            label = { "${String.format(Locale.US, "%.2f", it)}×" },
            hint = "Faster or slower, keeping voices at their pitch. The selection gets shorter or longer.",
            onApply = { vm.apply("Speed", Speed(((it * 20).roundToInt() / 20.0))) },
            onDismiss = { dialog = null },
        )
        EffectDialog.Pitch -> SliderDialog(
            title = "Change pitch",
            initial = 4f,
            range = -12f..12f,
            steps = 23,
            label = { st ->
                val n = st.roundToInt()
                if (n == 0) "unchanged" else (if (n > 0) "+" else "") + "$n semitone" + (if (kotlin.math.abs(n) == 1) "" else "s")
            },
            hint = "Higher or lower voices (+12 is an octave up), keeping the length.",
            onApply = { vm.apply("Pitch", Pitch(it.roundToInt().toDouble())) },
            onDismiss = { dialog = null },
        )
        EffectDialog.Loudness -> ChoiceDialog(
            title = "Even out loudness",
            hint = "Brings quiet speech up and keeps loud moments in check, so the whole clip is easy to hear.",
            choices = listOf("Gentle", "Strong"),
            onApply = { vm.apply("Loudness", Loudness(strong = it == 1)) },
            onDismiss = { dialog = null },
        )
        EffectDialog.Noise -> ChoiceDialog(
            title = "Reduce background noise",
            hint = "Lowers steady noise like hiss, hum, fans or traffic. It learns the noise from the quietest moments, " +
                "so it works best with some pauses in the selection.",
            choices = listOf("Light", "Medium", "Strong"),
            initial = 1,
            onApply = { vm.apply("Noise reduction", NoiseReduction(it)) },
            onDismiss = { dialog = null },
        )
        null -> Unit
    }

    if (saving) {
        SaveDialog(
            initialName = vm.defaultSaveName(),
            canReplace = vm.canReplace,
            onSave = { name, replace ->
                saving = false
                vm.save(name, replace)
            },
            onDismiss = { saving = false },
        )
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard changes?") },
            text = { Text("Your edits haven't been saved. The original stays as it was.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDiscard = false
                    vm.close()
                }) { Text("Discard", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep editing") } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditorBody(vm: EditorViewModel, onDialog: (EffectDialog) -> Unit) {
    val duration = vm.durationMs
    val playhead = vm.playheadMs
    val enabled = vm.busy == null
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OverviewStrip(
            data = vm.wave,
            from = 0,
            to = maxOf(duration, 1),
            viewStart = vm.viewStart,
            viewEnd = vm.viewEnd,
            selStart = vm.selStart,
            selEnd = vm.selEnd,
            blockMs = null,
            savedRanges = emptyList(),
            tickLabel = Fmt::clock,
            onSeek = vm::centerOn,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
        )
        DetailWaveform(
            data = vm.wave,
            viewStart = vm.viewStart,
            viewEnd = vm.viewEnd,
            selStart = vm.selStart,
            selEnd = vm.selEnd,
            playheadMs = playhead,
            savedRanges = emptyList(),
            tickLabel = { t, _ -> Fmt.clock(t) },
            clockTicks = false,
            onPan = vm::pan,
            onZoom = vm::zoom,
            onSelectionStart = vm::setSelectionStart,
            onSelectionEnd = vm::setSelectionEnd,
            onTap = vm::seek,
            modifier = Modifier
                .fillMaxWidth()
                .height(200.dp),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = vm::zoomOut) { Icon(Icons.Filled.ZoomOut, contentDescription = "Zoom out") }
            Text(
                "${Fmt.span(vm.viewEnd - vm.viewStart)} shown",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            IconButton(onClick = vm::zoomIn) { Icon(Icons.Filled.ZoomIn, contentDescription = "Zoom in") }
            Spacer(Modifier.weight(1f))
            Text(
                "${Fmt.preciseDuration(playhead)} / ${Fmt.preciseDuration(duration)}",
                style = MaterialTheme.typography.labelLarge,
            )
        }

        // Transport.
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { vm.skip(-5_000) }, enabled = enabled) { Icon(Icons.Filled.Replay5, contentDescription = "Back 5 seconds") }
            FilledIconButton(
                onClick = vm::togglePlay,
                enabled = enabled,
                modifier = Modifier.size(64.dp),
                colors = IconButtonDefaults.filledIconButtonColors(),
            ) {
                Icon(
                    if (vm.player.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = if (vm.player.playing) "Pause" else "Play",
                    modifier = Modifier.size(36.dp),
                )
            }
            IconButton(onClick = { vm.skip(5_000) }, enabled = enabled) { Icon(Icons.Filled.Forward5, contentDescription = "Forward 5 seconds") }
            ListeningSpeed(vm.player.speed, vm::setListeningSpeed)
        }

        // Selection.
        ElevatedCard(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (vm.selectsAll) "Whole clip selected" else "${Fmt.preciseDuration(vm.selectionMs)} selected",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        "${Fmt.preciseDuration(vm.selStart)} – ${Fmt.preciseDuration(vm.selEnd)} · drag the round handles",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = vm::playSelection, enabled = enabled) { Icon(Icons.Filled.PlayCircle, contentDescription = "Play selection") }
                IconButton(onClick = vm::selectAll, enabled = enabled) { Icon(Icons.Filled.SelectAll, contentDescription = "Select all") }
            }
        }

        Text("Cut and arrange", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Tool("Delete", Icons.Filled.ContentCut, enabled) { vm.delete() }
            Tool("Keep only this", Icons.Filled.Crop, enabled) { vm.keep() }
            Tool("Copy", Icons.Filled.ContentCopy, enabled) { vm.copy() }
            Tool("Paste at playhead", Icons.Filled.ContentPaste, enabled && vm.hasClipboard) { vm.paste() }
            Tool("Silence", Icons.AutoMirrored.Filled.VolumeOff, enabled) { vm.apply("Silence", Silence()) }
            Tool("Reverse", Icons.Filled.SwapHoriz, enabled) { vm.reverse() }
        }

        Text("Sound", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        Text(
            if (vm.selectsAll) "Applies to the whole clip. Select part of it to change just that." else "Applies to the selection.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Tool("Volume…", Icons.AutoMirrored.Filled.VolumeUp, enabled) { onDialog(EffectDialog.Volume) }
            Tool("Normalize", Icons.Filled.Height, enabled) { vm.apply("Normalize", Normalize()) }
            Tool("Even out loudness…", Icons.Filled.Compress, enabled) { onDialog(EffectDialog.Loudness) }
            Tool("Reduce noise…", Icons.Filled.NoiseControlOff, enabled) { onDialog(EffectDialog.Noise) }
            Tool("Fade in", Icons.AutoMirrored.Filled.TrendingUp, enabled) { vm.fade("Fade in", true, Fade(fadeIn = true)) }
            Tool("Fade out", Icons.AutoMirrored.Filled.TrendingDown, enabled) { vm.fade("Fade out", false, Fade(fadeIn = false)) }
            Tool("Speed…", Icons.Filled.Speed, enabled) { onDialog(EffectDialog.Speed) }
            Tool("Pitch…", Icons.Filled.GraphicEq, enabled) { onDialog(EffectDialog.Pitch) }
        }
        Text(
            "Nothing changes in the original until you save. Undo and redo are at the top.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun Tool(label: String, icon: ImageVector, enabled: Boolean, onClick: () -> Unit) {
    AssistChip(
        onClick = onClick,
        enabled = enabled,
        label = { Text(label) },
        leadingIcon = { Icon(icon, contentDescription = null, Modifier.size(18.dp)) },
    )
}

private val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

private fun speedLabel(speed: Float): String =
    (if (speed == speed.toInt().toFloat()) speed.toInt().toString() else speed.toString().trimEnd('0')) + "×"

/** Listening speed only: the audio itself is unchanged (that's the Speed effect). */
@Composable
private fun ListeningSpeed(speed: Float, onChange: (Float) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, contentPadding = PaddingValues(horizontal = 12.dp)) {
            Text(speedLabel(speed))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Text(
                "Listening speed",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            SPEEDS.forEach { s ->
                DropdownMenuItem(
                    text = { Text(speedLabel(s) + if (s == 1f) " (normal)" else "") },
                    onClick = {
                        onChange(s)
                        open = false
                    },
                )
            }
        }
    }
}

@Composable
private fun BusyOverlay(busy: EditorViewModel.Busy, onCancel: () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.35f))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
        contentAlignment = Alignment.Center,
    ) {
        ElevatedCard(Modifier.padding(32.dp)) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(busy.label.removeSuffix("…") + "…", style = MaterialTheme.typography.titleMedium)
                val progress = busy.progress
                if (progress == null) {
                    LinearProgressIndicator(Modifier.width(220.dp))
                } else {
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.width(220.dp))
                }
                TextButton(onClick = onCancel, modifier = Modifier.align(Alignment.End)) { Text("Cancel") }
            }
        }
    }
}

@Composable
private fun SliderDialog(
    title: String,
    initial: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    label: (Float) -> String,
    hint: String,
    onApply: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    var value by remember { mutableFloatStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label(value), style = MaterialTheme.typography.headlineSmall)
                Slider(value = value, onValueChange = { value = it }, valueRange = range, steps = steps)
                Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                onApply(value)
            }) { Text("Apply") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChoiceDialog(
    title: String,
    hint: String,
    choices: List<String>,
    initial: Int = 0,
    onApply: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var choice by remember { mutableIntStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(hint, style = MaterialTheme.typography.bodyMedium)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    choices.forEachIndexed { index, text ->
                        SegmentedButton(
                            selected = choice == index,
                            onClick = { choice = index },
                            shape = SegmentedButtonDefaults.itemShape(index, choices.size),
                        ) { Text(text) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                onApply(choice)
            }) { Text("Apply") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun SaveDialog(initialName: String, canReplace: Boolean, onSave: (String, Boolean) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    if (canReplace) "Save as a new clip, or replace the original with this version." else "Saved as a new clip in your Saved tab.",
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name of the new clip") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(onClick = { onSave(name.ifBlank { initialName }.trim(), false) }) { Text("Save as new") }
        },
        dismissButton = {
            Row {
                if (canReplace) TextButton(onClick = { onSave(name, true) }) { Text("Replace original") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}
