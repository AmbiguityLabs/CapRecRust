package com.ezviz.recorder

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.ImageView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val context = LocalContext.current
            var themeMode by remember { mutableStateOf(UiThemePrefs.loadThemeMode(context)) }
            var dynamicColor by remember { mutableStateOf(UiThemePrefs.loadDynamicColor(context)) }

            val isDark = when (themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
            }

            DisposableEffect(isDark) {
                enableEdgeToEdge(
                    statusBarStyle = if (isDark) {
                        SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                    },
                    navigationBarStyle = if (isDark) {
                        SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                    },
                )
                onDispose {}
            }

            RecorderTheme(
                themeMode = themeMode,
                dynamicColor = dynamicColor,
            ) {
                CamRecRustApp(
                    themeMode = themeMode,
                    dynamicColor = dynamicColor,
                    onThemeModeChange = { mode ->
                        themeMode = mode
                        UiThemePrefs.saveThemeMode(context, mode)
                    },
                    onDynamicColorChange = { enabled ->
                        dynamicColor = enabled
                        UiThemePrefs.saveDynamicColor(context, enabled)
                    },
                )
            }
        }
    }
}

private enum class MainTab(val label: String, val iconRes: Int) {
    STATUS("Status", R.drawable.ic_status),
    FILES("Files", R.drawable.ic_folder),
    SETTINGS("Settings", R.drawable.ic_settings),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CamRecRustApp(
    themeMode: ThemeMode,
    dynamicColor: Boolean,
    onThemeModeChange: (ThemeMode) -> Unit,
    onDynamicColorChange: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    var selectedTab by remember { mutableStateOf(MainTab.STATUS) }
    var selectedFileDate by remember { mutableStateOf<String?>(null) }
    var filesRefreshSignal by remember { mutableIntStateOf(0) }

    var ipcConnected by remember { mutableStateOf(false) }
    var settingsHydrated by remember { mutableStateOf(false) }
    var savedSettings by remember { mutableStateOf<AppSettings?>(null) }

    var enabled by remember { mutableStateOf(false) }
    var startHour by remember { mutableIntStateOf(22) }
    var startMinute by remember { mutableIntStateOf(0) }
    var endHour by remember { mutableIntStateOf(6) }
    var endMinute by remember { mutableIntStateOf(0) }
    var rtspUrl by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("admin") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var segmentMinutesText by remember { mutableStateOf("10") }
    var maxStorageGbText by remember { mutableStateOf("10") }
    var recordAudio by remember { mutableStateOf(false) }
    var recordingsPath by remember { mutableStateOf("") }
    var utcOffsetMinutes by remember { mutableIntStateOf(360) }

    var showStartPicker by remember { mutableStateOf(false) }
    var showEndPicker by remember { mutableStateOf(false) }

    var status by remember { mutableStateOf(EngineStatus()) }
    var batteryUnrestricted by remember { mutableStateOf(isBatteryUnrestricted(context)) }
    var exactAlarmGranted by remember { mutableStateOf(ScheduleManager.canUseExactAlarms(context)) }
    var notifGranted by remember { mutableStateOf(hasNotificationPermission(context)) }

    val notifLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        notifGranted = granted
    }

