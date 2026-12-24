package com.phuc.kinox.license

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class LicenseTier {
    FREE,
    VIP
}

enum class LicenseStatus {
    UNACTIVATED,
    ACTIVE,
    EXPIRED,
    OFFLINE_GRACE_EXCEEDED,
    WRONG_APP,
    TAMPERED_RESIGNED,
    DEVICE_MISMATCH,
    INVALID_KEY,
    LOCKED,
    NETWORK_ERROR
}

data class LicenseUiState(
    val tier: LicenseTier = LicenseTier.FREE,
    val status: LicenseStatus = LicenseStatus.UNACTIVATED,
    val effectiveMask: Int = 0,
    val rawMask: Int = 0,
    val expiresAtEpochSec: Long = 0L,
    val recheckByEpochSec: Long = 0L,
    val offlineRemainingSec: Long = 0L,
    val deviceId: String = "",
    val maskedKey: String = "",
    val isBusy: Boolean = false,
    val statusMessage: String = "Đang dùng bản Free",
    val signatureTrusted: Boolean = true
) {
    val isVip: Boolean
        get() = tier == LicenseTier.VIP &&
            status == LicenseStatus.ACTIVE &&
            signatureTrusted &&
            (effectiveMask and LicenseConstants.KINOX_MASK) != 0

    fun hasFeature(bitMask: Int): Boolean {
        if (!isVip) return false
        val req = bitMask and LicenseConstants.KINOX_MASK
        return req != 0 && (effectiveMask and req) == req
    }
}

interface LicenseStorage {
    fun getToken(): String?
    fun getKey(): String?
    fun getLastVerifiedEpochSec(): Long
    fun getLastVerifiedElapsedMs(): Long
    fun getRecheckByEpochSec(): Long
    fun saveActivation(
        token: String,
        key: String,
        verifiedEpochSec: Long,
        verifiedElapsedMs: Long,
        recheckByEpochSec: Long = 0L
    )
    fun clear()
}

class SharedPrefsLicenseStorage(context: Context) : LicenseStorage {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun getToken(): String? = prefs.getString(KEY_TOKEN, null)
    override fun getKey(): String? = prefs.getString(KEY_LICENSE, null)
    override fun getLastVerifiedEpochSec(): Long = prefs.getLong(KEY_LAST_VERIFIED_EPOCH, 0L)
    override fun getLastVerifiedElapsedMs(): Long = prefs.getLong(KEY_LAST_VERIFIED_ELAPSED, 0L)
    override fun getRecheckByEpochSec(): Long = prefs.getLong(KEY_RECHECK_BY_EPOCH, 0L)

    override fun saveActivation(
        token: String,
        key: String,
        verifiedEpochSec: Long,
        verifiedElapsedMs: Long,
        recheckByEpochSec: Long
    ) {
        prefs.edit()
            .putString(KEY_TOKEN, token)
            .putString(KEY_LICENSE, key)
            .putLong(KEY_LAST_VERIFIED_EPOCH, verifiedEpochSec)
            .putLong(KEY_LAST_VERIFIED_ELAPSED, verifiedElapsedMs)
            .putLong(KEY_RECHECK_BY_EPOCH, recheckByEpochSec)
            .apply()
    }

    override fun clear() {
        prefs.edit()
            .remove(KEY_TOKEN)
            .remove(KEY_LICENSE)
            .remove(KEY_LAST_VERIFIED_EPOCH)
            .remove(KEY_LAST_VERIFIED_ELAPSED)
            .remove(KEY_RECHECK_BY_EPOCH)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "p2m_license_cache"
        private const val KEY_TOKEN = "rs256_token"
        private const val KEY_LICENSE = "license_key"
        private const val KEY_LAST_VERIFIED_EPOCH = "last_verified_epoch_sec"
        private const val KEY_LAST_VERIFIED_ELAPSED = "last_verified_elapsed_ms"
        private const val KEY_RECHECK_BY_EPOCH = "recheck_by_epoch_sec"
    }
}

