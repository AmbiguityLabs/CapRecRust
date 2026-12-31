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
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DateRange
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            RecorderTheme {
                RecorderScreen()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecorderScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val initial = remember { RecorderPrefs.load(context) }
    var enabled by remember { mutableStateOf(initial.enabled) }
    var startHour by remember { mutableStateOf(initial.startHour) }
    var startMinute by remember { mutableStateOf(initial.startMinute) }
    var endHour by remember { mutableStateOf(initial.endHour) }
    var endMinute by remember { mutableStateOf(initial.endMinute) }
    var rtspUrl by remember { mutableStateOf(initial.rtspUrl) }
    var username by remember { mutableStateOf(initial.username) }
    var password by remember { mutableStateOf(initial.password) }
    var showPassword by remember { mutableStateOf(false) }
    var segmentMinutesText by remember { mutableStateOf(initial.segmentMinutes.toString()) }
    var maxStorageGbText by remember { mutableStateOf(initial.maxStorageGb.toString()) }
    var recordAudio by remember { mutableStateOf(initial.recordAudio) }

    var feedbackMessage by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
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

    // Poll native status ONLY while the screen is visible (0% UI overhead in background).
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                status = RecorderBridge.safeStatus()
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

    fun validateAndSave(targetEnabled: Boolean): Boolean {
        val trimmed = rtspUrl.trim()
        if (trimmed.isNotEmpty() && !trimmed.startsWith("rtsp://", ignoreCase = true)) {
            feedbackMessage = "URL must start with rtsp://" to true
            return false
        }
        if (targetEnabled && trimmed.isEmpty()) {
            feedbackMessage = "Enter the camera RTSP URL before enabling." to true
            return false
        }
        val settings = buildSettings(targetEnabled)
        RecorderPrefs.save(context, settings)
        ScheduleManager.applySchedule(context, startImmediatelyIfInside = true)
        enabled = targetEnabled
        feedbackMessage = if (targetEnabled) {
            "Saved & schedule armed" to false
        } else {
            "Saved (system disabled)" to false
        }
        return true
    }

    val startLocal = java.time.LocalTime.of(startHour, startMinute)
    val endLocal = java.time.LocalTime.of(endHour, endMinute)
    val overnight = ScheduleCalculator.isOvernight(startLocal, endLocal)
    val durationMin = ScheduleCalculator.windowDurationMinutes(startLocal, endLocal)
    val offsetLabel = remember { formatUtcOffset(RecorderPrefs.currentUtcOffsetMinutes()) }
    val recordingsPath = remember { RecorderPrefs.recordingsDir(context).absolutePath }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing),
        containerColor = RecorderColors.Background,
        bottomBar = {
            Surface(
                color = RecorderColors.Surface,
                tonalElevation = 0.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding(),
            ) {
                Column {
                    HorizontalDivider(color = RecorderColors.Border, thickness = 1.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            val fb = feedbackMessage
                            if (fb != null) {
                                Text(
                                    text = fb.first,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (fb.second) RecorderColors.Danger else RecorderColors.Recording,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            } else {
                                Text(
                                    text = if (enabled) "Schedule active • $offsetLabel" else "System paused",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = RecorderColors.TextSecondary,
                                )
                            }
                        }
                        Button(
                            onClick = { validateAndSave(enabled) },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = RecorderColors.Accent,
                                contentColor = RecorderColors.OnAccent,
                            ),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Save", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = RecorderColors.Background,
                        border = BorderStroke(1.dp, RecorderColors.Border),
                        modifier = Modifier.size(44.dp),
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
                    Column {
                        Text(
                            text = "CamRecRust",
                            style = MaterialTheme.typography.headlineSmall,
                            color = RecorderColors.TextPrimary,
                        )
                        Text(
                            text = "RTSP → fMP4 • Local phone backup",
                            style = MaterialTheme.typography.bodySmall,
                            color = RecorderColors.TextSecondary,
                        )
                    }
                }
                StateBadge(state = status.state)
            }

            // Master ON/OFF & Live Status Card
            SectionCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (enabled) "Schedule Enabled" else "Schedule Disabled",
                            style = MaterialTheme.typography.titleMedium,
                            color = RecorderColors.TextPrimary,
                        )
                        Text(
                            text = if (enabled) {
                                "Runs automatically ${formatTime(startHour, startMinute)} – ${formatTime(endHour, endMinute)}"
                            } else {
                                "Engine stays completely off (0% CPU, 0% RAM)"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = RecorderColors.TextSecondary,
                        )
                    }
                    Switch(
                        checked = enabled,
                        onCheckedChange = { checked ->
                            if (checked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notifGranted) {
                                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            validateAndSave(checked)
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = RecorderColors.OnAccent,
                            checkedTrackColor = RecorderColors.Accent,
                            uncheckedThumbColor = RecorderColors.TextSecondary,
                            uncheckedTrackColor = RecorderColors.SurfaceVariant,
                            uncheckedBorderColor = RecorderColors.Border,
                        ),
                    )
                }

                HorizontalDivider(color = RecorderColors.Border, modifier = Modifier.padding(vertical = 12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    StatCell(label = "CODEC", value = status.codec.ifBlank { "—" }, modifier = Modifier.weight(1f))
                    StatCell(label = "WRITTEN", value = formatBytes(status.bytesWritten), modifier = Modifier.weight(1f))
                    StatCell(label = "CLIPS", value = status.segmentsCompleted.toString(), modifier = Modifier.weight(0.75f))
                    StatCell(label = "UPTIME", value = formatUptime(status.uptimeSecs), modifier = Modifier.weight(1f))
                }

                if (status.activeFile.isNotBlank()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "Active: ${File(status.activeFile).name}",
                        style = MaterialTheme.typography.labelMedium,
                        color = RecorderColors.Accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (status.lastError.isNotBlank()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Surface(
                        color = Color(0xFF2B1418),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, Color(0xFF5C232A)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Warning,
                                contentDescription = null,
                                tint = RecorderColors.Danger,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = status.lastError,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFFCA5A5),
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val running = status.isActive
                    FilledTonalButton(
                        onClick = {
                            if (running) {
                                RecorderService.stopService(context)
                                feedbackMessage = "Stopping engine…" to false
                            } else {
                                if (rtspUrl.trim().isEmpty() || !rtspUrl.trim().startsWith("rtsp://", ignoreCase = true)) {
                                    feedbackMessage = "Save a valid rtsp:// URL first." to true
                                } else {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notifGranted) {
                                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                    RecorderPrefs.save(context, buildSettings(enabled))
                                    RecorderService.startService(context)
                                    feedbackMessage = "Manual recording started" to false
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = if (running) Color(0xFF3B151A) else RecorderColors.SurfaceVariant,
                            contentColor = if (running) Color(0xFFFCA5A5) else RecorderColors.TextPrimary,
                        ),
                    ) {
                        Icon(
                            imageVector = if (running) Icons.Rounded.Close else Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (running) "Stop Now" else "Record Now", fontWeight = FontWeight.Medium)
                    }
                }
            }

            // Custom Schedule Card
            SectionCard {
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
                            imageVector = Icons.Rounded.DateRange,
                            contentDescription = null,
                            tint = RecorderColors.Accent,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "Custom Schedule",
                            style = MaterialTheme.typography.titleMedium,
                            color = RecorderColors.TextPrimary,
                        )
                    }
                    Text(
                        text = offsetLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = RecorderColors.TextMuted,
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TimeSlotButton(
                        label = "START",
                        time = formatTime(startHour, startMinute),
                        onClick = { showStartPicker = true },
                        modifier = Modifier.weight(1f),
                    )
                    TimeSlotButton(
                        label = "END",
                        time = formatTime(endHour, endMinute),
                        onClick = { showEndPicker = true },
                        modifier = Modifier.weight(1f),
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                val hours = durationMin / 60
                val mins = durationMin % 60
                val modeLabel = when {
                    startLocal == endLocal -> "24h continuous window"
                    overnight -> "Overnight wrap • ${hours}h ${mins}m per night"
                    else -> "Same-day window • ${hours}h ${mins}m per day"
                }
                Text(
                    text = modeLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = RecorderColors.TextSecondary,
                )
            }

            // Camera & Storage Config Card
            SectionCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = null,
                        tint = RecorderColors.Accent,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "Camera & Storage",
                        style = MaterialTheme.typography.titleMedium,
                        color = RecorderColors.TextPrimary,
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                RecorderTextField(
                    value = rtspUrl,
                    onValueChange = { rtspUrl = it },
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
                        onValueChange = { username = it },
                        label = "Username",
                        placeholder = "admin",
                        modifier = Modifier.weight(0.9f),
                    )
                    RecorderTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = "Verification Code",
                        placeholder = "6-letter code",
                        isPassword = !showPassword,
                        trailingAction = {
                            TextButton(onClick = { showPassword = !showPassword }) {
                                Text(
                                    text = if (showPassword) "Hide" else "Show",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = RecorderColors.Accent,
                                )
                            }
                        },
                        modifier = Modifier.weight(1.2f),
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    RecorderTextField(
                        value = segmentMinutesText,
                        onValueChange = { v -> segmentMinutesText = v.filter { it.isDigit() } },
                        label = "Clip (min)",
                        placeholder = "10",
                        keyboardType = KeyboardType.Number,
                        modifier = Modifier.weight(1f),
                    )
                    RecorderTextField(
                        value = maxStorageGbText,
                        onValueChange = { v -> maxStorageGbText = v.filter { it.isDigit() } },
                        label = "Max GB (0 = off)",
                        placeholder = "10",
                        keyboardType = KeyboardType.Number,
                        modifier = Modifier.weight(1f),
                    )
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
                            color = RecorderColors.TextPrimary,
                        )
                        Text(
                            text = "Leave off for lowest size & video-only stability",
                            style = MaterialTheme.typography.bodySmall,
                            color = RecorderColors.TextMuted,
                        )
                    }
                    Switch(
                        checked = recordAudio,
                        onCheckedChange = { recordAudio = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = RecorderColors.OnAccent,
                            checkedTrackColor = RecorderColors.Accent,
                            uncheckedThumbColor = RecorderColors.TextSecondary,
                            uncheckedTrackColor = RecorderColors.SurfaceVariant,
                            uncheckedBorderColor = RecorderColors.Border,
                        ),
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))
                Surface(
                    color = RecorderColors.SurfaceVariant,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Info,
                            contentDescription = null,
                            tint = RecorderColors.TextMuted,
                            modifier = Modifier
                                .size(16.dp)
                                .padding(top = 1.dp),
                        )
                        Text(
                            text = "fMP4 backup folder:\n$recordingsPath",
                            style = MaterialTheme.typography.bodySmall,
                            color = RecorderColors.TextSecondary,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }

            // Android Reliability Setup Card
            SectionCard {
                Text(
                    text = "Background Reliability",
                    style = MaterialTheme.typography.titleMedium,
                    color = RecorderColors.TextPrimary,
                )
                Spacer(modifier = Modifier.height(10.dp))

                ReliabilityRow(
                    title = "Battery Optimization",
                    subtitle = if (batteryUnrestricted) "Unrestricted (ready)" else "Tap to set Unrestricted",
                    ok = batteryUnrestricted,
                    onClick = { openBatterySettings(context) },
                )

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Spacer(modifier = Modifier.height(8.dp))
                    ReliabilityRow(
                        title = "Exact Schedule Alarms",
                        subtitle = if (exactAlarmGranted) "Allowed" else "Tap to allow exact alarms",
                        ok = exactAlarmGranted,
                        onClick = { openExactAlarmSettings(context) },
                    )
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Spacer(modifier = Modifier.height(8.dp))
                    ReliabilityRow(
                        title = "Notifications",
                        subtitle = if (notifGranted) "Allowed (keeps foreground visible)" else "Tap to allow",
                        ok = notifGranted,
                        onClick = {
                            if (!notifGranted) {
                                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        },
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "On Xiaomi / Oppo / Realme / Vivo, also enable Autostart and lock this app in Recents once.",
                    style = MaterialTheme.typography.bodySmall,
                    color = RecorderColors.TextMuted,
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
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
private fun SectionCard(content: @Composable () -> Unit) {
    Surface(
        color = RecorderColors.Surface,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, RecorderColors.Border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            content()
        }
    }
}

@Composable
private fun StateBadge(state: String) {
    val targetColor = when (state) {
        "RECORDING" -> RecorderColors.Recording
        "CONNECTING", "BACKOFF_WAIT", "STOPPING" -> RecorderColors.Warning
        else -> RecorderColors.TextMuted
    }
    val dotColor by animateColorAsState(targetValue = targetColor, label = "stateDot")
    Surface(
        color = RecorderColors.Surface,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(1.dp, RecorderColors.Border),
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
                color = RecorderColors.TextPrimary,
            )
        }
    }
}

@Composable
private fun StatCell(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = RecorderColors.TextMuted,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = RecorderColors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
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
        color = RecorderColors.SurfaceVariant,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, RecorderColors.Border),
        modifier = modifier.clickable(onClick = onClick),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = RecorderColors.TextMuted,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = time,
                style = MaterialTheme.typography.headlineSmall.copy(fontFamily = FontFamily.Monospace),
                color = RecorderColors.TextPrimary,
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
        placeholder = { Text(placeholder, color = RecorderColors.TextMuted) },
        singleLine = true,
        visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        trailingIcon = trailingAction,
        shape = RoundedCornerShape(12.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = RecorderColors.Accent,
            unfocusedBorderColor = RecorderColors.Border,
            focusedLabelColor = RecorderColors.Accent,
            unfocusedLabelColor = RecorderColors.TextSecondary,
            focusedTextColor = RecorderColors.TextPrimary,
            unfocusedTextColor = RecorderColors.TextPrimary,
            cursorColor = RecorderColors.Accent,
            focusedContainerColor = RecorderColors.Background,
            unfocusedContainerColor = RecorderColors.Background,
        ),
        modifier = modifier.fillMaxWidth(),
    )
}

@Composable
private fun ReliabilityRow(
    title: String,
    subtitle: String,
    ok: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        color = RecorderColors.SurfaceVariant,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, if (ok) Color(0xFF1E3A2F) else RecorderColors.Border),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = RecorderColors.TextPrimary,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (ok) RecorderColors.Recording else RecorderColors.Warning,
                )
            }
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(if (ok) RecorderColors.Recording else RecorderColors.Warning),
            )
        }
    }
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
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = RecorderColors.Surface,
        title = { Text(title, color = RecorderColors.TextPrimary) },
        text = { TimePicker(state = state) },
        confirmButton = {
            TextButton(onClick = { onConfirm(state.hour, state.minute) }) {
                Text("OK", color = RecorderColors.Accent)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = RecorderColors.TextSecondary)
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