    fun showMessage(message: String) {
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message)
        }
    }

    fun applySnapshotToUi(snapshot: EngineSnapshot, overwriteForm: Boolean) {
        status = snapshot.status
        recordingsPath = snapshot.recordingsDir
        utcOffsetMinutes = snapshot.utcOffsetMinutes
        if (overwriteForm) {
            val s = snapshot.settings
            savedSettings = s
            enabled = s.enabled
            startHour = s.startHour
            startMinute = s.startMinute
            endHour = s.endHour
            endMinute = s.endMinute
            rtspUrl = s.rtspUrl
            username = s.username
            password = s.password
            segmentMinutesText = s.segmentMinutes.toString()
            maxStorageGbText = s.maxStorageGb.toString()
            recordAudio = s.recordAudio
            settingsHydrated = true
        }
    }

    // Strict Messenger IPC to isolated `:engine` process — UI never loads libezviz_recorder.so.
    val ipcClient = remember(context) {
        EngineIpcClient(
            context = context,
            onConnectionChanged = { connected ->
                ipcConnected = connected
            },
            onSnapshot = { snapshot ->
                applySnapshotToUi(snapshot, overwriteForm = !settingsHydrated)
            },
            onStatus = { nextStatus ->
                status = nextStatus
            },
            onSaveResult = { ok, message, snapshot ->
                if (snapshot != null) {
                    applySnapshotToUi(snapshot, overwriteForm = ok)
                }
                showMessage(message)
            },
        )
    }

    DisposableEffect(lifecycleOwner, ipcClient) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> ipcClient.bind()
                Lifecycle.Event.ON_STOP -> ipcClient.unbind()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            ipcClient.bind()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            ipcClient.unbind()
        }
    }

    LaunchedEffect(lifecycleOwner, ipcClient) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                ipcClient.requestStatus()
                batteryUnrestricted = isBatteryUnrestricted(context)
                exactAlarmGranted = ScheduleManager.canUseExactAlarms(context)
                notifGranted = hasNotificationPermission(context)
                delay(1500L)
            }
        }
    }

    fun buildSettings(targetEnabled: Boolean): AppSettings {
        val segMin = segmentMinutesText.toIntOrNull()?.coerceIn(1, 120) ?: 10
        val maxGb = maxStorageGbText.toIntOrNull()?.coerceAtLeast(0) ?: 10
        return AppSettings(
            enabled = targetEnabled,
            startHour = startHour,
            startMinute = startMinute,
            endHour = endHour,
            endMinute = endMinute,
            rtspUrl = rtspUrl.trim(),
            username = username.trim(),
            password = password,
            segmentMinutes = segMin,
            maxStorageGb = maxGb,
            recordAudio = recordAudio,
        )
    }

    val hasUnsavedChanges = remember(
        savedSettings, enabled, startHour, startMinute, endHour, endMinute,
        rtspUrl, username, password, segmentMinutesText, maxStorageGbText, recordAudio,
    ) {
        val base = savedSettings ?: return@remember false
        buildSettings(enabled) != base
    }

    fun validateAndSave(targetEnabled: Boolean): Boolean {
        if (!settingsHydrated || !ipcConnected) {
            showMessage("Connecting to :engine…")
            return false
        }
        val trimmed = rtspUrl.trim()
        if (trimmed.isNotEmpty() && !trimmed.startsWith("rtsp://", ignoreCase = true)) {
            showMessage("URL must start with rtsp://")
            return false
        }
        if (targetEnabled && trimmed.isEmpty()) {
            showMessage("Enter the camera RTSP URL in Settings first.")
            selectedTab = MainTab.SETTINGS
            return false
        }
        val sent = ipcClient.saveSettings(buildSettings(targetEnabled))
        if (!sent) {
            showMessage("Failed to reach :engine process.")
            return false
        }
        enabled = targetEnabled
        return true
    }

    val offsetLabel = formatUtcOffset(utcOffsetMinutes)

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection)
            .imePadding(),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = {
            SnackbarHost(hostState = snackbarHostState) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = MaterialTheme.colorScheme.inverseSurface,
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                    shape = MaterialTheme.shapes.medium,
                )
            }
        },
        topBar = {
            TopAppBar(
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                    titleContentColor = MaterialTheme.colorScheme.onSurface,
                ),
                navigationIcon = {
                    if (selectedTab == MainTab.FILES && selectedFileDate != null) {
                        IconButton(onClick = { selectedFileDate = null }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_arrow_back),
                                contentDescription = "Back",
                                tint = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    } else {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = Color(0xFF0E1116),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier
                                .padding(start = 12.dp)
                                .size(38.dp),
                        ) {
                            AndroidView(
                                factory = { ctx ->
                                    ImageView(ctx).apply {
                                        setImageResource(R.drawable.ic_launcher_fg)
                                        scaleType = ImageView.ScaleType.FIT_CENTER
                                        contentDescription = "CamRecRust logo"
                                    }
                                },
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(2.dp),
                            )
                        }
                    }
                },
                title = {
                    Column(
                        modifier = Modifier.padding(
                            start = if (selectedTab == MainTab.FILES && selectedFileDate != null) 0.dp else 8.dp,
                        ),
                    ) {
                        Text(
                            text = when {
                                selectedTab == MainTab.FILES && selectedFileDate != null -> selectedFileDate ?: "Files"
                                selectedTab == MainTab.FILES -> "Recordings"
                                selectedTab == MainTab.SETTINGS -> "Settings"
                                else -> "CamRecRust"
                            },
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = when (selectedTab) {
                                MainTab.STATUS -> if (ipcConnected) ":engine connected • $offsetLabel" else "Connecting to :engine…"
                                MainTab.FILES -> "Local fMP4 backup • $offsetLabel"
                                MainTab.SETTINGS -> if (hasUnsavedChanges) "Unsaved changes" else "Synced with :engine"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (selectedTab == MainTab.SETTINGS && hasUnsavedChanges) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                actions = {
                    if (selectedTab == MainTab.FILES) {
                        IconButton(onClick = { filesRefreshSignal++ }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_refresh),
                                contentDescription = "Refresh recordings",
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    } else {
                        Box(modifier = Modifier.padding(end = 12.dp)) {
                            StateBadge(state = status.state)
                        }
                    }
                },
            )
        },
        bottomBar = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (selectedTab == MainTab.SETTINGS) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = when {
                                        !ipcConnected -> "Connecting to :engine…"
                                        hasUnsavedChanges -> "Tap Save to apply changes"
                                        enabled -> "Schedule active • $offsetLabel"
                                        else -> "Schedule disabled"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (hasUnsavedChanges) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                            if (hasUnsavedChanges && savedSettings != null) {
                                OutlinedButton(
                                    onClick = {
                                        val s = savedSettings ?: return@OutlinedButton
                                        enabled = s.enabled
                                        startHour = s.startHour
                                        startMinute = s.startMinute
                                        endHour = s.endHour
                                        endMinute = s.endMinute
                                        rtspUrl = s.rtspUrl
                                        username = s.username
                                        password = s.password
                                        segmentMinutesText = s.segmentMinutes.toString()
                                        maxStorageGbText = s.maxStorageGb.toString()
                                        recordAudio = s.recordAudio
                                    },
                                    shape = MaterialTheme.shapes.small,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                ) {
                                    Text("Reset")
                                }
                            }
                            Button(
                                onClick = { validateAndSave(enabled) },
                                enabled = settingsHydrated && ipcConnected,
                                shape = MaterialTheme.shapes.small,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_check),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Save")
                            }
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    tonalElevation = 0.dp,
                ) {
                    MainTab.entries.forEach { tab ->
                        val selected = selectedTab == tab
                        NavigationBarItem(
                            selected = selected,
                            onClick = { selectedTab = tab },
                            icon = {
                                Icon(
                                    painter = painterResource(tab.iconRes),
                                    contentDescription = tab.label,
                                    modifier = Modifier.size(22.dp),
                                )
                            },
                            label = {
                                Text(
                                    text = tab.label,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            ),
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        Crossfade(
            targetState = selectedTab,
            label = "mainTabCrossfade",
            modifier = Modifier.padding(innerPadding),
        ) { tab ->
            when (tab) {
                MainTab.STATUS -> {
                    StatusTabContent(
                        enabled = enabled,
                        startHour = startHour,
                        startMinute = startMinute,
                        endHour = endHour,
                        endMinute = endMinute,
                        status = status,
                        ipcConnected = ipcConnected,
                        settingsHydrated = settingsHydrated,
                        batteryUnrestricted = batteryUnrestricted,
                        exactAlarmGranted = exactAlarmGranted,
                        notifGranted = notifGranted,
                        onToggleSchedule = { checked ->
                            if (checked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notifGranted) {
                                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            validateAndSave(checked)
                        },
                        onManualToggle = {
                            if (status.isActive) {
                                ipcClient.stopNow()
                                showMessage("Stopping :engine…")
                            } else {
                                val trimmed = rtspUrl.trim()
                                if (trimmed.isEmpty() || !trimmed.startsWith("rtsp://", ignoreCase = true)) {
                                    showMessage("Configure a valid rtsp:// URL in Settings first.")
                                    selectedTab = MainTab.SETTINGS
                                } else {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notifGranted) {
                                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                    RecorderService.startService(context, buildSettings(enabled).toJson())
                                    showMessage("Manual recording started in :engine")
                                }
                            }
                        },
                        onEditSchedule = { selectedTab = MainTab.SETTINGS },
                        onOpenBattery = { openBatterySettings(context) },
                        onOpenExactAlarm = { openExactAlarmSettings(context) },
                        onRequestNotif = {
                            if (!notifGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        },
                    )
                }

                MainTab.FILES -> {
                    FileManagerScreen(
                        recordingsDirPath = recordingsPath,
                        maxStorageGb = maxStorageGbText.toIntOrNull()?.coerceAtLeast(0) ?: 10,
                        activeFilePath = status.activeFile,
                        refreshSignal = filesRefreshSignal,
                        selectedDate = selectedFileDate,
                        onSelectDate = { selectedFileDate = it },
                        onFeedback = { message, _ -> showMessage(message) },
                    )
                }

                MainTab.SETTINGS -> {
                    SettingsTabContent(
                        startHour = startHour,
                        startMinute = startMinute,
                        endHour = endHour,
                        endMinute = endMinute,
                        rtspUrl = rtspUrl,
                        username = username,
                        password = password,
                        showPassword = showPassword,
                        segmentMinutesText = segmentMinutesText,
                        maxStorageGbText = maxStorageGbText,
                        recordAudio = recordAudio,
                        themeMode = themeMode,
                        dynamicColor = dynamicColor,
                        offsetLabel = offsetLabel,
                        recordingsPath = recordingsPath,
                        onPickStart = { showStartPicker = true },
                        onPickEnd = { showEndPicker = true },
                        onRtspUrlChange = { rtspUrl = it },
                        onUsernameChange = { username = it },
                        onPasswordChange = { password = it },
                        onTogglePassword = { showPassword = !showPassword },
                        onSegmentMinChange = { v -> segmentMinutesText = v.filter { it.isDigit() } },
                        onMaxGbChange = { v -> maxStorageGbText = v.filter { it.isDigit() } },
                        onRecordAudioChange = { recordAudio = it },
                        onThemeModeChange = onThemeModeChange,
                        onDynamicColorChange = onDynamicColorChange,
                    )
                }
            }
        }
    }

    if (showStartPicker) {
        TimePickerDialog(
            title = "Start Time",
            initialHour = startHour,
            initialMinute = startMinute,
            onDismiss = { showStartPicker = false },
            onConfirm = { h, m ->
                startHour = h
                startMinute = m
                showStartPicker = false
            },
        )
    }

    if (showEndPicker) {
        TimePickerDialog(
            title = "End Time",
            initialHour = endHour,
            initialMinute = endMinute,
            onDismiss = { showEndPicker = false },
            onConfirm = { h, m ->
                endHour = h
                endMinute = m
                showEndPicker = false
            },
        )
    }
}

@Composable
private fun StatusTabContent(
    enabled: Boolean,
    startHour: Int,
    startMinute: Int,
    endHour: Int,
    endMinute: Int,
    status: EngineStatus,
    ipcConnected: Boolean,
    settingsHydrated: Boolean,
    batteryUnrestricted: Boolean,
    exactAlarmGranted: Boolean,
    notifGranted: Boolean,
    onToggleSchedule: (Boolean) -> Unit,
    onManualToggle: () -> Unit,
    onEditSchedule: () -> Unit,
    onOpenBattery: () -> Unit,
    onOpenExactAlarm: () -> Unit,
    onRequestNotif: () -> Unit,
) {
    val statusColors = LocalStatusColors.current
    val startLocal = java.time.LocalTime.of(startHour, startMinute)
    val endLocal = java.time.LocalTime.of(endHour, endMinute)
    val overnight = ScheduleCalculator.isOvernight(startLocal, endLocal)
    val durationMin = ScheduleCalculator.windowDurationMinutes(startLocal, endLocal)
    val hours = durationMin / 60
    val mins = durationMin % 60
    val windowLabel = when {
        startLocal == endLocal -> "24h continuous"
        overnight -> "Overnight • ${hours}h ${mins}m"
        else -> "Same-day • ${hours}h ${mins}m"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            border = BorderStroke(
                1.dp,
                if (status.state == "RECORDING") statusColors.recording.copy(alpha = 0.5f)
                else MaterialTheme.colorScheme.outlineVariant,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (enabled) "Auto Schedule ON" else "Auto Schedule OFF",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = if (enabled) {
                                "${formatTime(startHour, startMinute)} – ${formatTime(endHour, endMinute)} • $windowLabel"
                            } else {
                                ":engine exits when idle (0% CPU, 0% RAM)"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = enabled,
                        enabled = settingsHydrated && ipcConnected,
                        onCheckedChange = onToggleSchedule,
                    )
                }

                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant,
                    modifier = Modifier.padding(vertical = 14.dp),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StatTile(label = "CODEC", value = status.codec.ifBlank { "—" }, modifier = Modifier.weight(1f))
                    StatTile(label = "WRITTEN", value = formatBytes(status.bytesWritten), modifier = Modifier.weight(1f))
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StatTile(label = "CLIPS", value = status.segmentsCompleted.toString(), modifier = Modifier.weight(1f))
                    StatTile(label = "UPTIME", value = formatUptime(status.uptimeSecs), modifier = Modifier.weight(1f))
                }

                if (status.activeFile.isNotBlank()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Surface(
                        color = statusColors.recordingContainer,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "Writing: ${File(status.activeFile).name}",
                            style = MaterialTheme.typography.labelMedium,
                            color = statusColors.onRecordingContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                }

                if (status.lastError.isNotBlank()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_warning),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = status.lastError,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                val running = status.isActive
                if (running) {
                    FilledTonalButton(
                        enabled = settingsHydrated && ipcConnected,
                        onClick = onManualToggle,
                        shape = MaterialTheme.shapes.small,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Stop Recording Now")
                    }
                } else {
                    Button(
                        enabled = settingsHydrated && ipcConnected,
                        onClick = onManualToggle,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_play),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Record Now")
                    }
                }
            }
        }

        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onEditSchedule),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.size(42.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(R.drawable.ic_calendar),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${formatTime(startHour, startMinute)}  →  ${formatTime(endHour, endMinute)}",
                        style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "$windowLabel • Tap to configure",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(top = 14.dp, bottom = 6.dp)) {
                Text(
                    text = "Background Reliability",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )

                HealthListItem(
                    title = "Battery Optimization",
                    subtitle = if (batteryUnrestricted) "Unrestricted (ready)" else "Tap to set Unrestricted",
                    ok = batteryUnrestricted,
                    onClick = onOpenBattery,
                )

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                    HealthListItem(
                        title = "Exact Schedule Alarms",
                        subtitle = if (exactAlarmGranted) "Allowed" else "Tap to allow exact alarms",
                        ok = exactAlarmGranted,
                        onClick = onOpenExactAlarm,
                    )
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                    HealthListItem(
                        title = "Notifications",
                        subtitle = if (notifGranted) "Allowed" else "Tap to allow foreground status",
                        ok = notifGranted,
                        onClick = onRequestNotif,
                    )
                }

                Text(
                    text = "On Xiaomi / Oppo / Realme / Vivo, also allow Autostart once.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsTabContent(
    startHour: Int,
    startMinute: Int,
    endHour: Int,
    endMinute: Int,
    rtspUrl: String,
    username: String,
    password: String,
    showPassword: Boolean,
    segmentMinutesText: String,
    maxStorageGbText: String,
    recordAudio: Boolean,
    themeMode: ThemeMode,
    dynamicColor: Boolean,
    offsetLabel: String,
    recordingsPath: String,
    onPickStart: () -> Unit,
    onPickEnd: () -> Unit,
    onRtspUrlChange: (String) -> Unit,
    onUsernameChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onTogglePassword: () -> Unit,
    onSegmentMinChange: (String) -> Unit,
    onMaxGbChange: (String) -> Unit,
    onRecordAudioChange: (Boolean) -> Unit,
    onThemeModeChange: (ThemeMode) -> Unit,
    onDynamicColorChange: (Boolean) -> Unit,
) {
    val startLocal = java.time.LocalTime.of(startHour, startMinute)
    val endLocal = java.time.LocalTime.of(endHour, endMinute)
    val overnight = ScheduleCalculator.isOvernight(startLocal, endLocal)
    val durationMin = ScheduleCalculator.windowDurationMinutes(startLocal, endLocal)
    val hours = durationMin / 60
    val mins = durationMin % 60
    val modeLabel = when {
        startLocal == endLocal -> "24h continuous window"
        overnight -> "Overnight wrap • ${hours}h ${mins}m per night"
        else -> "Same-day window • ${hours}h ${mins}m per day"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Schedule
        SettingsSectionCard(title = "Schedule", iconRes = R.drawable.ic_calendar, trailing = offsetLabel) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TimeSlotButton(
                    label = "START",
                    time = formatTime(startHour, startMinute),
                    onClick = onPickStart,
                    modifier = Modifier.weight(1f),
                )
                TimeSlotButton(
                    label = "END",
                    time = formatTime(endHour, endMinute),
                    onClick = onPickEnd,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = modeLabel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // Camera Connection
        SettingsSectionCard(title = "Camera Connection", iconRes = R.drawable.ic_settings) {
            RecorderTextField(
                value = rtspUrl,
                onValueChange = onRtspUrlChange,
                label = "RTSP URL",
                placeholder = "rtsp://192.168.1.50:554/h264/ch1/main/av_stream",
                keyboardType = KeyboardType.Uri,
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                RecorderTextField(
                    value = username,
                    onValueChange = onUsernameChange,
                    label = "Username",
                    placeholder = "admin",
                    modifier = Modifier.weight(0.9f),
                )
                RecorderTextField(
                    value = password,
                    onValueChange = onPasswordChange,
                    label = "Verification Code",
                    placeholder = "6-letter code",
                    isPassword = !showPassword,
                    trailingAction = {
                        TextButton(onClick = onTogglePassword) {
                            Text(
                                text = if (showPassword) "Hide" else "Show",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    },
                    modifier = Modifier.weight(1.2f),
                )
            }
        }

        // Storage & Recording
        SettingsSectionCard(title = "Storage & Format", iconRes = R.drawable.ic_folder) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                RecorderTextField(
                    value = segmentMinutesText,
                    onValueChange = onSegmentMinChange,
                    label = "Clip (min)",
                    placeholder = "10",
                    keyboardType = KeyboardType.Number,
                    modifier = Modifier.weight(1f),
                )
                RecorderTextField(
                    value = maxStorageGbText,
                    onValueChange = onMaxGbChange,
                    label = "Max GB (0 = off)",
                    placeholder = "10",
                    keyboardType = KeyboardType.Number,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "Clip duration preset",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(4.dp))
            val segPresets = listOf("5" to "5m", "10" to "10m", "15" to "15m", "30" to "30m")
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                segPresets.forEachIndexed { idx, (valText, label) ->
                    SegmentedButton(
                        selected = segmentMinutesText == valText,
                        onClick = { onSegmentMinChange(valText) },
                        shape = SegmentedButtonDefaults.itemShape(idx, segPresets.size),
                        label = { Text(label, style = MaterialTheme.typography.labelLarge) },
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "Max storage preset",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(4.dp))
            val gbPresets = listOf("5" to "5 GB", "10" to "10 GB", "20" to "20 GB", "0" to "Off")
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                gbPresets.forEachIndexed { idx, (valText, label) ->
                    SegmentedButton(
                        selected = maxStorageGbText == valText,
                        onClick = { onMaxGbChange(valText) },
                        shape = SegmentedButtonDefaults.itemShape(idx, gbPresets.size),
                        label = { Text(label, style = MaterialTheme.typography.labelLarge) },
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Record Audio (AAC only)",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Off recommended for lowest size & stability",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = recordAudio,
                    onCheckedChange = onRecordAudioChange,
                )
            }
        }

        // Material 3 Appearance (System / Dark / Light + Dynamic Color)
        SettingsSectionCard(title = "Appearance", iconRes = R.drawable.ic_status) {
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                ThemeMode.entries.forEachIndexed { idx, mode ->
                    SegmentedButton(
                        selected = themeMode == mode,
                        onClick = { onThemeModeChange(mode) },
                        shape = SegmentedButtonDefaults.itemShape(idx, ThemeMode.entries.size),
                        label = { Text(mode.label, style = MaterialTheme.typography.labelLarge) },
                    )
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Dynamic Color (Material You)",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Use Android wallpaper colors instead of Rust Orange",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = dynamicColor,
                        onCheckedChange = onDynamicColorChange,
                    )
                }
            }
        }

        // Architecture / About card
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_info),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .size(16.dp),
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "CamRecRust v${BuildConfig.VERSION_NAME} • arm64-v8a",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Isolated :engine process • Password encrypted with Android Keystore AES-256-GCM.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (recordingsPath.isNotBlank()) {
                        Text(
                            text = recordingsPath,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    iconRes: Int,
    trailing: String? = null,
    content: @Composable () -> Unit,
) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        painter = painterResource(iconRes),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                if (trailing != null) {
                    Text(
                        text = trailing,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            content()
        }
    }
}

@Composable
private fun StatTile(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.small,
        modifier = modifier,
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun HealthListItem(
    title: String,
    subtitle: String,
    ok: Boolean,
    onClick: () -> Unit,
) {
    val statusColors = LocalStatusColors.current
    val accent = if (ok) statusColors.recording else statusColors.warning
    ListItem(
        headlineContent = {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        supportingContent = {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = accent,
            )
        },
        leadingContent = {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(accent),
            )
        },
        trailingContent = {
            Icon(
                painter = painterResource(if (ok) R.drawable.ic_check else R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = if (ok) statusColors.recording else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick),
    )
}

@Composable
private fun StateBadge(state: String) {
    val statusColors = LocalStatusColors.current
    val targetColor = when (state) {
        "RECORDING" -> statusColors.recording
        "CONNECTING", "BACKOFF_WAIT", "STOPPING" -> statusColors.warning
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val dotColor by animateColorAsState(targetValue = targetColor, label = "stateDot")
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Text(
                text = state,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun TimeSlotButton(
    label: String,
    time: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.clickable(onClick = onClick),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = time,
                style = MaterialTheme.typography.headlineSmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun RecorderTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    modifier: Modifier = Modifier,
    isPassword: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    trailingAction: (@Composable () -> Unit)? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder = { Text(placeholder) },
        singleLine = true,
        visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        trailingIcon = trailingAction,
        shape = MaterialTheme.shapes.small,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = MaterialTheme.colorScheme.primary,
            unfocusedBorderColor = MaterialTheme.colorScheme.outline,
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
        ),
        modifier = modifier.fillMaxWidth(),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimePickerDialog(
    title: String,
    initialHour: Int,
    initialMinute: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int, Int) -> Unit,
) {
    val state = rememberTimePickerState(
        initialHour = initialHour,
        initialMinute = initialMinute,
        is24Hour = true,
    )
    var keyboardMode by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = { keyboardMode = !keyboardMode }) {
                    Icon(
                        painter = painterResource(
                            if (keyboardMode) R.drawable.ic_clock else R.drawable.ic_keyboard,
                        ),
                        contentDescription = if (keyboardMode) "Switch to clock dial" else "Switch to keyboard input",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        text = {
            if (keyboardMode) {
                TimeInput(state = state)
            } else {
                TimePicker(state = state)
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(state.hour, state.minute) }) {
                Text("OK", color = MaterialTheme.colorScheme.primary)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
    )
}

private fun formatTime(hour: Int, minute: Int): String =
    String.format(Locale.US, "%02d:%02d", hour, minute)

private fun formatUtcOffset(offsetMinutes: Int): String {
    val sign = if (offsetMinutes >= 0) "+" else "-"
    val abs = kotlin.math.abs(offsetMinutes)
    return String.format(Locale.US, "UTC%s%02d:%02d", sign, abs / 60, abs % 60)
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> String.format(Locale.US, "%.2f GB", bytes / 1_000_000_000.0)
    bytes >= 1_000_000L -> String.format(Locale.US, "%.1f MB", bytes / 1_000_000.0)
    bytes >= 1_000L -> String.format(Locale.US, "%d KB", bytes / 1_000L)
    else -> "$bytes B"
}

private fun formatUptime(secs: Long): String {
    val h = secs / 3600
    val m = (secs % 3600) / 60
    val s = secs % 60
    return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
}

private fun isBatteryUnrestricted(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun hasNotificationPermission(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
    return ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.POST_NOTIFICATIONS,
    ) == PackageManager.PERMISSION_GRANTED
}

private fun openBatterySettings(context: Context) {
    try {
        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        context.startActivity(intent)
    } catch (_: Throwable) {
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
        }
        context.startActivity(fallback)
    }
}

private fun openExactAlarmSettings(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.fromParts("package", context.packageName, null)
            }
            context.startActivity(intent)
        } catch (_: Throwable) {
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
            }
            context.startActivity(fallback)
        }
    }
}
