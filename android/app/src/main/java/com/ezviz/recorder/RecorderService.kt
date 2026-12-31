package com.ezviz.recorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.RemoteException
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

/**
 * Isolated background `:engine` service wrapping the Rust `libezviz_recorder.so` engine.
 *
 * - Runs in `android:process=":engine"` so Compose/Material 3/UI classes are never loaded here.
 * - Sole owner of `RecorderPrefs`, `ScheduleManager` mutations, and `RecorderBridge`.
 * - Lazily loads `libezviz_recorder.so` only when recording actually starts.
 * - Uses `foregroundServiceType="specialUse"` to avoid Android 15+'s 6-hour `dataSync` cap.
 */
class RecorderService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var boundNetwork: Network? = null

    @Volatile
    private var engineRunning: Boolean = false

    @Volatile
    private var isForeground: Boolean = false

    @Volatile
    private var lastStatus: EngineStatus = EngineStatus()

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                EngineIpc.MSG_GET_SNAPSHOT -> replyWithSnapshot(msg.replyTo, EngineIpc.MSG_REPLY_SNAPSHOT)
                EngineIpc.MSG_GET_STATUS -> replyWithStatus(msg.replyTo)
                EngineIpc.MSG_SAVE_SETTINGS -> handleSaveSettings(msg)
                EngineIpc.MSG_STOP_NOW -> {
                    val replyTo = msg.replyTo
                    stopEngineAndForeground(alsoStopSelf = true) {
                        replyWithSnapshot(replyTo, EngineIpc.MSG_REPLY_SNAPSHOT)
                    }
                }
            }
        }
    }

    private val messenger = Messenger(incomingHandler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        ensureNotificationChannel()
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopEngineAndForeground(alsoStopSelf = true)
            return START_NOT_STICKY
        }

        // Persist manual overrides atomically inside :engine before reading config.
        val overrideJson = intent?.getStringExtra(EXTRA_SETTINGS_JSON)
        if (!overrideJson.isNullOrBlank()) {
            try {
                RecorderPrefs.save(this, AppSettings.fromJson(overrideJson))
            } catch (_: Throwable) {
            }
        }

        // Always satisfy startForegroundService() contract immediately.
        val notif = buildNotification("Starting CamRecRust…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
        isForeground = true

        acquireLocks()
        registerWifiBinding()
        startEngineAsync()
        return START_STICKY
    }

    // Android 15+ (API 35) foreground service timeout callback.
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopEngineAndForeground(alsoStopSelf = true)
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        try {
            stopEngineBlocking()
        } finally {
            try {
                unregisterWifiBinding()
            } finally {
                releaseLocks()
                worker.shutdownNow()
            }
        }
        super.onDestroy()
    }

    private fun handleSaveSettings(msg: Message) {
        val raw = msg.data?.getString(EngineIpc.KEY_SETTINGS_JSON)
        val replyTo = msg.replyTo
        if (raw.isNullOrBlank()) {
            replySaveResult(replyTo, false, "Empty settings payload")
            return
        }

        val settings = try {
            AppSettings.fromJson(raw)
        } catch (_: Throwable) {
            replySaveResult(replyTo, false, "Invalid settings payload")
            return
        }

        val trimmed = settings.rtspUrl.trim()
        if (trimmed.isNotEmpty() && !trimmed.startsWith("rtsp://", ignoreCase = true)) {
            replySaveResult(replyTo, false, "URL must start with rtsp://")
            return
        }
        if (settings.enabled && trimmed.isEmpty()) {
            replySaveResult(replyTo, false, "Enter the camera RTSP URL before enabling.")
            return
        }

        RecorderPrefs.save(this, settings)
        ScheduleManager.applySchedule(this, startImmediatelyIfInside = true)
        val label = if (settings.enabled) {
            "Saved & schedule armed"
        } else {
            "Saved (system disabled)"
        }
        replySaveResult(replyTo, true, label)
    }

    private fun startEngineAsync() {
        if (engineRunning) return
        val settings = RecorderPrefs.load(this)
        if (settings.rtspUrl.isBlank()) {
            lastStatus = EngineStatus(state = "IDLE", lastError = "RTSP URL not configured")
            updateNotification("RTSP URL not configured")
            stopEngineAndForeground(alsoStopSelf = true, clearError = false)
            return
        }
        val outDir = RecorderPrefs.recordingsDir(this)
        val configJson = settings.toEngineConfigJson(outDir, RecorderPrefs.currentUtcOffsetMinutes())

        worker.execute {
            if (!RecorderBridge.isLoaded()) {
                val err = RecorderBridge.getLoadError().ifBlank { "Native library failed to load" }
                lastStatus = EngineStatus(state = "IDLE", lastError = err)
                updateNotification("Native library failed to load")
                stopForegroundAndSelfOnMain()
                return@execute
            }
            val rc = RecorderBridge.start(configJson)
            if (rc == 0 || rc == 2) {
                engineRunning = true
                lastStatus = RecorderBridge.safeStatus()
                updateNotification("Recording active (${settings.segmentMinutes}m fMP4 clips)")
            } else {
                val status = RecorderBridge.safeStatus()
                val err = status.lastError.ifBlank { "Engine start error ($rc)" }
                lastStatus = status.copy(state = "IDLE", lastError = err)
                updateNotification(err)
                stopForegroundAndSelfOnMain()
            }
        }
    }

    internal fun stopEngineAndForeground(
        alsoStopSelf: Boolean,
        clearError: Boolean = true,
        onDone: (() -> Unit)? = null,
    ) {
        worker.execute {
            val prevError = lastStatus.lastError
            stopEngineBlocking()
            lastStatus = EngineStatus(state = "IDLE", lastError = if (clearError) "" else prevError)
            mainHandler.post {
                unregisterWifiBinding()
                releaseLocks()
                if (isForeground) {
                    isForeground = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
                if (alsoStopSelf) {
                    stopSelf()
                }
                onDone?.invoke()
            }
        }
    }

    private fun stopForegroundAndSelfOnMain() {
        mainHandler.post {
            unregisterWifiBinding()
            releaseLocks()
            if (isForeground) {
                isForeground = false
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
            stopSelf()
        }
    }

    private fun stopEngineBlocking() {
        if (!engineRunning) return
        if (RecorderBridge.isLoaded()) {
            try {
                RecorderBridge.stop()
            } catch (_: Throwable) {
            }
        }
        engineRunning = false
    }

    private fun currentStatus(): EngineStatus {
        if (!engineRunning) return lastStatus
        val s = RecorderBridge.safeStatus()
        lastStatus = s
        if (!s.isActive && s.state == "IDLE") {
            engineRunning = false
        }
        return s
    }

    private fun buildSnapshotBundle(): Bundle {
        val settings = RecorderPrefs.load(this)
        return Bundle().apply {
            putString(EngineIpc.KEY_SETTINGS_JSON, settings.toJson())
            putString(EngineIpc.KEY_STATUS_JSON, EngineIpc.statusToJson(currentStatus()))
            putString(EngineIpc.KEY_RECORDINGS_DIR, RecorderPrefs.recordingsDir(this@RecorderService).absolutePath)
            putInt(EngineIpc.KEY_UTC_OFFSET_MIN, RecorderPrefs.currentUtcOffsetMinutes())
        }
    }

    private fun replyWithSnapshot(replyTo: Messenger?, what: Int) {
        if (replyTo == null) return
        val msg = Message.obtain(null, what).apply {
            data = buildSnapshotBundle()
        }
        try {
            replyTo.send(msg)
        } catch (_: RemoteException) {
        }
    }

    private fun replyWithStatus(replyTo: Messenger?) {
        if (replyTo == null) return
        val msg = Message.obtain(null, EngineIpc.MSG_REPLY_STATUS).apply {
            data = Bundle().apply {
                putString(EngineIpc.KEY_STATUS_JSON, EngineIpc.statusToJson(currentStatus()))
            }
        }
        try {
            replyTo.send(msg)
        } catch (_: RemoteException) {
        }
    }

    private fun replySaveResult(replyTo: Messenger?, ok: Boolean, message: String) {
        if (replyTo == null) return
        val bundle = buildSnapshotBundle().apply {
            putBoolean(EngineIpc.KEY_OK, ok)
            putString(EngineIpc.KEY_MESSAGE, message)
        }
        val msg = Message.obtain(null, EngineIpc.MSG_REPLY_SAVE_RESULT).apply {
            data = bundle
        }
        try {
            replyTo.send(msg)
        } catch (_: RemoteException) {
        }
    }

    private fun registerWifiBinding() {
        val cm = connectivityManager ?: return
        if (wifiCallback != null) return

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                boundNetwork = network
                try {
                    cm.bindProcessToNetwork(network)
                } catch (_: Throwable) {
                }
            }

            override fun onLost(network: Network) {
                if (boundNetwork == network) {
                    boundNetwork = null
                    try {
                        cm.bindProcessToNetwork(null)
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        wifiCallback = cb
        try {
            cm.requestNetwork(request, cb)
        } catch (_: Throwable) {
            wifiCallback = null
        }
    }

    private fun unregisterWifiBinding() {
        val cm = connectivityManager
        val cb = wifiCallback
        wifiCallback = null
        boundNetwork = null
        try {
            cm?.bindProcessToNetwork(null)
        } catch (_: Throwable) {
        }
        if (cm != null && cb != null) {
            try {
                cm.unregisterNetworkCallback(cb)
            } catch (_: Throwable) {
            }
        }
    }

    private fun acquireLocks() {
        if (wakeLock?.isHeld != true) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CamRecRust::WakeLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        if (wifiLock?.isHeld != true) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "CamRecRust::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        try {
            wakeLock?.let {
                if (it.isHeld) it.release()
            }
        } catch (_: Throwable) {
        } finally {
            wakeLock = null
        }
        try {
            wifiLock?.let {
                if (it.isHeld) it.release()
            }
        } catch (_: Throwable) {
        } finally {
            wifiLock = null
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        // Resolve launcher intent dynamically so :engine never references Compose MainActivity directly.
        val openIntent = packageManager.getLaunchIntentForPackage(packageName) ?: Intent()
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(this, RecorderService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_camera)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(0, "Stop", stopPi)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        private const val CHANNEL_ID = "camera_recording_channel"
        private const val NOTIFICATION_ID = 101
        private const val ACTION_START = "com.ezviz.recorder.ACTION_START"
        private const val ACTION_STOP = "com.ezviz.recorder.ACTION_STOP"
        private const val EXTRA_SETTINGS_JSON = "extra_settings_json"

        @Volatile
        private var activeInstance: RecorderService? = null

        fun startService(context: Context, settingsJson: String? = null) {
            val intent = Intent(context, RecorderService::class.java).apply {
                action = ACTION_START
                if (!settingsJson.isNullOrBlank()) {
                    putExtra(EXTRA_SETTINGS_JSON, settingsJson)
                }
            }
            ContextCompat.startForegroundService(context, intent)
        }

        /**
         * Stops recording inside the `:engine` process immediately even if `MainActivity` is bound.
         * Falls back to `stopService` if no in-process instance is tracked.
         */
        fun requestStopInEngine(context: Context) {
            val instance = activeInstance
            if (instance != null) {
                instance.stopEngineAndForeground(alsoStopSelf = true)
            } else {
                try {
                    context.stopService(Intent(context, RecorderService::class.java))
                } catch (_: Throwable) {
                }
            }
        }
    }
}
