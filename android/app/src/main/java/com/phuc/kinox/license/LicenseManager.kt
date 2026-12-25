package com.phuc.kinox.license

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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
    val serverTimeAnchorSec: Long = 0L,
    val vipRemainingSec: Long = 0L,
    val offlineRemainingSec: Long = 0L,
    val deviceId: String = "",
    val maskedKey: String = "",
    val isBusy: Boolean = false,
    val statusMessage: String = "Đang dùng bản Free",
    val signatureTrusted: Boolean = false
) {
    val isVip: Boolean
        get() = tier == LicenseTier.VIP &&
            status == LicenseStatus.ACTIVE &&
            signatureTrusted &&
            vipRemainingSec > 0L &&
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
    fun getLastVerifiedWallEpochSec(): Long = getLastVerifiedEpochSec()
    fun getLastVerifiedElapsedMs(): Long
    fun getRecheckByEpochSec(): Long
    fun getHighWaterEpochSec(): Long = 0L
    /** elapsedRealtime at the moment the high-water mark was sampled.
     *  Pairing the two lets trustedNow advance 1:1 with monotonic time
     *  after a reboot instead of re-adding the whole boot elapsed on
     *  every sample (which compounded and revoked VIP early). */
    fun getHighWaterElapsedMs(): Long = 0L
    fun updateHighWaterEpochSec(epochSec: Long, elapsedMs: Long = 0L) {}
    /** Real server entitlement expiry (epoch sec), separate from the
     *  signed token exp which may be capped at the 3-day offline window. */
    fun getRealExpiresAtEpochSec(): Long = 0L
    fun saveRealExpiresAtEpochSec(epochSec: Long) {}
    fun saveActivation(
        token: String,
        key: String,
        verifiedEpochSec: Long,
        verifiedElapsedMs: Long,
        recheckByEpochSec: Long = 0L,
        verifiedWallEpochSec: Long = verifiedEpochSec,
        // True only when verifiedEpochSec came from the server
        // (server_time / HTTP Date), never from the device wall clock.
        // A server anchor is authoritative and may reset a high-water
        // mark poisoned by a forward wall-clock jump; a wall fallback
        // anchor must never lower it (rollback would erase the floor).
        trustedServerAnchor: Boolean = false
    )
    fun clear()
}

class SharedPrefsLicenseStorage(context: Context) : LicenseStorage {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun getToken(): String? = prefs.getString(KEY_TOKEN, null)
    override fun getKey(): String? = prefs.getString(KEY_LICENSE, null)
    // Normalize on read so installs already poisoned with epoch-ms anchors
    // (server_time stored raw) self-heal instead of staying EXPIRED forever.
    override fun getLastVerifiedEpochSec(): Long =
        LicenseConstants.normalizeEpochSec(prefs.getLong(KEY_LAST_VERIFIED_EPOCH, 0L))
    override fun getLastVerifiedWallEpochSec(): Long =
        LicenseConstants.normalizeEpochSec(
            prefs.getLong(KEY_LAST_VERIFIED_WALL_EPOCH, getLastVerifiedEpochSec())
        )
    override fun getLastVerifiedElapsedMs(): Long = prefs.getLong(KEY_LAST_VERIFIED_ELAPSED, 0L)
    override fun getRecheckByEpochSec(): Long =
        LicenseConstants.normalizeEpochSec(prefs.getLong(KEY_RECHECK_BY_EPOCH, 0L))
    override fun getHighWaterEpochSec(): Long =
        LicenseConstants.normalizeEpochSec(prefs.getLong(KEY_HIGH_WATER_EPOCH, 0L))
    override fun getHighWaterElapsedMs(): Long = prefs.getLong(KEY_HIGH_WATER_ELAPSED, 0L)
    override fun getRealExpiresAtEpochSec(): Long =
        LicenseConstants.normalizeEpochSec(prefs.getLong(KEY_REAL_EXPIRES_AT_EPOCH, 0L))

    override fun saveRealExpiresAtEpochSec(epochSec: Long) {
        if (epochSec > 0L) {
            prefs.edit()
                .putLong(KEY_REAL_EXPIRES_AT_EPOCH, LicenseConstants.normalizeEpochSec(epochSec))
                .apply()
        }
    }

