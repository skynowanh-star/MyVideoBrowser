package com.phuc.kinox.license

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Locale

data class HttpResponse(
    val code: Int,
    val body: String,
    val serverTimeEpochSec: Long? = null
)

interface LicenseHttpTransport {
    suspend fun postJson(url: String, jsonBody: String): HttpResponse
}

object DefaultLicenseHttpTransport : LicenseHttpTransport {
    override suspend fun postJson(url: String, jsonBody: String): HttpResponse =
        withContext(Dispatchers.IO) {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 12_000
                readTimeout = 15_000
                doOutput = true
                instanceFollowRedirects = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "application/json")
            }
            try {
                OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { writer ->
                    writer.write(jsonBody)
                    writer.flush()
                }
                val code = conn.responseCode
                val serverDateSec = conn.date.takeIf { it > 0L }?.div(1000L)
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = if (stream != null) {
                    BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { it.readText() }
                } else {
                    ""
                }
                HttpResponse(code, body, serverDateSec)
            } finally {
                conn.disconnect()
            }
        }
}

sealed class LicenseApiResult {
    data class Success(
        val rs256Token: String,
        val featureMask: Int?,
        val expiresAtEpochSec: Long?,
        val recheckByEpochSec: Long?,
        val serverTimeEpochSec: Long?,
        val planDays: Int,
        val resetsLeft: Int?,
        val message: String
    ) : LicenseApiResult()

    data class WrongApp(
        val code: String,
        val message: String
    ) : LicenseApiResult()

    data class Rejected(
        val code: String,
        val message: String
    ) : LicenseApiResult()

    data class NetworkError(
        val message: String
    ) : LicenseApiResult()
}

/**
 * Shared-key backend client for KinoX Android (canonical RS256 token v1|k1).
 * Never logs license keys, RS256 tokens, or nonces.
 */
