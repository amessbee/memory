package com.mudassir.memory

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mudassir.memory.audio.RetentionHold
import com.mudassir.memory.service.RecorderService
import com.mudassir.memory.service.RecorderStatus
import com.mudassir.memory.data.ClipNames
import com.mudassir.memory.ui.ClipViewModel
import com.mudassir.memory.ui.EditTarget
import com.mudassir.memory.ui.EditorScreen
import com.mudassir.memory.ui.EditorViewModel
import com.mudassir.memory.ui.MemoryTheme
import com.mudassir.memory.ui.RecordScreen
import com.mudassir.memory.ui.SavedScreen
import com.mudassir.memory.ui.SavedViewModel
import com.mudassir.memory.ui.SettingsScreen
import com.mudassir.memory.ui.TrashScreen
import com.mudassir.memory.ui.TrashViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    /** Tab asked for by a notification tap ([EXTRA_OPEN_TAB]), consumed by the UI. */
    private val requestedTab = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Don't move blocks to the trash while someone is looking at them. But on opening, first tidy up
        // what should have moved while the app was open last time (or while recording was off), so the
        // Record tab shows just the current and previous block.
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                RetentionHold.acquire()
                val app = memoryApp
                app.scope.launch(Dispatchers.IO) {
                    // Skipped if an export is reading the files (it holds too).
                    app.store.cleanup(System.currentTimeMillis(), app.prefs.blockMs, ownHolds = 1)
                }
            }

            override fun onStop(owner: LifecycleOwner) = RetentionHold.release()
        })
        if (savedInstanceState == null) requestedTab.value = intent?.getStringExtra(EXTRA_OPEN_TAB)
        setContent { MemoryTheme { MemoryRoot(requestedTab) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_OPEN_TAB)?.let { requestedTab.value = it }
    }

    companion object {
        const val EXTRA_OPEN_TAB = "com.mudassir.memory.extra.OPEN_TAB"
        const val TAB_TRASH = "trash"
    }
}

private enum class Tab(val label: String, val icon: ImageVector) {
    Record("Record", Icons.Filled.GraphicEq),
    Saved("Saved", Icons.Filled.LibraryMusic),
    Trash("Trash", Icons.Filled.Delete),
    Settings("Settings", Icons.Filled.Settings),
}

private fun hasMicPermission(context: Context) =
    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MemoryRoot(requestedTab: MutableState<String?>) {
    val context = LocalContext.current
    val app = context.memoryApp
    val clipVm: ClipViewModel = viewModel()
    val savedVm: SavedViewModel = viewModel()
    val trashVm: TrashViewModel = viewModel()
    val editorVm: EditorViewModel = viewModel()
    val lifecycleOwner = LocalLifecycleOwner.current
    val status by RecorderStatus.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var tab by rememberSaveable { mutableIntStateOf(Tab.Record.ordinal) }
    var confirmStop by remember { mutableStateOf(false) }
    var blockMinutes by remember { mutableIntStateOf(app.prefs.blockMinutes) }

    LaunchedEffect(clipVm) { clipVm.messages.collect { snackbar.showSnackbar(it) } }
    LaunchedEffect(trashVm) { trashVm.messages.collect { snackbar.showSnackbar(it) } }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { trashVm.refreshLoop() }
    }
    LaunchedEffect(requestedTab.value) {
        if (requestedTab.value == MainActivity.TAB_TRASH) tab = Tab.Trash.ordinal
        requestedTab.value = null
    }

    fun startRecording() {
        app.prefs.wantRecording = true
        RecorderService.start(context)
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasMicPermission(context)) {
            startRecording()
        } else {
            scope.launch { snackbar.showSnackbar("Memory needs microphone access to record.") }
        }
    }

    val requestStart: () -> Unit = {
        val needed = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) startRecording() else permissionLauncher.launch(needed.toTypedArray())
    }

    // Opening the app resumes recording if it was on (e.g. after a reboot on Android 14+).
    LifecycleStartEffect(Unit) {
        blockMinutes = app.prefs.blockMinutes
        if (app.prefs.wantRecording && !RecorderStatus.state.value.running && hasMicPermission(context)) {
            RecorderService.start(context)
        }
        onStopOrDispose { }
    }

    if (editorVm.isOpen) {
        EditorScreen(editorVm)
        return
    }
    val openEditor: (EditTarget) -> Unit = { target ->
        clipVm.stopPlayback()
        editorVm.open(target)
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text(if (tab == Tab.Record.ordinal) "Memory" else Tab.entries[tab].label) }) },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t.ordinal,
                        onClick = {
                            tab = t.ordinal
                            blockMinutes = app.prefs.blockMinutes
                        },
                        icon = {
                            if (t == Tab.Trash && trashVm.needsAttention) {
                                BadgedBox(badge = { Badge() }) { Icon(t.icon, contentDescription = null) }
                            } else {
                                Icon(t.icon, contentDescription = null)
                            }
                        },
                        label = { Text(t.label) },
                    )
                }
            }
        },
    ) { padding ->
        when (Tab.entries[tab]) {
            Tab.Record -> RecordScreen(
                vm = clipVm,
                status = status,
                blockMinutes = blockMinutes,
                onStart = requestStart,
                onStop = { confirmStop = true },
                onOpenTrash = { tab = Tab.Trash.ordinal },
                onEdit = { from, to -> openEditor(EditTarget.Recording(from, to, ClipNames.default(from))) },
                contentPadding = padding,
            )
            Tab.Saved -> SavedScreen(savedVm, padding, onEdit = { openEditor(EditTarget.Saved(it)) })
            Tab.Trash -> TrashScreen(
                vm = trashVm,
                blockMinutes = blockMinutes,
                onOpenBlock = { block ->
                    clipVm.openTrashBlock(block.startMs, block.endMs)
                    tab = Tab.Record.ordinal
                },
                onEditBlock = { block -> openEditor(EditTarget.Recording(block.startMs, block.endMs, ClipNames.default(block.startMs))) },
                contentPadding = padding,
            )
            Tab.Settings -> SettingsScreen(padding, onMessage = { scope.launch { snackbar.showSnackbar(it) } })
        }
    }

    if (confirmStop) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text("Stop recording?") },
            text = { Text("Moments won't be caught until you start again. What's already recorded stays available to clip.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmStop = false
                    app.prefs.wantRecording = false
                    RecorderService.stop(context)
                }) { Text("Stop") }
            },
            dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("Keep recording") } },
        )
    }
}
