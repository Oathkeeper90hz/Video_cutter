package com.raju.videocutter

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

private enum class Screen {
    SETUP,
    EDITOR,
    PROCESSING
}

class MainActivity : ComponentActivity() {
    private var openProgressOnLaunch = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openProgressOnLaunch.value = intent?.getBooleanExtra(ProcessingService.EXTRA_OPEN_PROGRESS, false) == true

        setContent {
            val colors = darkColorScheme(
                primary = Color(0xFF38BDF8),
                secondary = Color(0xFFFF6B35),
                background = Color(0xFF0B1120),
                surface = Color(0xFF111827),
                surfaceVariant = Color(0xFF1E293B)
            )
            MaterialTheme(colorScheme = colors) {
                Surface(Modifier.fillMaxSize(), color = colors.background) {
                    Box(Modifier.safeDrawingPadding()) {
                        VideoCutterApp(
                            openProgressSignal = openProgressOnLaunch.value,
                            onConsumedProgressSignal = { openProgressOnLaunch.value = false }
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(ProcessingService.EXTRA_OPEN_PROGRESS, false)) {
            openProgressOnLaunch.value = true
        }
    }
}

private fun hasStorageAccess(context: Context): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }

private fun isBatteryOptimizedIgnored(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

@SuppressLint("BatteryLife")
private fun requestIgnoreBatteryOptimizations(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        )
    }.onFailure {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}

private fun startProcessingService(context: Context) {
    val intent = Intent(context, ProcessingService::class.java).apply {
        action = ProcessingService.ACTION_START
    }
    context.startForegroundService(intent)
}

private fun pauseProcessingService(context: Context) {
    val intent = Intent(context, ProcessingService::class.java).apply {
        action = ProcessingService.ACTION_PAUSE
    }
    context.startService(intent)
}

@Composable
private fun VideoCutterApp(
    openProgressSignal: Boolean,
    onConsumedProgressSignal: () -> Unit
) {
    val context = LocalContext.current
    var storageGranted by remember { mutableStateOf(hasStorageAccess(context)) }
    var batteryExempt by remember { mutableStateOf(isBatteryOptimizedIgnored(context)) }
    var folders by remember { mutableStateOf(QueueStore.loadFolders(context)) }
    var screen by rememberSaveable { mutableStateOf(Screen.SETUP) }
    var promptedPending by rememberSaveable { mutableStateOf(false) }
    var showResumeDialog by remember { mutableStateOf(false) }
    var pendingDialogInfo by remember { mutableStateOf(Triple(0, 0, 0)) }

    val procState by ProcessingStateHolder.state.collectAsState()

    val legacyStorageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { storageGranted = it }

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        storageGranted = hasStorageAccess(context)
        batteryExempt = isBatteryOptimizedIgnored(context)
    }

    LaunchedEffect(openProgressSignal) {
        if (openProgressSignal) {
            screen = Screen.PROCESSING
            onConsumedProgressSignal()
        }
    }

    // On app launch: if unfinished jobs exist in persistent queue, prompt user to continue
    LaunchedEffect(storageGranted) {
        if (storageGranted && !promptedPending) {
            promptedPending = true
            val counts = QueueStore.counts(context)
            if (procState.running) {
                screen = Screen.PROCESSING
            } else if (counts.first > 0) {
                pendingDialogInfo = counts
                showResumeDialog = true
            }
        }
    }

    if (!storageGranted) {
        PermissionGateScreen(
            onGrantStorage = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:${context.packageName}")
                            )
                        )
                    }.onFailure {
                        context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                } else {
                    legacyStorageLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            }
        )
        return
    }

    when (screen) {
        Screen.SETUP -> SetupScreen(
            folders = folders,
            batteryExempt = batteryExempt,
            onFoldersChanged = { updated ->
                folders = updated
                QueueStore.saveFolders(context, updated)
            },
            onRequestBattery = { requestIgnoreBatteryOptimizations(context) },
            onStartReview = { screen = Screen.EDITOR },
            onOpenProcessing = { screen = Screen.PROCESSING },
            onStartPendingNow = {
                startProcessingService(context)
                screen = Screen.PROCESSING
            }
        )

        Screen.EDITOR -> EditorScreen(
            folders = folders,
            onBack = { screen = Screen.SETUP },
            onStartProcessing = {
                startProcessingService(context)
                screen = Screen.PROCESSING
            }
        )

        Screen.PROCESSING -> ProcessingScreen(
            onBackToSetup = { screen = Screen.SETUP },
            onBackToReview = { screen = Screen.EDITOR }
        )
    }

    if (showResumeDialog) {
        val (pendingCount, doneCount, _) = pendingDialogInfo
        AlertDialog(
            onDismissRequest = { showResumeDialog = false },
            title = { Text("Unfinished Videos Found") },
            text = {
                Text(
                    "$pendingCount video(s) are still pending in your saved queue" +
                        (if (doneCount > 0) " ($doneCount already completed)." else ".") +
                        "\n\nDo you want to continue processing now?"
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showResumeDialog = false
                        startProcessingService(context)
                        screen = Screen.PROCESSING
                    }
                ) { Text("Yes, Continue") }
            },
            dismissButton = {
                TextButton(onClick = { showResumeDialog = false }) {
                    Text("No, Later")
                }
            }
        )
    }
}