class LicenseApiClient(
    private val transport: LicenseHttpTransport = DefaultLicenseHttpTransport,
    private val endpointProvider: () -> String,
    private val packageName: String = "com.phuc.kinox",
    private val nonceProvider: () -> String = { generateNonce() },
    // Pre-Widevine device_id (24 hex) so the backend can migrate an existing
    // binding to the unified Widevine device_id without burning a device-change.
    private val legacyDeviceIdProvider: () -> String = { "" }
) {
    suspend fun activate(licenseKey: String, deviceId: String): LicenseApiResult {
        return sendRequest(action = "activate", licenseKey = licenseKey, deviceId = deviceId)
    }

    suspend fun verify(licenseKey: String, deviceId: String): LicenseApiResult {
        return sendRequest(action = "verify", licenseKey = licenseKey, deviceId = deviceId)
    }

    private suspend fun sendRequest(
        action: String,
        licenseKey: String,
        deviceId: String
    ): LicenseApiResult {
        val url = endpointProvider().trim()
        if (url.isBlank() || url.contains("CONFIGURE_ME")) {
            return LicenseApiResult.NetworkError("Chưa cấu hình endpoint backend license.")
        }

        val nonce = nonceProvider()
        val payload = JSONObject().apply {
            put("action", action)
            put("key", licenseKey.trim())
            put("license_key", licenseKey.trim())
            put("device_id", deviceId)
            put("deviceId", deviceId)
            val legacyDeviceId = runCatching { legacyDeviceIdProvider() }.getOrDefault("").trim()
            if (legacyDeviceId.isNotEmpty() && legacyDeviceId != deviceId) {
                put("legacy_device_id", legacyDeviceId)
                put("legacyDeviceId", legacyDeviceId)
            }
            put("nonce", nonce)
            put("app_id", LicenseConstants.APP_ID)
            put("app", LicenseConstants.APP_ID)
            put("package_name", packageName)
            put("token_format", "canonical_v1")
        }.toString()

        val response = try {
            transport.postJson(url, payload)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return LicenseApiResult.NetworkError("Không thể kết nối máy chủ bản quyền. Kiểm tra mạng và thử lại.")
        }

        if (response.code >= 500 || response.code in setOf(408, 425, 429)) {
            return LicenseApiResult.NetworkError("Máy chủ bản quyền tạm thời bận (HTTP ${response.code}).")
        }
        val successHttp = response.code in 200..299

        val json = try {
            JSONObject(response.body.trim())
        } catch (_: Throwable) {
            return LicenseApiResult.NetworkError("Phản hồi máy chủ không hợp lệ.")
        }

        val respNonce = json.optString("nonce", "").trim()
        if (respNonce.isNotEmpty() && respNonce != nonce) {
            return LicenseApiResult.Rejected("NONCE_MISMATCH", "Phát hiện sai lệch phiên (NONCE_MISMATCH).")
        }

        val status = json.optString("status", "").trim().uppercase(Locale.ROOT)
        val code = json.optString("code", "").ifBlank { json.optString("error_code", "") }
            .trim().uppercase(Locale.ROOT)
        val message = json.optString("message", "").ifBlank { json.optString("error", "") }.trim()

        // Explicit wrong-app rejection (must NOT burn activation quota or persist key)
        if (code in WRONG_APP_CODES || status in WRONG_APP_CODES) {
            return LicenseApiResult.WrongApp(
                code = code.ifBlank { status },
                message = message.ifBlank { "Key này không thuộc ứng dụng KinoX (không trừ lượt)." }
            )
        }

        if (successHttp && (status == "ACTIVE" || status == "OK" || status == "VALID")) {
            val token = json.optString("canonical_token", "")
                .ifBlank { json.optString("rs256_token", "") }
                .ifBlank { json.optString("token", "") }
                .trim()
            val rawMask: Int? = when {
                json.has("features_mask") -> json.optInt("features_mask", 0)
                json.has("feature_mask") -> json.optInt("feature_mask", 0)
                json.has("mask") -> json.optInt("mask", 0)
                else -> null
            }
            if (rawMask != null && (rawMask and LicenseConstants.KINOX_MASK) == 0) {
                return LicenseApiResult.WrongApp(
                    code = "WRONG_APP_MASK",
                    message = "Key thuộc ứng dụng khác (mask=$rawMask không mở KinoX) — từ chối không trừ lượt."
                )
            }
            if (token.isBlank()) {
                return LicenseApiResult.Rejected("MISSING_TOKEN", "Máy chủ không trả về RS256 token.")
            }

            // Real entitlement expiry vs token/offline expiry are different
            // values: expires_at is the real key expiry (epoch ms on the
            // backend), while rs256_exp/token exp is only the signed-token
            // offline window (old tokens: 86400s/1 day). expires_at is the
            // ONLY source of real expiry -- rs256_exp/exp are NEVER a
            // fallback, otherwise a key that already expired in reality
            // keeps showing VIP until the token window ends. A response
            // without expires_at yields null here and LicenseManager
            // fails closed to Free pending a proper online sync.
            // Normalize ms->s for every field.
            fun epochField(field: String): Long? =
                if (json.has(field)) {
                    json.optLong(field, 0L).takeIf { it > 0L }
                        ?.let { LicenseConstants.normalizeEpochSec(it) }
                } else {
                    null
                }
            val exp = epochField("expires_at") ?: epochField("expiresAt")
            val recheckBy = when {
                json.has("recheck_by") -> json.optLong("recheck_by", 0L).takeIf { it > 0 }
                json.has("recheckBy") -> json.optLong("recheckBy", 0L).takeIf { it > 0 }
                else -> null
            }?.let { LicenseConstants.normalizeEpochSec(it) }
            val serverTime = (when {
                json.has("server_time") -> json.optLong("server_time", 0L).takeIf { it > 0 }
                json.has("serverTime") -> json.optLong("serverTime", 0L).takeIf { it > 0 }
                json.has("server_now") -> json.optLong("server_now", 0L).takeIf { it > 0 }
                json.has("now") -> json.optLong("now", 0L).takeIf { it > 0 }
                else -> null
            }?.let { LicenseConstants.normalizeEpochSec(it) }) ?: response.serverTimeEpochSec
            val planDays = json.optInt("plan_days", json.optInt("planDays", 0))
            val resetsLeft = when {
                json.has("resets_left") -> json.optInt("resets_left")
                json.has("resetsLeft") -> json.optInt("resetsLeft")
                else -> null
            }

            return LicenseApiResult.Success(
                rs256Token = token,
                featureMask = rawMask,
                expiresAtEpochSec = exp,
                recheckByEpochSec = recheckBy,
                serverTimeEpochSec = serverTime,
                planDays = planDays,
                resetsLeft = resetsLeft,
                message = message.ifBlank { "Kích hoạt VIP KinoX thành công!" }
            )
        }

        // Only explicit application-level denials are key errors. Empty,
        // unknown, HTTP-only and rate-limit responses cannot invalidate an
        // existing signed cache or turn a transient outage into INVALID_KEY.
        val finalCode = when (val raw = code.ifBlank { status }) {
            "KEY_EXPIRED" -> "EXPIRED"
            "DEVICE_LIMIT_EXCEEDED", "MAX_RESETS_EXCEEDED", "USED" -> "DEVICE_MISMATCH"
            "EXPIRED", "LOCKED", "BANNED", "REVOKED", "SUSPENDED", "DISABLED",
            "BOUND_OTHER_DEVICE", "DEVICE_MISMATCH", "NOT_FOUND", "INVALID_KEY", "INVALID" -> raw
            else -> return LicenseApiResult.NetworkError(
                "Máy chủ bản quyền tạm thời gặp lỗi. Vui lòng thử lại."
            )
        }
        val friendlyMsg = message.ifBlank {
            when (finalCode) {
                "EXPIRED" -> "Key đã hết hạn."
                "LOCKED", "BANNED", "REVOKED", "SUSPENDED", "DISABLED" -> "Key đã bị khóa hoặc thu hồi."
                "BOUND_OTHER_DEVICE", "DEVICE_MISMATCH" -> "Key đã gắn với thiết bị khác."
                "NOT_FOUND", "INVALID_KEY", "INVALID" -> "Key không tồn tại hoặc không hợp lệ."
                else -> "Xác thực thất bại ($finalCode)."
            }
        }
        return LicenseApiResult.Rejected(finalCode, friendlyMsg)
    }

    companion object {
        private val WRONG_APP_CODES = setOf("APP_NOT_ALLOWED", "WRONG_APP", "APP_MISMATCH", "WRONG_APP_MASK", "UNSUPPORTED_APP")
        private val random = SecureRandom()

        fun generateNonce(): String {
            val bytes = ByteArray(16)
            random.nextBytes(bytes)
            val sb = StringBuilder(32)
            for (b in bytes) {
                sb.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF))
            }
            return sb.toString()
        }
    }
}
