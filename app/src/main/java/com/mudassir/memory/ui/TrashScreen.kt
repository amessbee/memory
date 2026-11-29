package com.mudassir.memory.ui

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import com.mudassir.memory.audio.TrashBlock
import com.mudassir.memory.data.TrashPolicy
import com.mudassir.memory.memoryApp
import com.mudassir.memory.service.Notifications
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar

class TrashDay(val dayStartMs: Long, val blocks: List<TrashBlock>)

class TrashViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application.memoryApp

    /** Newest day first; newest block first within a day. */
    var days by mutableStateOf<List<TrashDay>>(emptyList())
        private set
    var trashBytes by mutableLongStateOf(0L)
        private set
    var audioMs by mutableLongStateOf(0L)
        private set
    var freeBytes by mutableLongStateOf(Long.MAX_VALUE)
        private set
    var loaded by mutableStateOf(false)
        private set
    var emptying by mutableStateOf(false)
        private set

    val limitBytes: Long get() = app.prefs.trashLimitBytes
    val needsAttention: Boolean get() = TrashPolicy.needsAttention(trashBytes, freeBytes, limitBytes)
    val lowOnSpace: Boolean get() = freeBytes < TrashPolicy.LOW_FREE_BYTES

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages

    /** Runs while the app is on screen; also drives the badge on the Trash tab. */
    suspend fun refreshLoop(): Nothing {
        while (true) {
            load()
            delay(10_000)
        }
    }

    suspend fun load() {
        val store = app.store
        val blockMs = app.prefs.blockMs
        val (blocks, sizes) = withContext(Dispatchers.IO) {
            // Total from the folder itself (same as the reminder), not just the blocks listed.
            TrashBlock.group(store.listTrash(), blockMs) to (store.trashBytes() to store.freeBytes())
        }
        val cal = Calendar.getInstance()
        days = blocks.groupBy { TimeFormatter.startOfDay(cal, it.startMs) }
            .map { (day, list) -> TrashDay(day, list.sortedByDescending { it.startMs }) }
            .sortedByDescending { it.dayStartMs }
        trashBytes = sizes.first
        audioMs = blocks.sumOf { it.audioMs }
        freeBytes = sizes.second
        loaded = true
    }

    fun deleteBlock(block: TrashBlock) {
        app.scope.launch {
            val freed = withContext(Dispatchers.IO) { app.store.deleteTrashBlock(block.startMs, app.prefs.blockMs) }
            load()
            _messages.emit("Deleted · ${Fmt.bytes(freed)} freed")
        }
    }

    fun emptyTrash() {
        if (emptying) return
        emptying = true
        app.scope.launch {
            val freed = withContext(Dispatchers.IO) { app.store.emptyTrash() }
            app.prefs.lastTrashReminderMs = 0L
            Notifications.cancelTrashReminder(app)
            emptying = false
            load()
            _messages.emit("Trash emptied · ${Fmt.bytes(freed)} freed")
        }
    }
}

@Composable
fun TrashScreen(
    vm: TrashViewModel,
    blockMinutes: Int,
    onOpenBlock: (TrashBlock) -> Unit,
    onEditBlock: (TrashBlock) -> Unit,
    contentPadding: PaddingValues,
) {
    val context = LocalContext.current
    val formatter = remember { TimeFormatter(context) }
    var confirmEmpty by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<TrashBlock?>(null) }
    val hours = Fmt.hours(vm.audioMs / 3_600_000.0)

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = contentPadding.calculateTopPadding() + 16.dp,
            bottom = contentPadding.calculateBottomPadding() + 16.dp,
        ),
    ) {
        item {
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (vm.trashBytes > 0) "${Fmt.bytes(vm.trashBytes)} · about $hours" else "The trash is empty",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Text(
                        "${Fmt.bytes(vm.freeBytes)} free on this phone",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (vm.needsAttention) {
                        Text(
                            if (vm.lowOnSpace) {
                                "Your phone is running low on space. Save anything you want to keep, then empty the trash."
                            } else {
                                "The trash is bigger than your ${Fmt.bytes(vm.limitBytes)} reminder limit (change it in Settings)."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Text(
                        "Audio older than the last $blockMinutes–${blockMinutes * 2} minutes moves here instead of being deleted. " +
                            "Tap a block to listen and save clips from it, or ✂ to edit it. Nothing here is deleted until you empty the trash.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Button(
                        onClick = { confirmEmpty = true },
                        enabled = vm.trashBytes > 0 && !vm.emptying,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    ) {
                        Icon(Icons.Filled.Delete, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text(if (vm.emptying) "Emptying…" else "Empty trash")
                    }
                }
            }
        }

        vm.days.forEach { day ->
            item(key = "day-${day.dayStartMs}") {
                Text(
                    formatter.relativeDay(day.dayStartMs),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 20.dp, bottom = 4.dp),
                )
            }
            items(day.blocks, key = { "block-${it.startMs}" }) { block ->
                ListItem(
                    headlineContent = {
                        Text("${formatter.time(block.startMs, false)} – ${formatter.time(block.endMs, false)}")
                    },
                    supportingContent = { Text("${Fmt.span(block.audioMs)} · ${Fmt.bytes(block.bytes)}") },
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { confirmDelete = block }) {
                                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete this block")
                            }
                            IconButton(onClick = { onEditBlock(block) }) {
                                Icon(Icons.Filled.ContentCut, contentDescription = "Edit this block")
                            }
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Open to clip")
                        }
                    },
                    modifier = Modifier.clickable { onOpenBlock(block) },
                )
            }
        }
    }

    confirmDelete?.let { block ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete this block?") },
            text = {
                Text(
                    "${formatter.relativeDay(block.startMs)}, ${formatter.time(block.startMs, false)}–${formatter.time(block.endMs, false)} " +
                        "(${Fmt.span(block.audioMs)}, ${Fmt.bytes(block.bytes)}) is deleted permanently. Clips you've saved from it aren't affected.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    vm.deleteBlock(block)
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }

    if (confirmEmpty) {
        AlertDialog(
            onDismissRequest = { confirmEmpty = false },
            title = { Text("Empty trash?") },
            text = {
                Text(
                    "This permanently deletes ${Fmt.bytes(vm.trashBytes)} (about $hours) of older audio. " +
                        "Clips you've saved aren't affected, and the last $blockMinutes–${blockMinutes * 2} minutes stay on the Record tab.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmEmpty = false
                    vm.emptyTrash()
                }) { Text("Empty trash", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmEmpty = false }) { Text("Cancel") } },
        )
    }
}
