package com.ezviz.recorder

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import org.json.JSONObject

/**
 * Lightweight Messenger IPC contract between the UI process (`MainActivity`) and the
 * isolated background `:engine` process (`RecorderService`).
 *
 * Keeps Compose/UI classes out of `:engine` and prevents loading `libezviz_recorder.so`
 * inside the UI process.
 */
object EngineIpc {
    // UI -> :engine
    const val MSG_GET_SNAPSHOT = 1
    const val MSG_GET_STATUS = 2
    const val MSG_SAVE_SETTINGS = 3
    const val MSG_STOP_NOW = 4

    // :engine -> UI
    const val MSG_REPLY_SNAPSHOT = 101
    const val MSG_REPLY_STATUS = 102
    const val MSG_REPLY_SAVE_RESULT = 103

    // Bundle keys
    const val KEY_SETTINGS_JSON = "settings_json"
    const val KEY_STATUS_JSON = "status_json"
    const val KEY_RECORDINGS_DIR = "recordings_dir"
    const val KEY_UTC_OFFSET_MIN = "utc_offset_min"
    const val KEY_OK = "ok"
    const val KEY_MESSAGE = "message"

    fun statusToJson(status: EngineStatus): String {
        val obj = JSONObject()
        obj.put("state", status.state)
        obj.put("codec", status.codec)
        obj.put("bytes_written", status.bytesWritten)
        obj.put("active_file", status.activeFile)
        obj.put("segments_completed", status.segmentsCompleted)
        obj.put("reconnect_count", status.reconnectCount)
        obj.put("last_error", status.lastError)
        obj.put("uptime_secs", status.uptimeSecs)
        return obj.toString()
    }
}

data class EngineSnapshot(
    val settings: AppSettings,
    val status: EngineStatus,
    val recordingsDir: String,
    val utcOffsetMinutes: Int,
)

class EngineIpcClient(
    context: Context,
    private val onConnectionChanged: (Boolean) -> Unit,
    private val onSnapshot: (EngineSnapshot) -> Unit,
    private val onStatus: (EngineStatus) -> Unit,
    private val onSaveResult: (ok: Boolean, message: String, snapshot: EngineSnapshot?) -> Unit,
) {
    private val appContext = context.applicationContext
    private var serviceMessenger: Messenger? = null
    private var bound: Boolean = false

    private val replyHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            val data = msg.data ?: return
            when (msg.what) {
                EngineIpc.MSG_REPLY_SNAPSHOT -> {
                    parseSnapshot(data)?.let(onSnapshot)
                }
                EngineIpc.MSG_REPLY_STATUS -> {
                    val raw = data.getString(EngineIpc.KEY_STATUS_JSON) ?: return
                    val parsed = try {
                        EngineStatus.fromJson(raw)
                    } catch (_: Throwable) {
                        return
                    }
                    onStatus(parsed)
                }
                EngineIpc.MSG_REPLY_SAVE_RESULT -> {
                    val ok = data.getBoolean(EngineIpc.KEY_OK, false)
                    val message = data.getString(EngineIpc.KEY_MESSAGE, "")
                    onSaveResult(ok, message, parseSnapshot(data))
                }
            }
        }
    }

    private val replyMessenger = Messenger(replyHandler)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            serviceMessenger = if (service != null) Messenger(service) else null
            onConnectionChanged(serviceMessenger != null)
            requestSnapshot()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceMessenger = null
            onConnectionChanged(false)
        }

        override fun onBindingDied(name: ComponentName?) {
            serviceMessenger = null
            onConnectionChanged(false)
        }
    }

    fun bind() {
        if (bound) return
        val intent = Intent(appContext, RecorderService::class.java)
        bound = try {
            appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (_: Throwable) {
            false
        }
    }

    fun unbind() {
        if (!bound) return
        bound = false
        serviceMessenger = null
        try {
            appContext.unbindService(connection)
        } catch (_: Throwable) {
        }
        onConnectionChanged(false)
    }

    fun requestSnapshot(): Boolean = send(EngineIpc.MSG_GET_SNAPSHOT)

    fun requestStatus(): Boolean = send(EngineIpc.MSG_GET_STATUS)

    fun saveSettings(settings: AppSettings): Boolean {
        val bundle = Bundle().apply {
            putString(EngineIpc.KEY_SETTINGS_JSON, settings.toJson())
        }
        return send(EngineIpc.MSG_SAVE_SETTINGS, bundle)
    }

    fun stopNow(): Boolean = send(EngineIpc.MSG_STOP_NOW)

    private fun send(what: Int, bundle: Bundle? = null): Boolean {
        val target = serviceMessenger ?: return false
        val msg = Message.obtain(null, what).apply {
            replyTo = replyMessenger
            if (bundle != null) data = bundle
        }
        return try {
            target.send(msg)
            true
        } catch (_: RemoteException) {
            false
        }
    }

    private fun parseSnapshot(data: Bundle): EngineSnapshot? {
        val settingsRaw = data.getString(EngineIpc.KEY_SETTINGS_JSON) ?: return null
        val statusRaw = data.getString(EngineIpc.KEY_STATUS_JSON) ?: "{}"
        val dir = data.getString(EngineIpc.KEY_RECORDINGS_DIR) ?: ""
        val offsetMin = data.getInt(EngineIpc.KEY_UTC_OFFSET_MIN, 0)
        return try {
            EngineSnapshot(
                settings = AppSettings.fromJson(settingsRaw),
                status = EngineStatus.fromJson(statusRaw),
                recordingsDir = dir,
                utcOffsetMinutes = offsetMin,
            )
        } catch (_: Throwable) {
            null
        }
    }
}
