package com.ezviz.recorder

import android.content.Context
import android.os.Environment
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.time.LocalTime
import java.time.ZoneId
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class AppSettings(
    val enabled: Boolean = false,
    val startHour: Int = 22,
    val startMinute: Int = 0,
    val endHour: Int = 6,
    val endMinute: Int = 0,
    val rtspUrl: String = "",
    val username: String = "admin",
    val password: String = "",
    val segmentMinutes: Int = 10,
    val maxStorageGb: Int = 10,
    val recordAudio: Boolean = false,
) {
    val startTime: LocalTime get() = LocalTime.of(startHour.coerceIn(0, 23), startMinute.coerceIn(0, 59))
    val endTime: LocalTime get() = LocalTime.of(endHour.coerceIn(0, 23), endMinute.coerceIn(0, 59))

    fun toEngineConfigJson(outputDir: File, utcOffsetMinutes: Int): String {
        val obj = JSONObject()
        obj.put("rtsp_url", rtspUrl.trim())
        obj.put("username", username.trim())
        obj.put("password", password)
        obj.put("output_dir", outputDir.absolutePath)
        obj.put("segment_duration_secs", segmentMinutes.coerceIn(1, 120) * 60L)
        obj.put("utc_offset_minutes", utcOffsetMinutes)
        obj.put("record_audio", recordAudio)
        obj.put("max_storage_bytes", maxStorageGb.coerceAtLeast(0) * 1_000_000_000L)
        obj.put("read_timeout_secs", 12L)
        obj.put("fragment_min_ms", 1000L)
        obj.put("fragment_max_ms", 2000L)
        return obj.toString()
    }

    fun toJson(): String {
        val obj = JSONObject()
        obj.put("enabled", enabled)
        obj.put("start_hour", startHour.coerceIn(0, 23))
        obj.put("start_minute", startMinute.coerceIn(0, 59))
        obj.put("end_hour", endHour.coerceIn(0, 23))
        obj.put("end_minute", endMinute.coerceIn(0, 59))
        obj.put("rtsp_url", rtspUrl.trim())
        obj.put("username", username.trim())
        obj.put("password", password)
        obj.put("segment_minutes", segmentMinutes.coerceIn(1, 120))
        obj.put("max_storage_gb", maxStorageGb.coerceAtLeast(0))
        obj.put("record_audio", recordAudio)
        return obj.toString()
    }

    companion object {
        fun fromJson(raw: String): AppSettings {
            val obj = JSONObject(raw)
            return AppSettings(
                enabled = obj.optBoolean("enabled", false),
                startHour = obj.optInt("start_hour", 22).coerceIn(0, 23),
                startMinute = obj.optInt("start_minute", 0).coerceIn(0, 59),
                endHour = obj.optInt("end_hour", 6).coerceIn(0, 23),
                endMinute = obj.optInt("end_minute", 0).coerceIn(0, 59),
                rtspUrl = obj.optString("rtsp_url", ""),
                username = obj.optString("username", "admin"),
                password = obj.optString("password", ""),
                segmentMinutes = obj.optInt("segment_minutes", 10).coerceIn(1, 120),
                maxStorageGb = obj.optInt("max_storage_gb", 10).coerceAtLeast(0),
                recordAudio = obj.optBoolean("record_audio", false),
            )
        }
    }
}

/**
 * Stores non-sensitive settings in SharedPreferences and encrypts the RTSP verification code
 * using hardware-backed Android Keystore AES-256-GCM (zero deprecated crypto dependencies).
 */
object RecorderPrefs {
    private const val PREFS_NAME = "ezviz_recorder_prefs"
    private const val KEY_ALIAS = "ezviz_rtsp_pw_key_v1"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private const val K_ENABLED = "enabled"
    private const val K_START_H = "start_h"
    private const val K_START_M = "start_m"
    private const val K_END_H = "end_h"
    private const val K_END_M = "end_m"
    private const val K_RTSP_URL = "rtsp_url"
    private const val K_USERNAME = "username"
    private const val K_PASSWORD_ENC = "password_enc"
    private const val K_SEGMENT_MIN = "segment_min"
    private const val K_MAX_GB = "max_gb"
    private const val K_RECORD_AUDIO = "record_audio"

    fun recordingsDir(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        return File(base, "CCTV")
    }

    fun currentUtcOffsetMinutes(): Int {
        val zone = ZoneId.systemDefault()
        return zone.rules.getOffset(java.time.Instant.now()).totalSeconds / 60
    }

    fun load(context: Context): AppSettings {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val encPw = sp.getString(K_PASSWORD_ENC, "") ?: ""
        return AppSettings(
            enabled = sp.getBoolean(K_ENABLED, false),
            startHour = sp.getInt(K_START_H, 22),
            startMinute = sp.getInt(K_START_M, 0),
            endHour = sp.getInt(K_END_H, 6),
            endMinute = sp.getInt(K_END_M, 0),
            rtspUrl = sp.getString(K_RTSP_URL, "") ?: "",
            username = sp.getString(K_USERNAME, "admin") ?: "admin",
            password = decrypt(encPw),
            segmentMinutes = sp.getInt(K_SEGMENT_MIN, 10),
            maxStorageGb = sp.getInt(K_MAX_GB, 10),
            recordAudio = sp.getBoolean(K_RECORD_AUDIO, false),
        )
    }

    fun save(context: Context, settings: AppSettings) {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        sp.edit()
            .putBoolean(K_ENABLED, settings.enabled)
            .putInt(K_START_H, settings.startHour.coerceIn(0, 23))
            .putInt(K_START_M, settings.startMinute.coerceIn(0, 59))
            .putInt(K_END_H, settings.endHour.coerceIn(0, 23))
            .putInt(K_END_M, settings.endMinute.coerceIn(0, 59))
            .putString(K_RTSP_URL, settings.rtspUrl.trim())
            .putString(K_USERNAME, settings.username.trim())
            .putString(K_PASSWORD_ENC, encrypt(settings.password))
            .putInt(K_SEGMENT_MIN, settings.segmentMinutes.coerceIn(1, 120))
            .putInt(K_MAX_GB, settings.maxStorageGb.coerceAtLeast(0))
            .putBoolean(K_RECORD_AUDIO, settings.recordAudio)
            .apply()
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            val ct = Base64.encodeToString(
                cipher.doFinal(plain.toByteArray(Charsets.UTF_8)),
                Base64.NO_WRAP,
            )
            "$iv:$ct"
        } catch (_: Throwable) {
            ""
        }
    }

    private fun decrypt(encoded: String): String {
        if (encoded.isEmpty()) return ""
        val parts = encoded.split(":", limit = 2)
        if (parts.size != 2) return ""
        return try {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ct = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Throwable) {
            ""
        }
    }
}