@Composable
private fun PermissionGateScreen(onGrantStorage: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("Video_cutter", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text(
            "Allow All Files Access so Video_cutter can read videos, write compressed outputs, and move deleted videos across internal storage and SD card.",
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyMedium
        )
        Spacer(Modifier.height(20.dp))
        Button(onClick = onGrantStorage) {
            Text("Grant Storage Permission")
        }
    }
}

@Composable
private fun SetupScreen(
    folders: FolderConfig,
    batteryExempt: Boolean,
    onFoldersChanged: (FolderConfig) -> Unit,
    onRequestBattery: () -> Unit,
    onStartReview: () -> Unit,
    onOpenProcessing: () -> Unit,
    onStartPendingNow: () -> Unit
) {
    val context = LocalContext.current
    val procState by ProcessingStateHolder.state.collectAsState()
    var pickingTarget by remember { mutableStateOf<String?>(null) }
    var counts by remember { mutableStateOf(QueueStore.counts(context)) }
    var validationMsg by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        counts = QueueStore.counts(context)
    }
    LaunchedEffect(procState.completedCount, procState.pendingCount) {
        counts = QueueStore.counts(context)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column {
            Text("Video_cutter", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text(
                "Largest-first cut & <1250 kbps compressor",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF94A3B8)
            )
        }

        Card(
            colors = CardDefaults.cardColors(
                containerColor = if (batteryExempt) Color(0xFF0F2922) else Color(0xFF2B1E12)
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        if (batteryExempt) "Screen-Off Background: Ready" else "Allow Screen-Off Background Work",
                        fontWeight = FontWeight.SemiBold,
                        color = if (batteryExempt) Color(0xFF4ADE80) else Color(0xFFFBBF24)
                    )
                    Text(
                        if (batteryExempt) "Battery optimization disabled for Video_cutter."
                        else "Disable battery optimization so processing keeps running when screen is locked.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFCBD5E1)
                    )
                }
                if (!batteryExempt) {
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = onRequestBattery) { Text("Allow") }
                }
            }
        }

        FolderRowCard(
            label = "Input Folder",
            path = folders.inputDir,
            onPathChange = { onFoldersChanged(folders.copy(inputDir = it)) },
            onBrowse = { pickingTarget = "input" }
        )

        FolderRowCard(
            label = "Output Folder (Processed Videos)",
            path = folders.outputDir,
            onPathChange = { onFoldersChanged(folders.copy(outputDir = it)) },
            onBrowse = { pickingTarget = "output" }
        )

        FolderRowCard(
            label = "DLT Folder (Moved Deletions)",
            path = folders.dltDir,
            onPathChange = { onFoldersChanged(folders.copy(dltDir = it)) },
            onBrowse = { pickingTarget = "dlt" }
        )

        validationMsg?.let { msg ->
            Text(msg, color = Color(0xFFF87171), style = MaterialTheme.typography.bodySmall)
        }

        Button(
            onClick = {
                val inDir = File(folders.inputDir.trim())
                val outDir = File(folders.outputDir.trim())
                val dltDir = File(folders.dltDir.trim())
                when {
                    !inDir.isDirectory -> validationMsg = "Input folder does not exist."
                    inDir.absolutePath == outDir.absolutePath -> validationMsg = "Output folder must be different from Input folder."
                    inDir.absolutePath == dltDir.absolutePath -> validationMsg = "DLT folder must be different from Input folder."
                    else -> {
                        validationMsg = null
                        outDir.mkdirs()
                        dltDir.mkdirs()
                        onStartReview()
                    }
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
        ) {
            Text("Start Reviewing Videos", fontWeight = FontWeight.Bold, fontSize = 15.sp)
        }

        if (counts.first > 0 || counts.second > 0 || procState.running) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "Saved Queue: ${counts.first} pending • ${counts.second} done",
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (procState.running) {
                            Button(
                                onClick = onOpenProcessing,
                                modifier = Modifier.weight(1f)
                            ) { Text("View Progress (${procState.currentPercent}%)") }
                        } else if (counts.first > 0) {
                            Button(
                                onClick = onStartPendingNow,
                                modifier = Modifier.weight(1f)
                            ) { Text("Start Processing (${counts.first})") }
                        }
                        if (!procState.running) {
                            OutlinedButton(onClick = { confirmClear = true }) {
                                Text("Clear")
                            }
                        }
                    }
                }
            }
        }
    }

    pickingTarget?.let { target ->
        val (title, start) = when (target) {
            "input" -> "Select Input Folder" to folders.inputDir
            "output" -> "Select Output Folder" to folders.outputDir
            else -> "Select DLT Folder" to folders.dltDir
        }
        FolderPickerDialog(
            title = title,
            initialPath = start,
            onPick = { picked ->
                val updated = when (target) {
                    "input" -> folders.copy(inputDir = picked)
                    "output" -> folders.copy(outputDir = picked)
                    else -> folders.copy(dltDir = picked)
                }
                onFoldersChanged(updated)
                pickingTarget = null
            },
            onDismiss = { pickingTarget = null }
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear Saved Queue?") },
            text = { Text("This clears the saved job list. No video files on your phone will be deleted.") },
            confirmButton = {
                Button(onClick = {
                    QueueStore.clearAll(context)
                    counts = QueueStore.counts(context)
                    confirmClear = false
                }) { Text("Clear") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun FolderRowCard(
    label: String,
    path: String,
    onPathChange: (String) -> Unit,
    onBrowse: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = Color(0xFF94A3B8))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = path,
                onValueChange = onPathChange,
                modifier = Modifier.weight(1f),
                singleLine = true,
                textStyle = TextStyle(fontSize = 13.sp)
            )
            OutlinedButton(onClick = onBrowse) {
                Text("Browse")
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EditorScreen(
    folders: FolderConfig,
    onBack: () -> Unit,
    onStartProcessing: () -> Unit
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    var videos by remember { mutableStateOf<List<File>>(emptyList()) }
    var currentIndex by remember { mutableIntStateOf(0) }
    var loadingList by remember { mutableStateOf(true) }
    var currentMeta by remember { mutableStateOf<VideoMeta?>(null) }
    var busyAction by remember { mutableStateOf(false) }

    var pendingCount by remember { mutableIntStateOf(QueueStore.counts(context).first) }
    var lockedMode by remember { mutableStateOf(QueueStore.getLockedMode(context)) }
    var selectedMode by remember { mutableStateOf(lockedMode ?: ProcessMode.CUT_COMPRESS) }

    // Time boxes HH MM SS for Start and End
    var sh by remember { mutableStateOf("00") }
    var sm by remember { mutableStateOf("00") }
    var ss by remember { mutableStateOf("00") }
    var eh by remember { mutableStateOf("00") }
    var em by remember { mutableStateOf("00") }
    var es by remember { mutableStateOf("00") }

    var startSliderSec by remember { mutableFloatStateOf(0f) }
    var endSliderSec by remember { mutableFloatStateOf(1f) }
    var swipeLabel by remember { mutableStateOf<String?>(null) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var invalidBanner by remember { mutableStateOf<String?>(null) }

    val focusRequesters = remember { List(6) { FocusRequester() } }

    // Single reusable ExoPlayer instance for smooth 4GB RAM performance
    val player = remember {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = ExoPlayer.REPEAT_MODE_ONE
        }
    }

    // Fallback duration sync for .ts / .mkv files if MediaMetadataRetriever returned 0
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    val m = currentMeta
                    val d = player.duration
                    if (m != null && m.durationMs <= 0L && d > 0L) {
                        val updated = m.copy(
                            durationMs = d,
                            bitrateBps = if (m.bitrateBps <= 0L) (m.sizeBytes * 8000L) / d else m.bitrateBps
                        )
                        currentMeta = updated
                        val durSec = updated.durationSec
                        val (eh0, em0, es0) = splitHhMmSs(durSec)
                        eh = eh0; em = em0; es = es0
                        endSliderSec = durSec.toFloat()
                    }
                }
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    BackHandler {
        player.pause()
        onBack()
    }

    // Scan input folder sorted largest-to-smallest
    LaunchedEffect(folders.inputDir) {
        loadingList = true
        videos = withContext(Dispatchers.IO) {
            QueueStore.listReviewVideosLargestFirst(context, File(folders.inputDir))
        }
        currentIndex = 0
        pendingCount = QueueStore.counts(context).first
        loadingList = false
    }

    val currentFile = videos.getOrNull(currentIndex)

    LaunchedEffect(currentFile?.absolutePath) {
        invalidBanner = null
        statusBanner = null
        if (currentFile == null) {
            player.stop()
            player.clearMediaItems()
            currentMeta = null
            return@LaunchedEffect
        }
        val meta = withContext(Dispatchers.IO) { QueueStore.readVideoMeta(currentFile) }
        currentMeta = meta

        val durSec = meta.durationSec
        val (eh0, em0, es0) = splitHhMmSs(durSec)
        sh = "00"; sm = "00"; ss = "00"
        eh = eh0; em = em0; es = es0
        startSliderSec = 0f
        endSliderSec = durSec.toFloat()

        selectedMode = lockedMode ?: ProcessMode.CUT_COMPRESS

        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(currentFile)))
        player.prepare()
        player.playWhenReady = true
    }

    fun validateCurrentTimes(): Pair<Long, Long>? {
        val meta = currentMeta ?: return null
        val maxSec = meta.durationSec
        val sSec = parseHhMmSsStrict(sh, sm, ss)
        val eSec = parseHhMmSsStrict(eh, em, es)
        if (sSec == null || eSec == null) {
            invalidBanner = "Invalid input: enter valid HH:MM:SS (MM and SS must be 00–59)"
            return null
        }
        if (sSec > maxSec || eSec > maxSec) {
            invalidBanner = "Invalid input: time exceeds video duration (${formatClock(maxSec)})"
            return null
        }
        if (sSec >= eSec) {
            invalidBanner = "Invalid input: Start time must be less than End time"
            return null
        }
        invalidBanner = null
        return sSec to eSec
    }

    fun applyStartSeconds(sec: Long, seekPlayer: Boolean) {
        val maxSec = currentMeta?.durationSec ?: 1L
        val clamped = sec.coerceIn(0L, maxSec)
        val (h, m, s) = splitHhMmSs(clamped)
        sh = h; sm = m; ss = s
        startSliderSec = clamped.toFloat()
        if (seekPlayer) player.seekTo(clamped * 1000L)
        validateCurrentTimes()
    }

    fun applyEndSeconds(sec: Long, seekPlayer: Boolean) {
        val maxSec = currentMeta?.durationSec ?: 1L
        val clamped = sec.coerceIn(0L, maxSec)
        val (h, m, s) = splitHhMmSs(clamped)
        eh = h; em = m; es = s
        endSliderSec = clamped.toFloat()
        if (seekPlayer) player.seekTo(clamped * 1000L)
        validateCurrentTimes()
    }

    fun syncFromBoxes(isStart: Boolean) {
        val meta = currentMeta ?: return
        val maxSec = meta.durationSec
        val parsed = if (isStart) parseHhMmSsStrict(sh, sm, ss) else parseHhMmSsStrict(eh, em, es)
        if (parsed != null && parsed <= maxSec) {
            if (isStart) startSliderSec = parsed.toFloat() else endSliderSec = parsed.toFloat()
            player.seekTo(parsed * 1000L)
        }
        validateCurrentTimes()
    }

    fun toggleLock(mode: ProcessMode) {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        if (lockedMode == mode) {
            lockedMode = null
            QueueStore.setLockedMode(context, null)
            statusBanner = "Unlocked mode"
        } else {
            lockedMode = mode
            selectedMode = mode
            QueueStore.setLockedMode(context, mode)
            statusBanner = "Locked: ${mode.label} for next videos"
        }
    }

    if (loadingList) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator()
                Spacer(Modifier.height(12.dp))
                Text("Scanning videos largest-to-smallest...")
            }
        }
        return
    }

    if (currentFile == null || currentMeta == null) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                if (videos.isEmpty()) "No unqueued videos found in Input folder."
                else "All ${videos.size} videos reviewed!",
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "$pendingCount video(s) queued and ready to process.",
                color = Color(0xFF94A3B8)
            )
            Spacer(Modifier.height(20.dp))
            if (pendingCount > 0) {
                Button(
                    onClick = {
                        player.pause()
                        onStartProcessing()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                ) {
                    Text("Start Bulk Processing ($pendingCount)", fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(12.dp))
            }
            OutlinedButton(
                onClick = onBack,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Back to Setup")
            }
        }
        return
    }

    val meta = currentMeta!!
    val maxSec = meta.durationSec.coerceAtLeast(1L)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Top Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            OutlinedButton(
                onClick = {
                    player.pause()
                    onBack()
                },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) { Text("Back") }

            Text(
                "${currentIndex + 1} / ${videos.size}",
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )

            Button(
                onClick = {
                    player.pause()
                    onStartProcessing()
                },
                enabled = pendingCount > 0,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Text("Start ($pendingCount)", fontWeight = FontWeight.Bold)
            }
        }

        // Metadata strip
        Text(
            "${meta.file.name}  |  ${meta.sizeLabel}  |  ${meta.bitrateKbps} kbps  |  ${meta.resolutionLabel}  |  ${formatClock(maxSec)}",
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFFCBD5E1),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )

        // Video Player with Swipe-to-Seek
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(225.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color.Black)
        ) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        this.player = player
                        useController = true
                        enableSwipeSeek(player) { label -> swipeLabel = label }
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
            swipeLabel?.let { lbl ->
                Surface(
                    color = Color(0xCC000000),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(8.dp)
                ) {
                    Text(
                        lbl,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }
            }
        }

        // Quick Seek Buttons (-10s, -5s, +5s, +10s)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(-10L to "⏪ 10s", -5L to "◀ 5s", 5L to "▶ 5s", 10L to "⏩ 10s").forEach { (delta, lbl) ->
                OutlinedButton(
                    onClick = {
                        val upper = if (meta.durationMs > 0L) meta.durationMs else maxSec * 1000L
                        val next = (player.currentPosition + delta * 1000L).coerceIn(0L, upper)
                        player.seekTo(next)
                    },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(vertical = 4.dp)
                ) {
                    Text(lbl, fontSize = 12.sp)
                }
            }
        }

        // START TIME BOXES + SLIDER
        TimeControlBlock(
            label = "Start",
            h = sh, m = sm, s = ss,
            focusH = focusRequesters[0],
            focusM = focusRequesters[1],
            focusS = focusRequesters[2],
            prevFocus = null,
            nextFocus = focusRequesters[3],
            onHChange = { sh = it; syncFromBoxes(true) },
            onMChange = { sm = it; syncFromBoxes(true) },
            onSChange = { ss = it; syncFromBoxes(true) },
            onStep = { delta ->
                val cur = parseHhMmSsStrict(sh, sm, ss) ?: startSliderSec.toLong()
                applyStartSeconds(cur + delta, seekPlayer = true)
            },
            sliderValue = startSliderSec,
            maxSec = maxSec,
            onSliderChange = { newFloat ->
                startSliderSec = newFloat
                val sec = newFloat.toLong().coerceIn(0L, maxSec)
                val (h, m, s) = splitHhMmSs(sec)
                sh = h; sm = m; ss = s
                player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
                player.seekTo(sec * 1000L)
                validateCurrentTimes()
            },
            onSliderFinished = {
                player.setSeekParameters(SeekParameters.DEFAULT)
                player.seekTo(startSliderSec.toLong() * 1000L)
            }
        )

        // END TIME BOXES + SLIDER
        TimeControlBlock(
            label = "End",
            h = eh, m = em, s = es,
            focusH = focusRequesters[3],
            focusM = focusRequesters[4],
            focusS = focusRequesters[5],
            prevFocus = focusRequesters[2],
            nextFocus = null,
            onHChange = { eh = it; syncFromBoxes(false) },
            onMChange = { em = it; syncFromBoxes(false) },
            onSChange = { es = it; syncFromBoxes(false) },
            onStep = { delta ->
                val cur = parseHhMmSsStrict(eh, em, es) ?: endSliderSec.toLong()
                applyEndSeconds(cur + delta, seekPlayer = true)
            },
            sliderValue = endSliderSec,
            maxSec = maxSec,
            onSliderChange = { newFloat ->
                endSliderSec = newFloat
                val sec = newFloat.toLong().coerceIn(0L, maxSec)
                val (h, m, s) = splitHhMmSs(sec)
                eh = h; em = m; es = s
                player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
                player.seekTo(sec * 1000L)
                validateCurrentTimes()
            },
            onSliderFinished = {
                player.setSeekParameters(SeekParameters.DEFAULT)
                player.seekTo(endSliderSec.toLong() * 1000L)
            }
        )

        invalidBanner?.let { err ->
            Text(
                err,
                color = Color(0xFFF87171),
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.bodySmall
            )
        }
        statusBanner?.let { info ->
            Text(
                info,
                color = Color(0xFF38BDF8),
                style = MaterialTheme.typography.bodySmall
            )
        }

        // MODE SELECTOR WITH LONG-PRESS LOCK
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ModeLockButton(
                title = "Only Cut",
                selected = selectedMode == ProcessMode.ONLY_CUT,
                locked = lockedMode == ProcessMode.ONLY_CUT,
                activeColor = Color(0xFF0EA5E9),
                modifier = Modifier.weight(1f),
                onTap = { selectedMode = ProcessMode.ONLY_CUT },
                onLongPress = { toggleLock(ProcessMode.ONLY_CUT) }
            )
            ModeLockButton(
                title = "Cut & Compress",
                selected = selectedMode == ProcessMode.CUT_COMPRESS,
                locked = lockedMode == ProcessMode.CUT_COMPRESS,
                activeColor = Color(0xFFFF6B35),
                modifier = Modifier.weight(1f),
                onTap = { selectedMode = ProcessMode.CUT_COMPRESS },
                onLongPress = { toggleLock(ProcessMode.CUT_COMPRESS) }
            )
        }

        val (targetW, targetH) = computeTargetResolution(meta.width, meta.height)
        val modeNote = if (selectedMode == ProcessMode.ONLY_CUT) {
            "Keeps original ${meta.bitrateKbps} kbps & ${meta.resolutionLabel} • Long press mode to lock"
        } else {
            val resPart = if (targetW == meta.width && targetH == meta.height) {
                "Keeps ${targetW}x${targetH}"
            } else {
                "${meta.resolutionLabel} -> ${targetW}x${targetH}"
            }
            "$resPart, compresses <1250 kbps total • Long press mode to lock"
        }
        Text(
            modeNote,
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFF94A3B8)
        )

        // ACTION BUTTONS: DLT & PROCEED
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = {
                    if (busyAction) return@Button
                    busyAction = true
                    player.stop()
                    player.clearMediaItems()
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            runCatching {
                                QueueStore.safeMoveFile(meta.file, File(folders.dltDir))
                            }
                        }
                        res.onSuccess {
                            Toast.makeText(context, "Moved to DLT folder", Toast.LENGTH_SHORT).show()
                            currentIndex++
                        }.onFailure { err ->
                            invalidBanner = "DLT failed: ${err.message}"
                        }
                        busyAction = false
                    }
                },
                enabled = !busyAction,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
                modifier = Modifier
                    .weight(0.42f)
                    .height(50.dp)
            ) {
                Text("DLT", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            }

            Button(
                onClick = {
                    if (busyAction) return@Button
                    val validPair = validateCurrentTimes() ?: return@Button
                    val (sSec, eSec) = validPair
                    val startMs = sSec * 1000L
                    val effectiveDurationMs = if (meta.durationMs > 0L) meta.durationMs else maxSec * 1000L
                    val endMs = (eSec * 1000L).coerceAtMost(effectiveDurationMs)
                    if (startMs >= endMs) {
                        invalidBanner = "Invalid input: Start must be before End"
                        return@Button
                    }

                    busyAction = true
                    val job = VideoJob(
                        id = UUID.randomUUID().toString().take(8),
                        inputPath = meta.file.absolutePath,
                        fileName = meta.file.name,
                        fileSizeBytes = meta.sizeBytes,
                        startMs = startMs,
                        endMs = endMs,
                        durationMs = effectiveDurationMs,
                        width = meta.width,
                        height = meta.height,
                        bitrateBps = meta.bitrateBps,
                        mode = selectedMode,
                        outputDir = folders.outputDir,
                        status = JobStatus.PENDING
                    )
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            QueueStore.enqueueJob(context, job)
                        }
                        pendingCount = QueueStore.counts(context).first
                        currentIndex++
                        busyAction = false
                    }
                },
                enabled = !busyAction,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF16A34A)),
                modifier = Modifier
                    .weight(0.58f)
                    .height(50.dp)
            ) {
                Text("PROCEED", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            }
        }
    }
}