class LicenseManager(
    private val context: Context?,
    private val storage: LicenseStorage,
    private val verifier: LicenseVerifierBackend,
    private val apiClient: LicenseApiClient,
    private val deviceIdProvider: () -> String,
    private val nowEpochSecProvider: () -> Long = { System.currentTimeMillis() / 1000L },
    private val elapsedMsProvider: () -> Long = { SystemClock.elapsedRealtime() },
    private val expectedCertSha256: String? = null
) {
    private val _state = MutableStateFlow(LicenseUiState(deviceId = deviceIdProvider()))
    val state: StateFlow<LicenseUiState> = _state.asStateFlow()

    @Volatile
    var onTierChanged: ((isVip: Boolean) -> Unit)? = null

    fun initialize() {
        val trusted = verifier.verifyAppSignature(context, expectedCertSha256)
        if (!trusted) {
            // Resigned / tampered APK: drop VIP gracefully without crashing
            verifier.resetState()
            updateState(
                _state.value.copy(
                    tier = LicenseTier.FREE,
                    status = LicenseStatus.TAMPERED_RESIGNED,
                    effectiveMask = 0,
                    rawMask = 0,
                    offlineRemainingSec = 0L,
                    signatureTrusted = false,
                    statusMessage = "Chữ ký ứng dụng không khớp — đã hạ về bản Free."
                )
            )
            return
        }
        refreshOfflineState()
    }

    fun hasSavedKey(): Boolean = !storage.getKey().isNullOrBlank()

    fun refreshOfflineState(): LicenseUiState {
        val deviceId = deviceIdProvider()
        if (!verifier.isSignatureTrusted()) {
            verifier.resetState()
            return updateState(
                LicenseUiState(
                    tier = LicenseTier.FREE,
                    status = LicenseStatus.TAMPERED_RESIGNED,
                    deviceId = deviceId,
                    signatureTrusted = false,
                    statusMessage = "Chữ ký ứng dụng không khớp — đã hạ về bản Free."
                )
            )
        }

        val token = storage.getToken()
        val savedKey = storage.getKey().orEmpty()
        if (token.isNullOrBlank()) {
            verifier.resetState()
            return updateState(
                LicenseUiState(
                    tier = LicenseTier.FREE,
                    status = LicenseStatus.UNACTIVATED,
                    deviceId = deviceId,
                    signatureTrusted = true,
                    statusMessage = "Đang dùng bản Free"
                )
            )
        }

        val nowSec = nowEpochSecProvider()
        val lastVerifiedSec = storage.getLastVerifiedEpochSec()
        val lastElapsedMs = storage.getLastVerifiedElapsedMs()
        val recheckBySec = storage.getRecheckByEpochSec()
        val nowElapsedMs = elapsedMsProvider()
        val elapsedSinceVerify = if (lastElapsedMs > 0L && nowElapsedMs >= lastElapsedMs) {
            nowElapsedMs - lastElapsedMs
        } else {
            0L
        }

        val res = verifier.verifyRs256Token(
            jwtToken = token,
            deviceId = deviceId,
            appId = LicenseConstants.APP_ID,
            nowEpochSec = nowSec,
            lastVerifiedEpochSec = lastVerifiedSec,
            elapsedMsSinceVerify = elapsedSinceVerify,
            recheckByEpochSec = recheckBySec
        )

        return applyVerifyResult(res, deviceId, savedKey, recheckBySec)
    }

    suspend fun activateKey(rawKey: String): LicenseUiState {
        val key = rawKey.trim()
        val deviceId = deviceIdProvider()
        if (key.isBlank()) {
            return updateState(_state.value.copy(statusMessage = "Vui lòng nhập mã VIP."))
        }
        if (!verifier.isSignatureTrusted()) {
            verifier.resetState()
            return updateState(
                _state.value.copy(
                    tier = LicenseTier.FREE,
                    status = LicenseStatus.TAMPERED_RESIGNED,
                    effectiveMask = 0,
                    signatureTrusted = false,
                    statusMessage = "Chữ ký APK không hợp lệ — không thể kích hoạt VIP."
                )
            )
        }

        _state.update { it.copy(isBusy = true, statusMessage = "Đang xác thực key với máy chủ...") }
        val apiResult = apiClient.activate(key, deviceId)
        return handleApiResult(apiResult, key, deviceId)
    }

    suspend fun reverifyOnline(): LicenseUiState {
        val savedKey = storage.getKey().orEmpty().trim()
        val deviceId = deviceIdProvider()
        if (savedKey.isBlank()) {
            return refreshOfflineState()
        }
        if (!verifier.isSignatureTrusted()) {
            return refreshOfflineState()
        }
        _state.update { it.copy(isBusy = true, statusMessage = "Đang đồng bộ bản quyền online...") }
        val apiResult = apiClient.verify(savedKey, deviceId)
        return when (apiResult) {
            is LicenseApiResult.NetworkError -> {
                // Keep offline grace if still within 3-day ceiling; downgrade smoothly if exceeded
                val offlineState = refreshOfflineState()
                updateState(
                    offlineState.copy(
                        isBusy = false,
                        statusMessage = if (offlineState.isVip) {
                            "Offline — vẫn dùng VIP (còn ${formatOfflineRemaining(offlineState.offlineRemainingSec)})"
                        } else {
                            offlineState.statusMessage
                        }
                    )
                )
            }
            else -> handleApiResult(apiResult, savedKey, deviceId)
        }
    }

    fun clearLicense() {
        storage.clear()
        verifier.resetState()
        updateState(
            LicenseUiState(
                tier = LicenseTier.FREE,
                status = LicenseStatus.UNACTIVATED,
                deviceId = deviceIdProvider(),
                signatureTrusted = verifier.isSignatureTrusted(),
                statusMessage = "Đã xóa key — chuyển về bản Free."
            )
        )
    }

    fun hasFeature(bitMask: Int): Boolean {
        if (!verifier.isSignatureTrusted()) return false
        val nowSec = nowEpochSecProvider()
        val lastElapsedMs = storage.getLastVerifiedElapsedMs()
        val nowElapsedMs = elapsedMsProvider()
        val elapsedSince = if (lastElapsedMs > 0L && nowElapsedMs >= lastElapsedMs) {
            nowElapsedMs - lastElapsedMs
        } else {
            0L
        }
        val allowed = verifier.checkVipFeatureAllowed(bitMask, nowSec, elapsedSince)
        if (!allowed && _state.value.isVip) {
            // Gracefully sync UI state & downgrade to Free if expired or offline ceiling just passed
            refreshOfflineState()
        }
        return allowed
    }

    fun hasBypassProxyRelay(): Boolean = hasFeature(LicenseConstants.BIT_BYPASS_PROXY_RELAY)
    fun hasGlassTransparency(): Boolean = hasFeature(LicenseConstants.BIT_GLASS_TRANSPARENCY)
    fun hasFullAdBlock(): Boolean = hasFeature(LicenseConstants.BIT_FULL_ADBLOCK)
    fun hasIntroSkip(): Boolean = hasFeature(LicenseConstants.BIT_INTRO_SKIP)

    private fun handleApiResult(
        apiResult: LicenseApiResult,
        key: String,
        deviceId: String
    ): LicenseUiState {
        return when (apiResult) {
            is LicenseApiResult.Success -> {
                val nowSec = nowEpochSecProvider()
                val nowElapsedMs = elapsedMsProvider()
                val recheckBy = apiResult.recheckByEpochSec ?: (nowSec + LicenseConstants.OFFLINE_GRACE_MAX_SEC)
                val verifyRes = verifier.verifyRs256Token(
                    jwtToken = apiResult.rs256Token,
                    deviceId = deviceId,
                    appId = LicenseConstants.APP_ID,
                    nowEpochSec = nowSec,
                    lastVerifiedEpochSec = nowSec,
                    elapsedMsSinceVerify = 0L,
                    recheckByEpochSec = recheckBy
                )
                if (verifyRes.status == LicenseConstants.NATIVE_STATUS_ACTIVE) {
                    storage.saveActivation(apiResult.rs256Token, key, nowSec, nowElapsedMs, recheckBy)
                }
                // If WRONG_APP or invalid signature, never save key/token
                applyVerifyResult(verifyRes, deviceId, key, recheckBy)
            }
            is LicenseApiResult.WrongApp -> {
                updateState(
                    _state.value.copy(
                        isBusy = false,
                        status = if (_state.value.isVip) LicenseStatus.ACTIVE else LicenseStatus.WRONG_APP,
                        statusMessage = apiResult.message
                    )
                )
            }
            is LicenseApiResult.Rejected -> {
                val mappedStatus = when (apiResult.code) {
                    "EXPIRED" -> LicenseStatus.EXPIRED
                    "LOCKED", "BANNED", "REVOKED", "SUSPENDED", "DISABLED" -> LicenseStatus.LOCKED
                    "BOUND_OTHER_DEVICE", "DEVICE_MISMATCH" -> LicenseStatus.DEVICE_MISMATCH
                    else -> LicenseStatus.INVALID_KEY
                }
                val mustDrop = mappedStatus in setOf(LicenseStatus.EXPIRED, LicenseStatus.LOCKED)
                if (mustDrop) {
                    verifier.resetState()
                }
                updateState(
                    _state.value.copy(
                        tier = if (mustDrop) LicenseTier.FREE else _state.value.tier,
                        effectiveMask = if (mustDrop) 0 else _state.value.effectiveMask,
                        isBusy = false,
                        status = mappedStatus,
                        statusMessage = apiResult.message
                    )
                )
            }
            is LicenseApiResult.NetworkError -> {
                updateState(
                    _state.value.copy(
                        isBusy = false,
                        status = if (_state.value.isVip) LicenseStatus.ACTIVE else LicenseStatus.NETWORK_ERROR,
                        statusMessage = apiResult.message
                    )
                )
            }
        }
    }

    private fun applyVerifyResult(
        res: NativeVerifyResult,
        deviceId: String,
        key: String,
        recheckBySec: Long
    ): LicenseUiState {
        val masked = maskKey(key)
        val next = when (res.status) {
            LicenseConstants.NATIVE_STATUS_ACTIVE -> LicenseUiState(
                tier = LicenseTier.VIP,
                status = LicenseStatus.ACTIVE,
                effectiveMask = res.effectiveMask,
                rawMask = res.rawMask,
                expiresAtEpochSec = res.expiryEpochSec,
                recheckByEpochSec = recheckBySec,
                offlineRemainingSec = res.offlineRemainingSec,
                deviceId = deviceId,
                maskedKey = masked,
                isBusy = false,
                statusMessage = "VIP KinoX đang hoạt động (mask=${res.effectiveMask})",
                signatureTrusted = true
            )
            LicenseConstants.NATIVE_STATUS_EXPIRED -> LicenseUiState(
                tier = LicenseTier.FREE,
                status = LicenseStatus.EXPIRED,
                effectiveMask = 0,
                rawMask = res.rawMask,
                expiresAtEpochSec = res.expiryEpochSec,
                recheckByEpochSec = recheckBySec,
                offlineRemainingSec = 0L,
                deviceId = deviceId,
                maskedKey = masked,
                isBusy = false,
                statusMessage = "Key VIP đã hết hạn — đã chuyển về bản Free.",
                signatureTrusted = true
            )
            LicenseConstants.NATIVE_STATUS_OFFLINE_EXPIRED -> LicenseUiState(
                tier = LicenseTier.FREE,
                status = LicenseStatus.OFFLINE_GRACE_EXCEEDED,
                effectiveMask = 0,
                rawMask = res.rawMask,
                expiresAtEpochSec = res.expiryEpochSec,
                recheckByEpochSec = recheckBySec,
                offlineRemainingSec = 0L,
                deviceId = deviceId,
                maskedKey = masked,
                isBusy = false,
                statusMessage = "Quá trần offline 3 ngày — đã hạ về Free. Có mạng sẽ tự khôi phục VIP.",
                signatureTrusted = true
            )
            LicenseConstants.NATIVE_STATUS_WRONG_APP -> LicenseUiState(
                tier = LicenseTier.FREE,
                status = LicenseStatus.WRONG_APP,
                effectiveMask = 0,
                rawMask = res.rawMask,
                deviceId = deviceId,
                maskedKey = "",
                isBusy = false,
                statusMessage = "Key sai ứng dụng (mask=${res.rawMask} không mở KinoX) — từ chối không đốt lượt.",
                signatureTrusted = true
            )
            LicenseConstants.NATIVE_STATUS_DEVICE_MISMATCH -> LicenseUiState(
                tier = LicenseTier.FREE,
                status = LicenseStatus.DEVICE_MISMATCH,
                effectiveMask = 0,
                deviceId = deviceId,
                maskedKey = masked,
                isBusy = false,
                statusMessage = "Token không khớp Device ID thiết bị này — đã hạ về Free.",
                signatureTrusted = true
            )
            LicenseConstants.NATIVE_STATUS_TAMPERED -> LicenseUiState(
                tier = LicenseTier.FREE,
                status = LicenseStatus.TAMPERED_RESIGNED,
                effectiveMask = 0,
                deviceId = deviceId,
                maskedKey = "",
                isBusy = false,
                statusMessage = "Phát hiện chữ ký APK bị thay đổi — đã hạ về bản Free.",
                signatureTrusted = false
            )
            LicenseConstants.NATIVE_STATUS_LOCKED -> LicenseUiState(
                tier = LicenseTier.FREE,
                status = LicenseStatus.LOCKED,
                effectiveMask = 0,
                deviceId = deviceId,
                maskedKey = masked,
                isBusy = false,
                statusMessage = "Key đã bị khóa hoặc thu hồi — đã chuyển về bản Free.",
                signatureTrusted = true
            )
            else -> LicenseUiState(
                tier = LicenseTier.FREE,
                status = LicenseStatus.INVALID_KEY,
                effectiveMask = 0,
                deviceId = deviceId,
                maskedKey = "",
                isBusy = false,
                statusMessage = "Chữ ký RS256 không hợp lệ — đang dùng bản Free.",
                signatureTrusted = true
            )
        }
        return updateState(next)
    }

    private fun updateState(newState: LicenseUiState): LicenseUiState {
        val prevVip = _state.value.isVip
        _state.value = newState
        if (prevVip != newState.isVip) {
            runCatching { onTierChanged?.invoke(newState.isVip) }
        }
        return newState
    }

    companion object {
        @Volatile
        private var instance: LicenseManager? = null

        fun tryGetInstance(): LicenseManager? = instance

        fun getInstance(context: Context): LicenseManager {
            return instance ?: synchronized(this) {
                instance ?: run {
                    val appCtx = context.applicationContext
                    LicenseManager(
                        context = appCtx,
                        storage = SharedPrefsLicenseStorage(appCtx),
                        verifier = NativeLicenseGuard,
                        apiClient = LicenseApiClient(
                            endpointProvider = { NativeLicenseGuard.getApiUrl() },
                            packageName = appCtx.packageName
                        ),
                        deviceIdProvider = { DeviceIdProvider.getDeviceId(appCtx) }
                    ).also {
                        it.initialize()
                        instance = it
                    }
                }
            }
        }

        fun maskKey(key: String): String {
            val clean = key.trim()
            if (clean.length <= 8) return clean
            return "${clean.take(4)}••••${clean.takeLast(4)}"
        }

        fun formatOfflineRemaining(seconds: Long): String {
            if (seconds <= 0L) return "0h"
            val hours = seconds / 3600L
            val days = hours / 24L
            val remHours = hours % 24L
            return if (days > 0) "${days}d ${remHours}h" else "${remHours}h"
        }
    }
}
