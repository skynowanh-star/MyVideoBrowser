package com.phuc.kinox.license

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaDrm
import android.os.Build
import android.provider.Settings
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * Shared 3-app P2M device_id generator (chốt 2026-12-25, spec Gemini).
 * Formula MUST remain identical across P2M Keymapper, P2MDEX, and KinoX
 * Android — same physical device must yield the same device_id in all 3
 * apps or every activation burns a device-change.
 *
 * Primary (Widevine):
 *   idBytes = MediaDrm(WIDEVINE_UUID)
 *               .getPropertyByteArray(MediaDrm.PROPERTY_DEVICE_UNIQUE_ID)
 *   raw = "p2m-wv:<idBytes as lowercase hex>"
 * Fallback (Widevine unavailable / empty / all-zero), machine info with
 * its own prefix:
 *   raw = "p2m-fb:<androidId>:<Build.BRAND>:<Build.MODEL>:<Build.HARDWARE>"
 *   (ANDROID_ID blank or the broken-emulator value ->
 *    raw = "p2m-fb:<persistedUuid>:<Build.BRAND>:<Build.MODEL>")
 * Result = SHA-256(raw UTF-8).hex().take(16).uppercase(Locale.ROOT)
 *
 * [getLegacyDeviceId] reproduces the pre-2026-12-25 formula (ANDROID_ID,
 * 24 hex) only so the client can send it as `legacy_device_id` and the
 * backend can migrate an existing binding without consuming a
 * device-change. Never use it as the primary device_id again.
 */
object DeviceIdProvider {
    private const val PREFS_NAME = "p2m_license_cache"
    private const val KEY_FALLBACK_UUID = "lic_fb"
    private const val BROKEN_EMULATOR_ANDROID_ID = "9774d56d682e549c"

    // Widevine DRM scheme UUID.
    private val WIDEVINE_UUID: UUID =
        UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")

    @Volatile
    private var cachedDeviceId: String? = null

    @Volatile
    private var cachedLegacyDeviceId: String? = null

    fun getDeviceId(context: Context): String {
        cachedDeviceId?.let { return it }
        val id = computeDeviceId(
            widevineIdHex = readWidevineIdHex(),
            androidId = readAndroidId(context),
            brand = Build.BRAND.orEmpty(),
            model = Build.MODEL.orEmpty(),
            hardware = Build.HARDWARE.orEmpty(),
            fallbackUuidProvider = { persistedFallbackUuid(context) }
        )
        cachedDeviceId = id
        return id
    }

    fun getLegacyDeviceId(context: Context): String {
        cachedLegacyDeviceId?.let { return it }
        val id = computeLegacyDeviceId(
            androidId = readAndroidId(context),
            brand = Build.BRAND.orEmpty(),
            model = Build.MODEL.orEmpty(),
            hardware = Build.HARDWARE.orEmpty(),
            fallbackUuidProvider = { persistedFallbackUuid(context) }
        )
        cachedLegacyDeviceId = id
        return id
    }

    /** Pure formula (unit-testable). [widevineIdHex] is hex, any case. */
    fun computeDeviceId(
        widevineIdHex: String?,
        androidId: String?,
        brand: String,
        model: String,
        hardware: String,
        fallbackUuidProvider: () -> String
    ): String {
        val wv = widevineIdHex?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val raw = when {
            wv.isNotEmpty() && wv.any { it != '0' } -> "p2m-wv:$wv"
            !androidId.isNullOrBlank() && androidId != BROKEN_EMULATOR_ANDROID_ID ->
                "p2m-fb:$androidId:$brand:$model:$hardware"
            else -> "p2m-fb:${fallbackUuidProvider()}:$brand:$model"
        }
        return sha256Hex(raw).take(16).uppercase(Locale.ROOT)
    }

    /** Pre-2026-12-25 formula, for backend legacy migration only. */
    fun computeLegacyDeviceId(
        androidId: String?,
        brand: String,
        model: String,
        hardware: String,
        fallbackUuidProvider: () -> String
    ): String {
        val raw = if (!androidId.isNullOrBlank() && androidId != BROKEN_EMULATOR_ANDROID_ID) {
            "p2m-dev:$androidId:$brand:$model:$hardware"
        } else {
            "p2m-fb:${fallbackUuidProvider()}:$brand:$model"
        }
        return sha256Hex(raw).take(24).uppercase(Locale.ROOT)
    }

    private fun readWidevineIdHex(): String? = runCatching {
        val drm = MediaDrm(WIDEVINE_UUID)
        try {
            val bytes = drm.getPropertyByteArray(MediaDrm.PROPERTY_DEVICE_UNIQUE_ID)
            if (bytes == null || bytes.isEmpty() || bytes.all { it == 0.toByte() }) {
                null
            } else {
                bytes.joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF) }
            }
        } finally {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) drm.close() else drm.release()
            }
        }
    }.getOrNull()

    @SuppressLint("HardwareIds")
    private fun readAndroidId(context: Context): String? = runCatching {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
    }.getOrNull()

    private fun persistedFallbackUuid(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_FALLBACK_UUID, null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString(KEY_FALLBACK_UUID, it).apply()
        }
    }

    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(StandardCharsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }
}