@Composable
private fun TimeControlBlock(
    label: String,
    h: String,
    m: String,
    s: String,
    focusH: FocusRequester,
    focusM: FocusRequester,
    focusS: FocusRequester,
    prevFocus: FocusRequester?,
    nextFocus: FocusRequester?,
    onHChange: (String) -> Unit,
    onMChange: (String) -> Unit,
    onSChange: (String) -> Unit,
    onStep: (Long) -> Unit,
    sliderValue: Float,
    maxSec: Long,
    onSliderChange: (Float) -> Unit,
    onSliderFinished: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF111827))
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                label,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
                modifier = Modifier.width(42.dp)
            )

            OutlinedButton(
                onClick = { onStep(-1L) },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.height(34.dp)
            ) { Text("-1s", fontSize = 12.sp) }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                TwoDigitTimeBox(
                    value = h,
                    hint = "HH",
                    focusRequester = focusH,
                    prevFocus = prevFocus,
                    nextFocus = focusM,
                    onValueChange = onHChange
                )
                Text(":", fontWeight = FontWeight.Bold)
                TwoDigitTimeBox(
                    value = m,
                    hint = "MM",
                    focusRequester = focusM,
                    prevFocus = focusH,
                    nextFocus = focusS,
                    onValueChange = onMChange
                )
                Text(":", fontWeight = FontWeight.Bold)
                TwoDigitTimeBox(
                    value = s,
                    hint = "SS",
                    focusRequester = focusS,
                    prevFocus = focusM,
                    nextFocus = nextFocus,
                    onValueChange = onSChange
                )
            }

            OutlinedButton(
                onClick = { onStep(1L) },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.height(34.dp)
            ) { Text("+1s", fontSize = 12.sp) }
        }

        Slider(
            value = sliderValue.coerceIn(0f, maxSec.toFloat()),
            onValueChange = onSliderChange,
            onValueChangeFinished = onSliderFinished,
            valueRange = 0f..maxSec.toFloat(),
            modifier = Modifier
                .fillMaxWidth()
                .height(32.dp)
        )
    }
}