    override fun updateHighWaterEpochSec(epochSec: Long, elapsedMs: Long) {
        val normalized = LicenseConstants.normalizeEpochSec(epochSec)
        if (normalized >= getHighWaterEpochSec()) {
            prefs.edit()
                .putLong(KEY_HIGH_WATER_EPOCH, normalized)
                .putLong(KEY_HIGH_WATER_ELAPSED, elapsedMs)
                .apply()
        }
    }

    override fun saveActivation(
        token: String,
        key: String,
        verifiedEpochSec: Long,
        verifiedElapsedMs: Long,
        recheckByEpochSec: Long,
        verifiedWallEpochSec: Long,
        trustedServerAnchor: Boolean
    ) {
        val verifiedSec = LicenseConstants.normalizeEpochSec(verifiedEpochSec)
        val nextHighWater = if (trustedServerAnchor) {
            verifiedSec
        } else {
            maxOf(getHighWaterEpochSec(), verifiedSec)
        }
        prefs.edit()
            .putString(KEY_TOKEN, token)
            .putString(KEY_LICENSE, key)
            .putLong(KEY_LAST_VERIFIED_EPOCH, verifiedSec)
            .putLong(KEY_LAST_VERIFIED_WALL_EPOCH, LicenseConstants.normalizeEpochSec(verifiedWallEpochSec))
            .putLong(KEY_LAST_VERIFIED_ELAPSED, verifiedElapsedMs)
            .putLong(KEY_RECHECK_BY_EPOCH, LicenseConstants.normalizeEpochSec(recheckByEpochSec))
            .putLong(KEY_HIGH_WATER_EPOCH, nextHighWater)
            .putLong(KEY_HIGH_WATER_ELAPSED, verifiedElapsedMs)
            .apply()
    }

    override fun clear() {
        // High-water pair intentionally kept: it is the anti-rollback
        // floor and must survive clearing the key.
        prefs.edit()
            .remove(KEY_TOKEN)
            .remove(KEY_LICENSE)
            .remove(KEY_LAST_VERIFIED_EPOCH)
            .remove(KEY_LAST_VERIFIED_WALL_EPOCH)
            .remove(KEY_LAST_VERIFIED_ELAPSED)
            .remove(KEY_RECHECK_BY_EPOCH)
            .remove(KEY_REAL_EXPIRES_AT_EPOCH)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "p2m_license_cache"
        private const val KEY_TOKEN = "rs256_token"
        private const val KEY_LICENSE = "license_key"
        private const val KEY_LAST_VERIFIED_EPOCH = "last_verified_epoch_sec"
        private const val KEY_LAST_VERIFIED_WALL_EPOCH = "last_verified_wall_epoch_sec"
        private const val KEY_LAST_VERIFIED_ELAPSED = "last_verified_elapsed_ms"
        private const val KEY_RECHECK_BY_EPOCH = "recheck_by_epoch_sec"
        private const val KEY_HIGH_WATER_EPOCH = "high_water_epoch_sec"
        private const val KEY_HIGH_WATER_ELAPSED = "high_water_elapsed_ms"
        private const val KEY_REAL_EXPIRES_AT_EPOCH = "real_expires_at_epoch_sec"
    }
}

private data class MonotonicClockSample(
    val nowEpochSec: Long,
    val lastVerifiedServerSec: Long,
    val elapsedMsSinceVerify: Long
)

