package com.ezviz.recorder

import androidx.annotation.Keep
import org.json.JSONObject

/**
 * Exact JNI contract exported by `libezviz_recorder.so` (`ezviz-recorder/src/jni_api.rs`).
 * Do NOT rename the package, object, or native method names.
 */
@Keep
object RecorderBridge {
    private var loaded: Boolean = false
    private var loadError: String = ""

    init {
        try {
            System.loadLibrary("ezviz_recorder")
            loaded = true
        } catch (t: Throwable) {
            loaded = false
            loadError = t.message ?: t.javaClass.simpleName
        }
    }

    fun isLoaded(): Boolean = loaded
    fun getLoadError(): String = loadError

    @Suppress("FunctionName")
    external fun start(config_json: String): Int

    external fun stop(): Int

    @Suppress("FunctionName")
    external fun get_status_json(): String

    fun safeStatus(): EngineStatus {
        if (!loaded) {
            return EngineStatus(
                state = "IDLE",
                lastError = if (loadError.isNotBlank()) "native library error: $loadError" else "native library not loaded",
            )
        }
        return try {
            EngineStatus.fromJson(get_status_json())
        } catch (t: Throwable) {
            EngineStatus(state = "IDLE", lastError = t.message ?: "status parse error")
        }
    }
}

data class EngineStatus(
    val state: String = "IDLE",
    val codec: String = "",
    val bytesWritten: Long = 0L,
    val activeFile: String = "",
    val segmentsCompleted: Long = 0L,
    val reconnectCount: Long = 0L,
    val lastError: String = "",
    val uptimeSecs: Long = 0L,
) {
    val isActive: Boolean
        get() = state == "CONNECTING" || state == "RECORDING" || state == "BACKOFF_WAIT" || state == "STOPPING"

    companion object {
        fun fromJson(raw: String): EngineStatus {
            val obj = JSONObject(raw)
            return EngineStatus(
                state = obj.optString("state", "IDLE"),
                codec = obj.optString("codec", ""),
                bytesWritten = obj.optLong("bytes_written", 0L),
                activeFile = obj.optString("active_file", ""),
                segmentsCompleted = obj.optLong("segments_completed", 0L),
                reconnectCount = obj.optLong("reconnect_count", 0L),
                lastError = obj.optString("last_error", ""),
                uptimeSecs = obj.optLong("uptime_secs", 0L),
            )
        }
    }
}