@Composable
private fun TwoDigitTimeBox(
    value: String,
    hint: String,
    focusRequester: FocusRequester,
    prevFocus: FocusRequester?,
    nextFocus: FocusRequester?,
    onValueChange: (String) -> Unit
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .width(44.dp)
            .height(36.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF1E293B))
            .border(1.dp, Color(0xFF334155), RoundedCornerShape(8.dp))
    ) {
        BasicTextField(
            value = value,
            onValueChange = { raw ->
                val digits = raw.filter { it.isDigit() }
                val clean = when {
                    digits.length > 2 && value.isNotEmpty() && digits.startsWith(value) -> digits.last().toString()
                    digits.length > 2 && value.isNotEmpty() && digits.endsWith(value) -> digits.first().toString()
                    digits.length > 2 -> digits.take(2)
                    else -> digits
                }
                onValueChange(clean)
                if (clean.length == 2 && clean != value) {
                    nextFocus?.requestFocus()
                }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            textStyle = TextStyle(
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            ),
            cursorBrush = SolidColor(Color(0xFF38BDF8)),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester)
                .onPreviewKeyEvent { ev ->
                    if (ev.type == KeyEventType.KeyDown && ev.key == Key.Backspace && value.isEmpty()) {
                        prevFocus?.requestFocus()
                        true
                    } else {
                        false
                    }
                },
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.Center) {
                    if (value.isEmpty()) {
                        Text(hint, color = Color(0xFF64748B), fontSize = 12.sp)
                    }
                    inner()
                }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ModeLockButton(
    title: String,
    selected: Boolean,
    locked: Boolean,
    activeColor: Color,
    modifier: Modifier = Modifier,
    onTap: () -> Unit,
    onLongPress: () -> Unit
) {
    val bgColor = if (selected) activeColor.copy(alpha = 0.22f) else Color(0xFF1E293B)
    val borderColor = when {
        locked -> Color(0xFFFACC15)
        selected -> activeColor
        else -> Color(0xFF334155)
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .height(48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bgColor)
            .border(if (selected || locked) 2.dp else 1.dp, borderColor, RoundedCornerShape(10.dp))
            .combinedClickable(
                onClick = onTap,
                onLongClick = onLongPress
            )
            .padding(horizontal = 8.dp)
    ) {
        Text(
            if (locked) "LOCKED: $title" else title,
            color = if (locked) Color(0xFFFDE047) else Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ProcessingScreen(
    onBackToSetup: () -> Unit,
    onBackToReview: () -> Unit
) {
    val context = LocalContext.current
    val state by ProcessingStateHolder.state.collectAsState()
    var savedCounts by remember { mutableStateOf(QueueStore.counts(context)) }

    LaunchedEffect(state.completedCount, state.pendingCount, state.running, state.paused) {
        savedCounts = QueueStore.counts(context)
    }

    val pendingNow = if (state.running) state.pendingCount else savedCounts.first
    val doneNow = maxOf(state.completedCount, savedCounts.second)
    val totalNow = maxOf(state.totalCount, savedCounts.third, doneNow + pendingNow)

    val currentPctFloat by animateFloatAsState(
        targetValue = (state.currentPercent.coerceIn(0, 100) / 100f),
        label = "currentVideoPct"
    )
    val overallPctFloat by animateFloatAsState(
        targetValue = if (totalNow > 0) (doneNow.toFloat() / totalNow.toFloat()).coerceIn(0f, 1f) else 0f,
        label = "overallPct"
    )

    BackHandler {
        onBackToSetup()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Processing Queue", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        when {
                            state.running -> "Running in Background"
                            state.paused && pendingNow > 0 -> "Paused"
                            pendingNow == 0 && totalNow > 0 -> "All Done"
                            else -> "Ready"
                        },
                        fontWeight = FontWeight.Bold,
                        color = when {
                            state.running -> Color(0xFF38BDF8)
                            state.paused && pendingNow > 0 -> Color(0xFFFBBF24)
                            else -> Color(0xFF4ADE80)
                        }
                    )
                    Text("$doneNow / $totalNow done ($pendingNow left)", fontWeight = FontWeight.SemiBold)
                }

                LinearProgressIndicator(
                    progress = { overallPctFloat },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                )
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF111827)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    if (state.currentFileName.isNotBlank()) state.currentFileName
                    else if (pendingNow > 0) "Ready to resume $pendingNow pending video(s)"
                    else "No active video",
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                state.currentMode?.let { mode ->
                    Text(
                        "Mode: ${mode.label}",
                        color = if (mode == ProcessMode.ONLY_CUT) Color(0xFF38BDF8) else Color(0xFFFF6B35),
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                if (state.currentDetail.isNotBlank()) {
                    Text(
                        state.currentDetail,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF94A3B8)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    LinearProgressIndicator(
                        progress = { currentPctFloat },
                        modifier = Modifier
                            .weight(1f)
                            .height(10.dp)
                            .clip(RoundedCornerShape(5.dp))
                    )
                    Text(
                        "${state.currentPercent}%",
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                Text(
                    "Safe to lock or turn off screen — Foreground Service keeps working.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF64748B)
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (state.running) {
                Button(
                    onClick = { pauseProcessingService(context) },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD97706)),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                ) {
                    Text("PAUSE", color = Color.White, fontWeight = FontWeight.Bold)
                }
            } else if (pendingNow > 0) {
                Button(
                    onClick = { startProcessingService(context) },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF16A34A)),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                ) {
                    Text("RESUME ($pendingNow)", color = Color.White, fontWeight = FontWeight.Bold)
                }
            }

            OutlinedButton(
                onClick = onBackToReview,
                modifier = Modifier.height(48.dp)
            ) { Text("Review More") }

            OutlinedButton(
                onClick = onBackToSetup,
                modifier = Modifier.height(48.dp)
            ) { Text("Setup") }
        }

        Text("Activity Log", style = MaterialTheme.typography.labelLarge, color = Color(0xFF94A3B8))
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF0F172A))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (state.logs.isEmpty()) {
                item {
                    Text(
                        "Completed, skipped, and failed videos will appear here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF64748B)
                    )
                }
            } else {
                items(state.logs) { line ->
                    val color = when {
                        line.startsWith("Done") -> Color(0xFF4ADE80)
                        line.startsWith("Failed") -> Color(0xFFF87171)
                        line.startsWith("Skipped") || line.startsWith("Paused") -> Color(0xFFFBBF24)
                        else -> Color(0xFFCBD5E1)
                    }
                    Text(line, style = MaterialTheme.typography.bodySmall, color = color)
                }
            }
        }
    }
}