class LicenseManager(
    private val context: Context?,
    private val storage: LicenseStorage,
    private val verifier: LicenseVerifierBackend,
    private val apiClient: LicenseApiClient,
    private val deviceIdProvider: () -> String,
    // Pre-Widevine device_id (24 hex). Only used to verify a token issued
    // before the unified Widevine device_id, so an existing VIP keeps its
    // real expiry / 5-minute post-expiry revoke offline until the next
    // online verify migrates the binding (legacy_device_id is sent then).
    private val legacyDeviceIdProvider: () -> String = { "" },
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
            // Resigned / tampered / unpinned APK: fail-closed, drop VIP cleanly without crashing
            runCatching {
                android.util.Log.w("KinoXCertGuard", "APK_SIGNATURE_BLOCKED:TAMPERED_RESIGNED")
            }
            verifier.resetState()
            updateState(
                _state.value.copy(
                    tier = LicenseTier.FREE,
                    status = LicenseStatus.TAMPERED_RESIGNED,
                    effectiveMask = 0,
                    rawMask = 0,
                    vipRemainingSec = 0L,
                    offlineRemainingSec = 0L,
                    signatureTrusted = false,
                    statusMessage = "Chữ ký APK không hợp lệ — đã khóa VIP về bản Free."
                )
            )
            return
        }
        runCatching {
            android.util.Log.i("KinoXCertGuard", "APK_SIGNATURE_VERIFIED:TRUSTED")
        }
        refreshOfflineState()
    }

    fun hasSavedKey(): Boolean = !storage.getKey().isNullOrBlank()

    /**
     * trustedNow (chống tua giờ): the only "now" license decisions may
     * use, in server-epoch seconds. It is the maximum of three lower
     * bounds, so no single clock manipulation can move it backwards
     * or freeze it:
     *  1. wall clock mapped through the server anchor
     *     (anchorServer + (wallNow - wallAtVerify));
     *  2. monotonic elapsedRealtime since verify — same boot:
     *     anchorServer + (elapsedNow - elapsedAtVerify); after a
     *     reboot elapsedRealtime restarted, so at least the whole
     *     boot elapsed has passed since verify:
     *     anchorServer + elapsedNow;
     *  3. the persisted high-water mark advanced by monotonic time
     *     since it was sampled (same formula as 2, anchored at the
     *     high-water sample). Pairing high-water with its elapsed
     *     sample keeps post-reboot trustedNow advancing exactly 1:1
     *     with real time; re-adding the full boot elapsed to an
     *     already-updated high-water on every sample compounded and
     *     revoked VIP early.
     * A wall clock rolled back before the verify moment (beyond
     * tolerance) fails closed with elapsed = -1 for the native guard.
     * A forward wall jump raises trustedNow/high-water and revokes
     * offline (fail-closed); only a fresh online server anchor resets
     * the high-water mark (see saveActivation.trustedServerAnchor).
     * Real expiry and the 5-minute post-expiry offline revoke are
     * always evaluated against this trustedNow, never the raw wall
     * clock.
     */
    private fun sampleMonotonicClock(): MonotonicClockSample {
        val anchorServerSec = LicenseConstants.normalizeEpochSec(storage.getLastVerifiedEpochSec())
        val anchorWallSec = LicenseConstants.normalizeEpochSec(storage.getLastVerifiedWallEpochSec())
        val anchorElapsedMs = storage.getLastVerifiedElapsedMs()
        val highWaterSec = LicenseConstants.normalizeEpochSec(storage.getHighWaterEpochSec())
        val highWaterElapsedMs = storage.getHighWaterElapsedMs()
        val nowWallSec = nowEpochSecProvider()
        val nowElapsedMs = elapsedMsProvider()

        if (anchorServerSec <= 0L) {
            return MonotonicClockSample(
                nowEpochSec = nowWallSec,
                lastVerifiedServerSec = 0L,
                elapsedMsSinceVerify = 0L
            )
        }

        val refWallSec = if (anchorWallSec > 0L) anchorWallSec else anchorServerSec
        if (nowWallSec + LicenseConstants.CLOCK_ROLLBACK_TOLERANCE_SEC < refWallSec) {
            // Wall clock rolled back before the verify moment: fail closed.
            return MonotonicClockSample(
                nowEpochSec = anchorServerSec - LicenseConstants.CLOCK_ROLLBACK_TOLERANCE_SEC - 60L,
                lastVerifiedServerSec = anchorServerSec,
                elapsedMsSinceVerify = -1L
            )
        }

        val wallMappedSec = anchorServerSec + (nowWallSec - refWallSec)
        val monotonicSec = when {
            anchorElapsedMs > 0L && nowElapsedMs >= anchorElapsedMs ->
                anchorServerSec + (nowElapsedMs - anchorElapsedMs) / 1000L
            anchorElapsedMs > 0L ->
                // Rebooted since verify: boot elapsed is a lower bound.
                anchorServerSec + nowElapsedMs / 1000L
            else -> anchorServerSec
        }
        val highWaterCandidateSec = when {
            highWaterSec <= 0L -> anchorServerSec
            highWaterElapsedMs > 0L && nowElapsedMs >= highWaterElapsedMs ->
                highWaterSec + (nowElapsedMs - highWaterElapsedMs) / 1000L
            highWaterElapsedMs > 0L ->
                // Rebooted since the high-water sample.
                highWaterSec + nowElapsedMs / 1000L
            else -> highWaterSec
        }
        val trustedNowSec = maxOf(
            wallMappedSec,
            monotonicSec,
            highWaterCandidateSec,
            anchorServerSec
        )
        storage.updateHighWaterEpochSec(trustedNowSec, nowElapsedMs)
        return MonotonicClockSample(
            nowEpochSec = trustedNowSec,
            lastVerifiedServerSec = anchorServerSec,
            elapsedMsSinceVerify = (trustedNowSec - anchorServerSec) * 1000L
        )
    }

    /**
     * Verify a signed token against the unified Widevine device_id first.
     * Only on DEVICE_MISMATCH retry with the legacy (pre-Widevine) id of
     * this same device: a token issued before the migration stays valid
     * offline with its original expiry/revoke behaviour instead of being
     * dropped to Free at update time. Every other status (EXPIRED,
     * OFFLINE_EXPIRED, LOCKED, WRONG_APP, invalid signature...) is final
     * and never retried, so expiry/revoke semantics are unchanged.
     */
    private fun verifyTokenWithLegacyFallback(
        jwtToken: String,
        deviceId: String,
        nowEpochSec: Long,
        lastVerifiedEpochSec: Long,
        elapsedMsSinceVerify: Long,
        recheckByEpochSec: Long
    ): NativeVerifyResult {
        val res = verifier.verifyRs256Token(
            jwtToken = jwtToken,
            deviceId = deviceId,
            appId = LicenseConstants.APP_ID,
            nowEpochSec = nowEpochSec,
            lastVerifiedEpochSec = lastVerifiedEpochSec,
            elapsedMsSinceVerify = elapsedMsSinceVerify,
            recheckByEpochSec = recheckByEpochSec
        )
        if (res.status != LicenseConstants.NATIVE_STATUS_DEVICE_MISMATCH) return res
        val legacyDeviceId = runCatching { legacyDeviceIdProvider() }.getOrDefault("").trim()
        if (legacyDeviceId.isEmpty() || legacyDeviceId == deviceId) return res
        return verifier.verifyRs256Token(
            jwtToken = jwtToken,
            deviceId = legacyDeviceId,
            appId = LicenseConstants.APP_ID,
            nowEpochSec = nowEpochSec,
            lastVerifiedEpochSec = lastVerifiedEpochSec,
            elapsedMsSinceVerify = elapsedMsSinceVerify,
            recheckByEpochSec = recheckByEpochSec
        )
    }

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
                    statusMessage = "Chữ ký APK không hợp lệ — đã khóa VIP về bản Free."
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

        val clock = sampleMonotonicClock()
        val recheckBySec = clampRecheckBy(
            LicenseConstants.normalizeEpochSec(storage.getRecheckByEpochSec()),
            clock.lastVerifiedServerSec
        )

        val res = verifyTokenWithLegacyFallback(
            jwtToken = token,
            deviceId = deviceId,
            nowEpochSec = clock.nowEpochSec,
            lastVerifiedEpochSec = clock.lastVerifiedServerSec,
            elapsedMsSinceVerify = clock.elapsedMsSinceVerify,
            recheckByEpochSec = recheckBySec
        )

        return applyVerifyResult(
            res, deviceId, savedKey, recheckBySec, clock.lastVerifiedServerSec,
            realExpiresAtEpochSec = LicenseConstants.normalizeEpochSec(storage.getRealExpiresAtEpochSec()),
            nowEpochSec = trustedNowSec(clock)
        )
    }

    /**
     * 60-second monotonic tick: queries native guard using server_time + elapsedRealtime
     * and updates UI VIP remaining time (auto-downgrading immediately on expiry / offline > 3d / rollback).
     */
    fun tickRemaining(): LicenseUiState {
        val cur = _state.value
        if (!verifier.isSignatureTrusted()) {
            return refreshOfflineState()
        }
        if (storage.getToken().isNullOrBlank()) {
            return cur
        }
        val clock = sampleMonotonicClock()
        val nowSec = trustedNowSec(clock)
        // Real expiry + 5 minutes is a hard revoke deadline, even when
        // the native token / 3-day offline ceiling is still running.
        if (isBeyondPostExpiryGrace(storage.getRealExpiresAtEpochSec(), nowSec) ||
            isBeyondPostExpiryGrace(cur.expiresAtEpochSec, nowSec)
        ) {
            return refreshOfflineState()
        }
        val live = verifier.evaluateLiveStatus(clock.nowEpochSec, clock.elapsedMsSinceVerify)
        if (live.isVipActive) {
            // vipRemainingSec is the REAL entitlement remaining (from the
            // server expiry in state), not the native token remaining:
            // the token may stop at the 3-day offline cap (30-day key)
            // or run past a sooner real expiry (then only the 5-minute
            // post-expiry grace remains). Offline remaining stays the
            // separate native value.
            val displayVipRemainingSec = if (cur.expiresAtEpochSec > 0L) {
                effectiveRemainingSec(cur.expiresAtEpochSec, nowSec)
            } else {
                live.vipRemainingSec
            }
            val inPostExpiryGrace = cur.expiresAtEpochSec > 0L && nowSec >= cur.expiresAtEpochSec
            return updateState(
                cur.copy(
                    tier = LicenseTier.VIP,
                    status = LicenseStatus.ACTIVE,
                    effectiveMask = live.effectiveMask,
                    vipRemainingSec = displayVipRemainingSec,
                    offlineRemainingSec = live.offlineRemainingSec,
                    serverTimeAnchorSec = clock.lastVerifiedServerSec,
                    signatureTrusted = true,
                    statusMessage = if (inPostExpiryGrace) {
                        "Key đã hết hạn — offline thêm tối đa 5 phút, còn ${formatVipRemaining(displayVipRemainingSec)} rồi về Free."
                    } else {
                        "VIP KinoX còn ${formatVipRemaining(displayVipRemainingSec)}"
                    }
                )
            )
        }
        return refreshOfflineState()
    }

    /**
     * Starts the 60-second UI/license remaining ticker on the given scope.
     */
    fun startVipTicker(
        scope: CoroutineScope,
        intervalMs: Long = LicenseConstants.VIP_TICKER_INTERVAL_MS
    ): Job = scope.launch {
        tickRemaining()
        while (isActive) {
            delay(intervalMs)
            tickRemaining()
        }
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
                    vipRemainingSec = 0L,
                    offlineRemainingSec = 0L,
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
                // Keep offline grace if still within 3-day monotonic ceiling; downgrade smoothly if exceeded
                val offlineState = refreshOfflineState()
                updateState(
                    offlineState.copy(
                        isBusy = false,
                        statusMessage = if (offlineState.isVip) {
                            "Offline • VIP còn ${formatVipRemaining(offlineState.vipRemainingSec)} (offline ${formatOfflineRemaining(offlineState.offlineRemainingSec)})"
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

    /** Direct native check (UI/Kotlin never unlocks VIP without native approval). */
    fun isVipActiveNow(): Boolean {
        if (!verifier.isSignatureTrusted()) return false
        val clock = sampleMonotonicClock()
        if (isBeyondPostExpiryGrace(storage.getRealExpiresAtEpochSec(), trustedNowSec(clock)) ||
            isBeyondPostExpiryGrace(_state.value.expiresAtEpochSec, trustedNowSec(clock))
        ) {
            // Real expiry + 5m passed: revoke even if native token lives on.
            refreshOfflineState()
            return false
        }
        val active = verifier.isVipActive(clock.nowEpochSec, clock.elapsedMsSinceVerify)
        if (!active && _state.value.isVip) {
            refreshOfflineState()
        }
        return active
    }

    /** Native mask gate check: Kotlin NEVER grants feature access without native approval. */
    fun hasFeature(bitMask: Int): Boolean {
        if (!verifier.isSignatureTrusted()) return false
        val clock = sampleMonotonicClock()
        if (isBeyondPostExpiryGrace(storage.getRealExpiresAtEpochSec(), trustedNowSec(clock)) ||
            isBeyondPostExpiryGrace(_state.value.expiresAtEpochSec, trustedNowSec(clock))
        ) {
            // Real expiry + 5m passed: revoke even if native token lives on.
            refreshOfflineState()
            return false
        }
        val allowed = verifier.checkVipFeatureAllowed(bitMask, clock.nowEpochSec, clock.elapsedMsSinceVerify)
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

    /**
     * trustedNow for a sampled clock: sampleMonotonicClock already
     * resolved wall/monotonic/high-water into one server-epoch "now"
     * (see its doc). Real-expiry and 5-minute post-expiry revoke
     * checks must use this, never System.currentTimeMillis directly.
     */
    private fun trustedNowSec(clock: MonotonicClockSample): Long = clock.nowEpochSec

    /** True once real expiry + 5-minute offline grace has fully passed. */
    private fun isBeyondPostExpiryGrace(realExpiresAtSec: Long, nowSec: Long): Boolean {
        val expSec = LicenseConstants.normalizeEpochSec(realExpiresAtSec)
        return expSec > 0L &&
            nowSec >= expSec + LicenseConstants.POST_EXPIRY_OFFLINE_GRACE_SEC
    }

    /**
     * Entitlement remaining for display/isVip: time to the real expiry,
     * then only the remaining post-expiry grace (never token time).
     */
    private fun effectiveRemainingSec(expiresAtSec: Long, nowSec: Long): Long = when {
        expiresAtSec <= 0L -> 0L
        nowSec < expiresAtSec -> expiresAtSec - nowSec
        else -> (expiresAtSec + LicenseConstants.POST_EXPIRY_OFFLINE_GRACE_SEC - nowSec)
            .coerceAtLeast(0L)
    }

    /** Offline recheck deadline: (anchor, anchor + 3d]; anything else
     *  (missing, already passed, or the real expiry sent by mistake)
     *  falls back to anchor + 3-day offline ceiling. */
    private fun clampRecheckBy(recheckBySec: Long, anchorServerSec: Long): Long {
        if (anchorServerSec <= 0L) return recheckBySec.coerceAtLeast(0L)
        val ceiling = anchorServerSec + LicenseConstants.OFFLINE_GRACE_MAX_SEC
        return if (recheckBySec in (anchorServerSec + 1)..ceiling) recheckBySec else ceiling
    }

    private fun handleApiResult(
        apiResult: LicenseApiResult,
        key: String,
        deviceId: String
    ): LicenseUiState {
        return when (apiResult) {
            is LicenseApiResult.Success -> {
                val nowWallSec = nowEpochSecProvider()
                val anchorServerSec = apiResult.serverTimeEpochSec
                    ?.let { LicenseConstants.normalizeEpochSec(it) } ?: nowWallSec
                val nowElapsedMs = elapsedMsProvider()
                // Recheck/offline deadline is its own value, clamped to the
                // 3-day ceiling; it is never the real key expiry.
                val recheckBy = clampRecheckBy(
                    apiResult.recheckByEpochSec?.let { LicenseConstants.normalizeEpochSec(it) } ?: 0L,
                    anchorServerSec
                )
                val verifyRes = verifyTokenWithLegacyFallback(
                    jwtToken = apiResult.rs256Token,
                    deviceId = deviceId,
                    nowEpochSec = anchorServerSec,
                    lastVerifiedEpochSec = anchorServerSec,
                    elapsedMsSinceVerify = 0L,
                    recheckByEpochSec = recheckBy
                )
                // Real expiry from the server (expires_at) is authoritative
                // in both directions; signed token exp is fallback only
                // when the server sent no real expiry. Never max() them:
                // that would extend a soon-expiring key to the token /
                // 3-day offline cap instead of real expiry + 5 minutes.
                val realExpiresAtSec =
                    apiResult.expiresAtEpochSec?.let { LicenseConstants.normalizeEpochSec(it) }
                        ?.takeIf { it > 0L }
                        ?: LicenseConstants.normalizeEpochSec(verifyRes.expiryEpochSec)
                val stillEntitled = realExpiresAtSec > anchorServerSec &&
                    (verifyRes.rawMask and LicenseConstants.KINOX_MASK) != 0 &&
                    verifyRes.status in setOf(
                        LicenseConstants.NATIVE_STATUS_EXPIRED,
                        LicenseConstants.NATIVE_STATUS_OFFLINE_EXPIRED
                    )
                if (verifyRes.status == LicenseConstants.NATIVE_STATUS_ACTIVE || stillEntitled) {
                    // Save even when the (offline-capped) token already
                    // lapsed but the real key is still valid, so background
                    // online reverify can restore VIP instead of dropping
                    // the user to Free with no saved key.
                    storage.saveActivation(
                        token = apiResult.rs256Token,
                        key = key,
                        verifiedEpochSec = anchorServerSec,
                        verifiedElapsedMs = nowElapsedMs,
                        recheckByEpochSec = recheckBy,
                        verifiedWallEpochSec = nowWallSec,
                        trustedServerAnchor = apiResult.serverTimeEpochSec != null
                    )
                    storage.saveRealExpiresAtEpochSec(realExpiresAtSec)
                }
                // If WRONG_APP or invalid signature, never save key/token
                applyVerifyResult(
                    verifyRes, deviceId, key, recheckBy, anchorServerSec,
                    realExpiresAtEpochSec = realExpiresAtSec,
                    nowEpochSec = anchorServerSec
                )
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
                        vipRemainingSec = if (mustDrop) 0L else _state.value.vipRemainingSec,
                        offlineRemainingSec = if (mustDrop) 0L else _state.value.offlineRemainingSec,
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
        recheckBySec: Long,
        serverAnchorSec: Long,
        realExpiresAtEpochSec: Long = 0L,
        nowEpochSec: Long = serverAnchorSec
    ): LicenseUiState {
        val masked = maskKey(key)
        // Displayed expiry/remaining always come from the real server
        // expiry when known; the signed token exp is fallback only. The
        // token may stop at the 3-day offline cap (30-day key) or run
        // past a sooner real expiry — neither may move the real expiry.
        // Native status still gates features, and real expiry + 5
        // minutes hard-revokes VIP even if native is still ACTIVE.
        val displayExpiresAtSec =
            LicenseConstants.normalizeEpochSec(realExpiresAtEpochSec).takeIf { it > 0L }
                ?: LicenseConstants.normalizeEpochSec(res.expiryEpochSec)
        val realRemainingSec = (displayExpiresAtSec - nowEpochSec).coerceAtLeast(0L)
        val stillEntitled = displayExpiresAtSec > nowEpochSec
        val beyondPostExpiryGrace = isBeyondPostExpiryGrace(displayExpiresAtSec, nowEpochSec)
        val inPostExpiryGrace = !stillEntitled && !beyondPostExpiryGrace && displayExpiresAtSec > 0L
        fun expiredState() = LicenseUiState(
            tier = LicenseTier.FREE,
            status = LicenseStatus.EXPIRED,
            effectiveMask = 0,
            rawMask = res.rawMask,
            expiresAtEpochSec = displayExpiresAtSec,
            recheckByEpochSec = recheckBySec,
            serverTimeAnchorSec = serverAnchorSec,
            vipRemainingSec = 0L,
            offlineRemainingSec = 0L,
            deviceId = deviceId,
            maskedKey = masked,
            isBusy = false,
            statusMessage = "Key VIP đã hết hạn — đã chuyển về bản Free.",
            signatureTrusted = true
        )
        val next = when (res.status) {
            LicenseConstants.NATIVE_STATUS_ACTIVE -> if (beyondPostExpiryGrace) {
                expiredState()
            } else {
                val remainingSec = if (displayExpiresAtSec > 0L) {
                    effectiveRemainingSec(displayExpiresAtSec, nowEpochSec)
                } else {
                    res.vipRemainingSec
                }
                LicenseUiState(
                    tier = LicenseTier.VIP,
                    status = LicenseStatus.ACTIVE,
                    effectiveMask = res.effectiveMask,
                    rawMask = res.rawMask,
                    expiresAtEpochSec = displayExpiresAtSec,
                    recheckByEpochSec = recheckBySec,
                    serverTimeAnchorSec = serverAnchorSec,
                    vipRemainingSec = remainingSec,
                    offlineRemainingSec = res.offlineRemainingSec,
                    deviceId = deviceId,
                    maskedKey = masked,
                    isBusy = false,
                    statusMessage = if (inPostExpiryGrace) {
                        "Key đã hết hạn — offline thêm tối đa 5 phút, còn ${formatVipRemaining(remainingSec)} rồi về Free."
                    } else {
                        "VIP KinoX còn ${formatVipRemaining(remainingSec)}"
                    },
                    signatureTrusted = true
                )
            }
            LicenseConstants.NATIVE_STATUS_EXPIRED -> if (stillEntitled) {
                // Signed token hit its offline-capped exp but the real key
                // expiry is still in the future: this is the 3-day offline
                // ceiling, NOT key expiry. Keep real remaining on display;
                // features stay gated by native until online reverify.
                LicenseUiState(
                    tier = LicenseTier.FREE,
                    status = LicenseStatus.OFFLINE_GRACE_EXCEEDED,
                    effectiveMask = 0,
                    rawMask = res.rawMask,
                    expiresAtEpochSec = displayExpiresAtSec,
                    recheckByEpochSec = recheckBySec,
                    serverTimeAnchorSec = serverAnchorSec,
                    vipRemainingSec = realRemainingSec,
                    offlineRemainingSec = 0L,
                    deviceId = deviceId,
                    maskedKey = masked,
                    isBusy = false,
                    statusMessage = "VIP còn ${formatVipRemaining(realRemainingSec)} — quá trần offline 3 ngày, kết nối mạng để đồng bộ khôi phục VIP (chưa hết hạn thật).",
                    signatureTrusted = true
                )
            } else {
                // Native token expired at/after the real expiry. The
                // 5-minute grace is a ceiling, not an extension past a
                // native token that already ended: Free now.
                expiredState()
            }
            LicenseConstants.NATIVE_STATUS_OFFLINE_EXPIRED -> if (beyondPostExpiryGrace) {
                // Past real expiry + 5m the key itself is done; do not
                // report the 3-day offline ceiling / online recovery.
                expiredState()
            } else LicenseUiState(
                tier = LicenseTier.FREE,
                status = LicenseStatus.OFFLINE_GRACE_EXCEEDED,
                effectiveMask = 0,
                rawMask = res.rawMask,
                expiresAtEpochSec = displayExpiresAtSec,
                recheckByEpochSec = recheckBySec,
                serverTimeAnchorSec = serverAnchorSec,
                vipRemainingSec = realRemainingSec,
                offlineRemainingSec = 0L,
                deviceId = deviceId,
                maskedKey = masked,
                isBusy = false,
                statusMessage = when {
                    stillEntitled ->
                        "VIP còn ${formatVipRemaining(realRemainingSec)} — quá trần offline 3 ngày hoặc lệch giờ, kết nối mạng để đồng bộ khôi phục VIP (chưa hết hạn thật)."
                    inPostExpiryGrace ->
                        "Key đã hết hạn và quá trần offline — đã hạ về Free."
                    else ->
                        "Quá trần offline 3 ngày hoặc lệch giờ — đã hạ về Free. Có mạng sẽ tự khôi phục VIP."
                },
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
                statusMessage = "Chữ ký APK không hợp lệ — đã khóa VIP về bản Free.",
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
                statusMessage = "Token RS256 không hợp lệ — đang dùng bản Free.",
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
                            packageName = appCtx.packageName,
                            legacyDeviceIdProvider = { DeviceIdProvider.getLegacyDeviceId(appCtx) }
                        ),
                        deviceIdProvider = { DeviceIdProvider.getDeviceId(appCtx) },
                        legacyDeviceIdProvider = { DeviceIdProvider.getLegacyDeviceId(appCtx) }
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

        fun formatVipRemaining(seconds: Long): String {
            if (seconds <= 0L) return "0m"
            val totalMins = seconds / 60L
            if (totalMins <= 0L) return "<1m"
            val days = totalMins / (24L * 60L)
            val remHours = (totalMins % (24L * 60L)) / 60L
            val remMins = totalMins % 60L
            return when {
                days > 0L -> "${days}d ${remHours}h ${remMins}m"
                remHours > 0L -> "${remHours}h ${remMins}m"
                else -> "${remMins}m"
            }
        }

        fun formatOfflineRemaining(seconds: Long): String {
            if (seconds <= 0L) return "0h"
            val totalMins = seconds / 60L
            val hours = totalMins / 60L
            val days = hours / 24L
            val remHours = hours % 24L
            val remMins = totalMins % 60L
            return when {
                days > 0L -> "${days}d ${remHours}h"
                hours > 0L -> "${hours}h ${remMins}m"
                else -> "${remMins.coerceAtLeast(1L)}m"
            }
        }
    }
}
