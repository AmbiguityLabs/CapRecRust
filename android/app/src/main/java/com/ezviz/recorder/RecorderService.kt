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
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

/**
 * Thin Android controller wrapping the Rust `libezviz_recorder.so` engine.
 *
 * Uses `foregroundServiceType="specialUse"` so Android 15+'s 6-hour `dataSync` /
 * `mediaProcessing` cap does not kill an 8-hour overnight schedule.
 */
class RecorderService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var boundNetwork: Network? = null
    @Volatile
    private var engineRunning: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopEngineAndSelf()
            return START_NOT_STICKY
        }

        val notif = buildNotification("Starting camera recorder…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }

        acquireLocks()
        registerWifiBinding()
        startEngineAsync()
        return START_STICKY
    }

    // Android 15+ (API 35) foreground service timeout callback.
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopEngineAndSelf()
    }

    override fun onDestroy() {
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

    private fun startEngineAsync() {
        if (engineRunning) return
        val settings = RecorderPrefs.load(this)
        if (settings.rtspUrl.isBlank()) {
            updateNotification("RTSP URL not configured")
            stopSelf()
            return
        }
        val outDir = RecorderPrefs.recordingsDir(this)
        val configJson = settings.toEngineConfigJson(outDir, RecorderPrefs.currentUtcOffsetMinutes())

        worker.execute {
            if (!RecorderBridge.isLoaded()) {
                updateNotification("Native library failed to load")
                stopSelf()
                return@execute
            }
            val rc = RecorderBridge.start(configJson)
            if (rc == 0 || rc == 2) {
                // 0 = started, 2 = already running
                engineRunning = true
                updateNotification("Recording active (${settings.segmentMinutes}m fMP4 segments)")
            } else {
                val status = RecorderBridge.safeStatus()
                updateNotification(status.lastError.ifBlank { "Engine start error ($rc)" })
                stopSelf()
            }
        }
    }

    private fun stopEngineAndSelf() {
        worker.execute {
            stopEngineBlocking()
            stopSelf()
        }
    }

    private fun stopEngineBlocking() {
        if (RecorderBridge.isLoaded()) {
            try {
                RecorderBridge.stop()
            } catch (_: Throwable) {
            }
        }
        engineRunning = false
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
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EzvizRecorder::WakeLock").apply {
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
            wifiLock = wm.createWifiLock(mode, "EzvizRecorder::WifiLock").apply {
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
        val openIntent = Intent(this, MainActivity::class.java)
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

        fun startService(context: Context) {
            val intent = Intent(context, RecorderService::class.java).apply { action = ACTION_START }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopService(context: Context) {
            val intent = Intent(context, RecorderService::class.java).apply { action = ACTION_STOP }
            context.stopService(intent)
        }
    }
}
