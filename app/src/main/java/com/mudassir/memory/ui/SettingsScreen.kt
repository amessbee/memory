package com.mudassir.memory.ui

import android.annotation.SuppressLint
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.mudassir.memory.R
import com.mudassir.memory.data.SavedClips
import com.mudassir.memory.data.TrashPolicy
import com.mudassir.memory.memoryApp
import com.mudassir.memory.data.BugReport
import com.mudassir.memory.ml.SpeakerLabels
import com.mudassir.memory.ml.SpeakerStatus
import com.mudassir.memory.ml.SpeakerTagger
import com.mudassir.memory.ml.VoiceMemory
import com.mudassir.memory.service.RecorderService
import com.mudassir.memory.service.SaveMomentTileService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(contentPadding: PaddingValues, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val app = context.memoryApp
    var blockMinutes by remember { mutableIntStateOf(app.prefs.blockMinutes) }
    var showIcon by remember { mutableStateOf(app.prefs.showStatusIcon) }
    var unrestricted by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    var bufferBytes by remember { mutableLongStateOf(0L) }
    var trashBytes by remember { mutableLongStateOf(0L) }
    var freeBytes by remember { mutableLongStateOf(0L) }
    var trashLimitMb by remember { mutableIntStateOf(app.prefs.trashLimitMb) }
    var speakerColors by remember { mutableStateOf(app.prefs.speakerColors) }
    var pauseOnBatterySaver by remember { mutableStateOf(app.prefs.pauseColorsOnBatterySaver) }
    var maxColors by remember { mutableIntStateOf(app.prefs.maxColors) }
    var voiceThreshold by remember { mutableFloatStateOf(app.prefs.voiceMatchThreshold) }
    val speakerStatus by SpeakerStatus.state.collectAsState()
    var confirmForget by remember { mutableStateOf(false) }
    var preparingReport by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LifecycleResumeEffect(Unit) {
        unrestricted = isIgnoringBatteryOptimizations(context)
        onPauseOrDispose { }
    }
    LaunchedEffect(Unit) {
        while (true) {
            withContext(Dispatchers.IO) {
                bufferBytes = app.store.bufferBytes()
                trashBytes = app.store.trashBytes()
                freeBytes = app.store.freeBytes()
            }
            delay(5_000)
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Section("How much to keep")
        Text(
            "Audio is kept in clock-aligned blocks. The block being recorded and the one before it are on the Record tab, " +
                "so you can always go back at least $blockMinutes and at most ${blockMinutes * 2} minutes there. " +
                "Older blocks move to the Trash tab, where you can still clip from them until you empty the trash.",
            style = MaterialTheme.typography.bodyMedium,
        )
        val options = listOf(15, 30, 60)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            options.forEachIndexed { index, minutes ->
                SegmentedButton(
                    selected = blockMinutes == minutes,
                    onClick = {
                        blockMinutes = minutes
                        app.prefs.blockMinutes = minutes
                        RecorderService.refreshNotification(context)
                    },
                    shape = SegmentedButtonDefaults.itemShape(index, options.size),
                ) { Text("$minutes min") }
            }
        }
        Text(
            "Recent audio: ${Fmt.bytes(bufferBytes)} · Trash: ${Fmt.bytes(trashBytes)} · Free on phone: ${Fmt.bytes(freeBytes)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        HorizontalDivider()
        Section("Trash reminder")
        Text(
            "Remind me to empty the trash when it's bigger than:",
            style = MaterialTheme.typography.bodyMedium,
        )
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            TrashPolicy.LIMIT_OPTIONS_MB.forEachIndexed { index, mb ->
                SegmentedButton(
                    selected = trashLimitMb == mb,
                    onClick = {
                        trashLimitMb = mb
                        app.prefs.trashLimitMb = mb
                        app.prefs.lastTrashReminderMs = 0L // remind again under the new limit
                    },
                    shape = SegmentedButtonDefaults.itemShape(index, TrashPolicy.LIMIT_OPTIONS_MB.size),
                ) { Text(if (mb < 1024) "$mb MB" else "${mb / 1024} GB") }
            }
        }
        Text(
            "About 1 GB is a day of audio. You get at most one reminder a day, and also one when the phone is low on space. " +
                "If the phone gets down to 1 GB free, Memory deletes the oldest trash first so the phone keeps working.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        HorizontalDivider()
        Section("Speaker colours")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Colour voices by who's speaking", style = MaterialTheme.typography.bodyLarge)
                Text(
                    "Finds speech among music and noise and gives each voice its own colour on the waveform. " +
                        "The speech models are built into the app and run on this phone only. Memory has no internet access. " +
                        "Uses a little more battery.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = speakerColors,
                onCheckedChange = {
                    speakerColors = it
                    app.prefs.speakerColors = it
                    RecorderService.refreshNotification(context)
                },
            )
        }
        if (speakerColors) {
            Text(
                when {
                    speakerStatus.pausedForBattery -> "Paused while Battery Saver is on. Recording carries on without colours."
                    speakerStatus.phase == SpeakerStatus.Phase.Loading -> "Loading the speech models…"
                    speakerStatus.phase == SpeakerStatus.Phase.Running ->
                        "Listening · ${speakerStatus.voices} ${if (speakerStatus.voices == 1) "voice" else "voices"} known" +
                            if (speakerStatus.msPerVoiceprint > 0) " · ${speakerStatus.msPerVoiceprint} ms per voiceprint" else ""
                    speakerStatus.phase == SpeakerStatus.Phase.Failed -> "Couldn't run the speech models: ${speakerStatus.error}"
                    else -> "Starts when recording is on"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (speakerStatus.phase == SpeakerStatus.Phase.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
            )
            Text("Colours at a time: $maxColors", style = MaterialTheme.typography.bodyMedium)
            Slider(
                value = maxColors.toFloat(),
                onValueChange = { maxColors = it.roundToInt() },
                onValueChangeFinished = { app.prefs.maxColors = maxColors },
                valueRange = 2f..SpeakerLabels.MAX_COLORS.toFloat(),
                steps = SpeakerLabels.MAX_COLORS - 3,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                SpeakerPalette.colors.take(maxColors).forEach { color ->
                    Box(
                        Modifier
                            .padding(end = 4.dp)
                            .size(14.dp)
                            .background(color, CircleShape),
                    )
                }
            }
            Text(
                "When more voices than that are around, the colour unused the longest is given to the new voice.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text("Telling voices apart", style = MaterialTheme.typography.bodyMedium)
            Slider(
                value = voiceThreshold,
                onValueChange = { voiceThreshold = (it * 20).roundToInt() / 20f },
                onValueChangeFinished = { app.prefs.voiceMatchThreshold = voiceThreshold },
                valueRange = SpeakerTagger.MIN_THRESHOLD..SpeakerTagger.MAX_THRESHOLD,
                steps = 3,
            )
            Row {
                Text("Fewer speakers", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                Text("More speakers", style = MaterialTheme.typography.labelSmall)
            }
            Text(
                "If one person keeps getting two colours, slide towards Fewer. If two people share a colour, slide towards More. " +
                    "Changes apply to new audio.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Pause while Battery Saver is on", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Saves a little battery. Recording carries on, just without colours.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = pauseOnBatterySaver,
                    onCheckedChange = {
                        pauseOnBatterySaver = it
                        app.prefs.pauseColorsOnBatterySaver = it
                        RecorderService.refreshNotification(context)
                    },
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Memory remembers voices so people keep their colour. Forget them to start afresh, e.g. after trying different settings.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { confirmForget = true }) { Text("Forget voices") }
            }
        }

        HorizontalDivider()
        Section("Notification")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Show icon in status bar", style = MaterialTheme.typography.bodyLarge)
                Text(
                    "When off, the notification is tucked away at the bottom of the shade. " +
                        "Android still shows its own green microphone dot while any app records.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = showIcon,
                onCheckedChange = {
                    showIcon = it
                    app.prefs.showStatusIcon = it
                    RecorderService.refreshNotification(context)
                },
            )
        }

        HorizontalDivider()
        Section("Keep it running")
        Text(
            "Some phones stop background apps to save battery. Allowing Memory to run unrestricted " +
                "keeps it from being stopped.",
            style = MaterialTheme.typography.bodyMedium,
        )
        if (unrestricted) {
            Text("✓ Battery optimisation is off for Memory", color = MaterialTheme.colorScheme.tertiary)
        } else {
            Button(onClick = { requestUnrestricted(context) }) { Text("Allow running in background") }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            HorizontalDivider()
            Section("One-tap save")
            Text(
                "Add a “Save moment” tile to Quick Settings: swipe down from the top of the screen and tap it " +
                    "to keep the last 2 minutes, without opening the app.",
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedButton(onClick = { requestTile(context, onMessage) }) { Text("Add Quick Settings tile") }
        }

        HorizontalDivider()
        Section("Where clips go")
        Text(
            "Saved clips are .m4a files in ${SavedClips.relativePath} on this phone. They stay there even if Memory is uninstalled, " +
                "and you can share them from the Saved tab.",
            style = MaterialTheme.typography.bodyMedium,
        )

        HorizontalDivider()
        Section("Something wrong?")
        Text(
            "Share a bug report: Memory's recent log and any crash, as a text file, through an app you choose " +
                "(email, chat, Drive…). It contains no audio.",
            style = MaterialTheme.typography.bodyMedium,
        )
        OutlinedButton(
            onClick = {
                preparingReport = true
                scope.launch {
                    val shared = runCatching { BugReport.share(context) }
                    preparingReport = false
                    shared.onFailure { onMessage("Couldn't make the report: ${it.message}") }
                }
            },
            enabled = !preparingReport,
        ) { Text(if (preparingReport) "Preparing…" else "Share a bug report") }
        Text(
            "Memory ${BugReport.versionName(context)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("Forget voices?") },
            text = { Text("New speech will get colours as if every voice were new. Colours already on the waveform stay as they are.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmForget = false
                    VoiceMemory.forget(context)
                    onMessage("Voices forgotten")
                }) { Text("Forget") }
            },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Section(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

@SuppressLint("BatteryLife") // Personal app; not distributed through Play.
private fun requestUnrestricted(context: Context) {
    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
    runCatching { context.startActivity(intent) }
        .onFailure { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun requestTile(context: Context, onMessage: (String) -> Unit) {
    val statusBar = context.getSystemService(StatusBarManager::class.java)
    statusBar.requestAddTileService(
        ComponentName(context, SaveMomentTileService::class.java),
        context.getString(R.string.tile_label),
        Icon.createWithResource(context, R.drawable.ic_stat_mic),
        context.mainExecutor,
    ) { result ->
        when (result) {
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> onMessage("Tile added to Quick Settings")
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> onMessage("The tile is already in Quick Settings")
            else -> Unit
        }
    }
}
