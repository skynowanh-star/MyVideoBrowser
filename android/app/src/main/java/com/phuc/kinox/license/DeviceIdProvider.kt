package com.phuc.kinox.license

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * Shared 3-app P2M device_id generator.
 * Formula MUST remain identical across P2M Keymapper, P2MDEX, and KinoX:
 * - If ANDROID_ID is non-blank and != "9774d56d682e549c":
 *     raw = "p2m-dev:<androidId>:<Build.BRAND>:<Build.MODEL>:<Build.HARDWARE>"
 * - Else fallback with persisted UUID ("lic_fb"):
 *     raw = "p2m-fb:<uuid>:<Build.BRAND>:<Build.MODEL>"
 * - Result = SHA-256(raw UTF-8).hex().take(24).uppercase(Locale.ROOT)
 */
object DeviceIdProvider {
    private const val PREFS_NAME = "p2m_license_cache"
    private const val KEY_FALLBACK_UUID = "lic_fb"
    private const val BROKEN_EMULATOR_ANDROID_ID = "9774d56d682e549c"

    @SuppressLint("HardwareIds")
    fun getDeviceId(context: Context): String {
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()

        return computeDeviceId(
            androidId = androidId,
            brand = Build.BRAND.orEmpty(),
            model = Build.MODEL.orEmpty(),
            hardware = Build.HARDWARE.orEmpty(),
            fallbackUuidProvider = {
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                prefs.getString(KEY_FALLBACK_UUID, null) ?: UUID.randomUUID().toString().also {
                    prefs.edit().putString(KEY_FALLBACK_UUID, it).apply()
                }
            }
        )
    }

    fun computeDeviceId(
        androidId: String?,
        brand: String,
        model: String,
        hardware: String,
        fallbackUuidProvider: () -> String
    ): String {
        val raw = if (!androidId.isNullOrBlank() && androidId != BROKEN_EMULATOR_ANDROID_ID) {
            "p2m-dev:$androidId:$brand:$model:$hardware"
        } else {
            val uuid = fallbackUuidProvider()
            "p2m-fb:$uuid:$brand:$model"
        }
        return sha256Hex(raw).take(24).uppercase(Locale.ROOT)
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
