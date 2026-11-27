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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.mudassir.memory.R
import com.mudassir.memory.data.SavedClips
import com.mudassir.memory.memoryApp
import com.mudassir.memory.service.RecorderService
import com.mudassir.memory.service.SaveMomentTileService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(contentPadding: PaddingValues, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val app = context.memoryApp
    var blockMinutes by remember { mutableIntStateOf(app.prefs.blockMinutes) }
    var showIcon by remember { mutableStateOf(app.prefs.showStatusIcon) }
    var unrestricted by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    var bufferBytes by remember { mutableLongStateOf(0L) }

    LifecycleResumeEffect(Unit) {
        unrestricted = isIgnoringBatteryOptimizations(context)
        onPauseOrDispose { }
    }
    LaunchedEffect(Unit) {
        while (true) {
            bufferBytes = withContext(Dispatchers.IO) { app.store.totalBytes() }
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
            "Audio is kept in clock-aligned blocks. Memory keeps the block being recorded plus the one before it, " +
                "so you can always go back at least $blockMinutes and at most ${blockMinutes * 2} minutes. " +
                "Older audio is deleted automatically (never while the app is open on screen).",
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
            "Temporary audio on this phone right now: ${Fmt.bytes(bufferBytes)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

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
