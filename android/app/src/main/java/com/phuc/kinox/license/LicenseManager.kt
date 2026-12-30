package com.phuc.kinox.license

import com.phuc.kinox.BuildConfig
import android.content.Context
import android.os.SystemClock
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import android.provider.Settings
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
    // Derived flag only: LicenseManager never trusts a stored/copied
    // state. Every producer (init/restore, ticker, isVipActiveNow,
    // hasFeature) re-derives this from the verified token + real
    // server expiry + trustedNow + tombstone before publishing.
    // expiresAtEpochSec is the REAL expiry; 0 (unknown/legacy) can
    // never be VIP -- there is no token-exp/86400 fallback.
    val isVip: Boolean
        get() = tier == LicenseTier.VIP &&
            status == LicenseStatus.ACTIVE &&
            signatureTrusted &&
            expiresAtEpochSec > 0L &&
            vipRemainingSec > 0L &&
            (effectiveMask and LicenseConstants.KINOX_MASK) != 0

    fun hasFeature(bitMask: Int): Boolean {
        if (!isVip) return false
        val req = bitMask and LicenseConstants.KINOX_MASK
        return req != 0 && (effectiveMask and req) == req
    }
}

interface LicenseStorage {
    // A cache is entitled only after this build has verified the server's
    // real expiry. The clock independently checks the current boot.
    fun isVerifiedCacheCurrent(): Boolean
    fun invalidateVerifiedCache()
    fun markVerifiedCacheCurrent() {}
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
    fun getCurrentBootCount(): Int = -1
    fun getVerifiedBootCount(): Int = -1
    fun getHighWaterBootCount(): Int = getVerifiedBootCount()
    fun updateHighWaterEpochSec(epochSec: Long, elapsedMs: Long = 0L) {}
    /** Real server entitlement expiry (epoch sec), separate from the
     *  signed token exp which may be capped at the 3-day offline window. */
    fun getRealExpiresAtEpochSec(): Long = 0L
    fun saveRealExpiresAtEpochSec(epochSec: Long) {}
    /**
     * Anti-resurrection tombstone. Once a key is EXPIRED/LOCKED
     * (online verdict, or offline past real expiry + 300s), the dead
     * real expiry + revocation time persist across clearLicense(),
     * restart and reboot. An old token/state/auto-reverify can never
     * reopen VIP; only a fresh server ACTIVE whose real expiry is
     * > the tombstone dead expiry and > server_time clears it
     * (LOCKED tombstones carry dead expiry 0, so a server-side
     * unlock with the same expiry can reopen -- but only online).
     */
    fun getRevokedRealExpiresAtEpochSec(): Long = 0L
    fun getRevokedAtEpochSec(): Long = 0L
    fun getRevokedLocked(): Boolean = false
    fun saveRevocation(
        revokedRealExpiresAtEpochSec: Long,
        revokedAtEpochSec: Long,
        locked: Boolean = false
    ) {}
    fun clearRevocation() {}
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
    fun saveVerifiedActivation(
        token: String, key: String, serverSec: Long, elapsedMs: Long,
        recheckBySec: Long, wallSec: Long, realExpirySec: Long, trustedServerAnchor: Boolean
    ): Boolean {
        saveActivation(token, key, serverSec, elapsedMs, recheckBySec, wallSec, trustedServerAnchor)
        saveRealExpiresAtEpochSec(realExpirySec)
        clearRevocation()
        markVerifiedCacheCurrent()
        return true
    }
    fun clear()
}

class SharedPrefsLicenseStorage(context: Context) : LicenseStorage {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val appContext = context.applicationContext

    // A process cannot survive reboot; avoid a Settings IPC on each feature gate.
    private val bootCount: Int by lazy {
        runCatching {
            Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
    }

    private var verifiedInProcess = false
    override fun getCurrentBootCount(): Int = bootCount
    override fun getVerifiedBootCount(): Int = prefs.getInt(KEY_BOOT_COUNT, -1)
    // Old builds only advanced this pair on the verification boot.
    override fun getHighWaterBootCount(): Int =
        prefs.getInt(KEY_HIGH_WATER_BOOT_COUNT, getVerifiedBootCount())

    override fun isVerifiedCacheCurrent(): Boolean =
        prefs.getInt(KEY_CACHE_VERSION, 0) == CACHE_VERSION &&
            ((bootCount >= 0 && getVerifiedBootCount() >= 0) || verifiedInProcess)

    override fun invalidateVerifiedCache() {
        // Retain the entered key for manual online reverify, never the
        // authority of the cached token. This also fixes legacy 23hxx.
        verifiedInProcess = false
        prefs.edit().remove(KEY_CACHE_VERSION).commit()
    }

    override fun saveVerifiedActivation(
        token: String, key: String, serverSec: Long, elapsedMs: Long,
        recheckBySec: Long, wallSec: Long, realExpirySec: Long, trustedServerAnchor: Boolean
    ): Boolean {
        val nextHighWater = if (trustedServerAnchor) serverSec else maxOf(getHighWaterEpochSec(), serverSec)
        val committed = prefs.edit()
            .putString(KEY_TOKEN, token)
            .putString(KEY_LICENSE, key)
            .putLong(KEY_LAST_VERIFIED_EPOCH, serverSec)
            .putLong(KEY_LAST_VERIFIED_ELAPSED, elapsedMs)
            .putLong(KEY_LAST_VERIFIED_WALL_EPOCH, wallSec)
            .putLong(KEY_HIGH_WATER_EPOCH, nextHighWater)
            .putLong(KEY_HIGH_WATER_ELAPSED, elapsedMs)
            .putLong(KEY_RECHECK_BY_EPOCH, recheckBySec)
            .putLong(KEY_REAL_EXPIRES_AT_EPOCH, realExpirySec)
            .remove(KEY_REVOKED_REAL_EXPIRES_AT_EPOCH)
            .remove(KEY_REVOKED_AT_EPOCH)
            .remove(KEY_REVOKED_LOCKED)
            .putInt(KEY_CACHE_VERSION, CACHE_VERSION)
            .putInt(KEY_BOOT_COUNT, bootCount)
            .putInt(KEY_HIGH_WATER_BOOT_COUNT, bootCount)
            .commit()
        verifiedInProcess = committed
        return committed
    }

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
    override fun getRevokedRealExpiresAtEpochSec(): Long =
        LicenseConstants.normalizeEpochSec(prefs.getLong(KEY_REVOKED_REAL_EXPIRES_AT_EPOCH, 0L))
    override fun getRevokedAtEpochSec(): Long =
        LicenseConstants.normalizeEpochSec(prefs.getLong(KEY_REVOKED_AT_EPOCH, 0L))
    override fun getRevokedLocked(): Boolean = prefs.getBoolean(KEY_REVOKED_LOCKED, false)

    override fun saveRevocation(
        revokedRealExpiresAtEpochSec: Long,
        revokedAtEpochSec: Long,
        locked: Boolean
    ) {
        // Monotonic merge: a tombstone never moves backwards.
        prefs.edit()
            .putLong(
                KEY_REVOKED_REAL_EXPIRES_AT_EPOCH,
                maxOf(
                    getRevokedRealExpiresAtEpochSec(),
                    LicenseConstants.normalizeEpochSec(revokedRealExpiresAtEpochSec)
                )
            )
            .putLong(
                KEY_REVOKED_AT_EPOCH,
                maxOf(
                    getRevokedAtEpochSec(),
                    LicenseConstants.normalizeEpochSec(revokedAtEpochSec)
                )
            )
            .putBoolean(KEY_REVOKED_LOCKED, getRevokedLocked() || locked)
            .commit()
    }

    override fun clearRevocation() {
        prefs.edit()
            .remove(KEY_REVOKED_REAL_EXPIRES_AT_EPOCH)
            .remove(KEY_REVOKED_AT_EPOCH)
            .remove(KEY_REVOKED_LOCKED)
            .apply()
    }

    override fun saveRealExpiresAtEpochSec(epochSec: Long) {
        if (epochSec > 0L) {
            prefs.edit()
                .putLong(KEY_REAL_EXPIRES_AT_EPOCH, LicenseConstants.normalizeEpochSec(epochSec))
                .apply()
        }
    }

    override fun updateHighWaterEpochSec(epochSec: Long, elapsedMs: Long) {
        val normalized = LicenseConstants.normalizeEpochSec(epochSec)
        val old = getHighWaterEpochSec()
        val bootChanged = getHighWaterBootCount() != bootCount
        // Never reset the monotonic subsecond remainder on redundant samples.
        if (normalized > old || (bootChanged && normalized == old)) {
            val editor = prefs.edit()
                .putLong(KEY_HIGH_WATER_EPOCH, normalized)
                .putLong(KEY_HIGH_WATER_ELAPSED, elapsedMs)
                .putInt(KEY_HIGH_WATER_BOOT_COUNT, bootCount)
            // Rebase the persisted pair atomically at startup. Within the
            // same boot, normal asynchronous prefs checkpoints avoid disk
            // fsync on every ticker/sample.
            if (bootChanged) editor.commit() else editor.apply()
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
            .remove(KEY_CACHE_VERSION)
            .putString(KEY_LICENSE, key)
            .putLong(KEY_LAST_VERIFIED_EPOCH, verifiedSec)
            .putLong(KEY_LAST_VERIFIED_WALL_EPOCH, LicenseConstants.normalizeEpochSec(verifiedWallEpochSec))
            .putLong(KEY_LAST_VERIFIED_ELAPSED, verifiedElapsedMs)
            .putLong(KEY_RECHECK_BY_EPOCH, LicenseConstants.normalizeEpochSec(recheckByEpochSec))
            .putLong(KEY_HIGH_WATER_EPOCH, nextHighWater)
            .putLong(KEY_HIGH_WATER_ELAPSED, verifiedElapsedMs)
            .putInt(KEY_HIGH_WATER_BOOT_COUNT, bootCount)
            .apply()
    }

    override fun clear() {
        // High-water pair and the revocation tombstone intentionally
        // kept: they are the anti-rollback / anti-resurrection floors
        // and must survive clearing the key, restart and reboot.
        prefs.edit()
            .remove(KEY_TOKEN)
            .remove(KEY_CACHE_VERSION)
            .remove(KEY_BOOT_COUNT)
            .remove(KEY_LICENSE)
            .remove(KEY_LAST_VERIFIED_EPOCH)
            .remove(KEY_LAST_VERIFIED_WALL_EPOCH)
            .remove(KEY_LAST_VERIFIED_ELAPSED)
            .remove(KEY_RECHECK_BY_EPOCH)
            .remove(KEY_REAL_EXPIRES_AT_EPOCH)
            .apply()
    }

    companion object {
        private const val CACHE_VERSION = 3
        private const val KEY_CACHE_VERSION = "verified_cache_version"
        private const val KEY_BOOT_COUNT = "verified_boot_count"
        private const val KEY_HIGH_WATER_BOOT_COUNT = "high_water_boot_count"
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
        private const val KEY_REVOKED_REAL_EXPIRES_AT_EPOCH = "revoked_real_expires_at_epoch_sec"
        private const val KEY_REVOKED_AT_EPOCH = "revoked_at_epoch_sec"
        private const val KEY_REVOKED_LOCKED = "revoked_locked"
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
                if (BuildConfig.DEBUG) android.util.Log.w("KinoXCertGuard", "APK_SIGNATURE_BLOCKED:TAMPERED_RESIGNED")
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
            if (BuildConfig.DEBUG) android.util.Log.i("KinoXCertGuard", "APK_SIGNATURE_VERIFIED:TRUSTED")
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
    @Synchronized
    private fun sampleMonotonicClock(persistHighWater: Boolean = true): MonotonicClockSample {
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
        val currentBoot = storage.getCurrentBootCount()
        val verifiedBoot = storage.getVerifiedBootCount()
        val highWaterBoot = storage.getHighWaterBootCount()
        val explicitBoot = currentBoot >= 0 && verifiedBoot >= 0 && highWaterBoot >= 0
        val verifyRebooted = if (explicitBoot) currentBoot != verifiedBoot else nowElapsedMs < anchorElapsedMs
        val highWaterRebooted = if (explicitBoot) currentBoot != highWaterBoot else nowElapsedMs < highWaterElapsedMs

        if (explicitBoot && (currentBoot < verifiedBoot || currentBoot < highWaterBoot ||
                (!verifyRebooted && nowElapsedMs < anchorElapsedMs) ||
                (!highWaterRebooted && nowElapsedMs < highWaterElapsedMs))) {
            return MonotonicClockSample(anchorServerSec - LicenseConstants.CLOCK_ROLLBACK_TOLERANCE_SEC - 60L,
                anchorServerSec, -1L)
        }
        val monotonicSec = anchorServerSec +
            (if (verifyRebooted) nowElapsedMs else (nowElapsedMs - anchorElapsedMs).coerceAtLeast(0L)) / 1000L
        val highWaterCandidateSec = if (highWaterSec <= 0L) anchorServerSec else highWaterSec +
            (if (highWaterRebooted) nowElapsedMs else (nowElapsedMs - highWaterElapsedMs).coerceAtLeast(0L)) / 1000L
        // After a boot, a wall clock well behind the persisted floor plus this
        // boot's uptime is suspect. Keep the key, require online recovery.
        if (explicitBoot && highWaterRebooted &&
            wallMappedSec + LicenseConstants.CLOCK_ROLLBACK_TOLERANCE_SEC < highWaterCandidateSec) {
            return MonotonicClockSample(anchorServerSec - LicenseConstants.CLOCK_ROLLBACK_TOLERANCE_SEC - 60L,
                anchorServerSec, -1L)
        }
        val trustedNowSec = maxOf(
            wallMappedSec,
            monotonicSec,
            highWaterCandidateSec,
            anchorServerSec
        )
        if (persistHighWater) storage.updateHighWaterEpochSec(trustedNowSec, nowElapsedMs)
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
                if (hasTombstone()) {
                    tombstoneState(deviceId, maskKey(savedKey))
                } else {
                    LicenseUiState(
                        tier = LicenseTier.FREE,
                        status = LicenseStatus.UNACTIVATED,
                        deviceId = deviceId,
                        signatureTrusted = true,
                        statusMessage = "Đang dùng bản Free"
                    )
                }
            )
        }
        // Anti-resurrection: a persisted tombstone blocks every
        // offline path, whatever the old token/state/clock says.
        // Only handleApiResult may clear it, on a fresh server
        // ACTIVE with a newer real expiry.
        if (hasTombstone()) {
            verifier.resetState()
            return updateState(tombstoneState(deviceId, maskKey(savedKey)))
        }
        if (!storage.isVerifiedCacheCurrent()) {
            verifier.resetState()
            return updateState(needRealExpirySyncState(deviceId, maskKey(savedKey)).copy(
                statusMessage = "Cần đồng bộ VIP online để xác nhận thời hạn đã lưu."
            ))
        }
        // Legacy install with no known REAL expiry: fail closed.
        // The signed token exp (e.g. an old 86400s/1-day token) is
        // NOT the entitlement expiry and must never grant or display
        // VIP. Keep token/key so online reverify can sync the real
        // expiry and restore VIP legitimately.
        if (LicenseConstants.normalizeEpochSec(storage.getRealExpiresAtEpochSec()) <= 0L) {
            verifier.resetState()
            return updateState(needRealExpirySyncState(deviceId, maskKey(savedKey)))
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
        // Never trust the previously published state: re-derive from
        // storage (token + real expiry + tombstone) + trustedNow.
        if (!verifier.isSignatureTrusted()) {
            return refreshOfflineState()
        }
        if (storage.getToken().isNullOrBlank() || hasTombstone() || !storage.isVerifiedCacheCurrent()) {
            return refreshOfflineState()
        }
        val realExpiresAtSec =
            LicenseConstants.normalizeEpochSec(storage.getRealExpiresAtEpochSec())
        if (realExpiresAtSec <= 0L) {
            return refreshOfflineState()
        }
        val clock = sampleMonotonicClock()
        val nowSec = trustedNowSec(clock)
        // Hard deadline is min(token exp / recheck / 3-day offline
        // cap [native], real expiry + 300s [here]). Past real+300
        // refreshOfflineState revokes and persists the tombstone.
        if (isBeyondPostExpiryGrace(realExpiresAtSec, nowSec)) {
            return refreshOfflineState()
        }
        val live = verifier.evaluateLiveStatus(clock.nowEpochSec, clock.elapsedMsSinceVerify)
        if (live.isVipActive) {
            val cur = _state.value
            if (!cur.isVip) return refreshOfflineState()
            // vipRemainingSec is the REAL entitlement remaining, never
            // the native token remaining: the token may stop at the
            // 3-day offline cap (30-day key) or run past a sooner real
            // expiry (then only the 5-minute grace remains). Offline
            // remaining stays the separate native value.
            val displayVipRemainingSec = effectiveRemainingSec(realExpiresAtSec, nowSec)
            if (displayVipRemainingSec <= 0L) {
                return refreshOfflineState()
            }
            val inPostExpiryGrace = nowSec >= realExpiresAtSec
            return updateState(
                cur.copy(
                    expiresAtEpochSec = realExpiresAtSec,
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

    suspend fun activateKey(rawKey: String): LicenseUiState = onlineRecoveryMutex.withLock {
        try { activateKeyLocked(rawKey) }
        finally { _state.update { it.copy(isBusy = false) } }
    }

    private suspend fun activateKeyLocked(rawKey: String): LicenseUiState {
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

    private val onlineRecoveryMutex = Mutex()
    private var lastRecoveryMs: Long? = null

    /** One request at a time across startup, connectivity changes and periodic recovery. */
    suspend fun recoverOnlineIfNeeded(force: Boolean = false): LicenseUiState = onlineRecoveryMutex.withLock {
        if (!hasSavedKey() || !verifier.isSignatureTrusted()) return@withLock _state.value
        val current = _state.value
        if (current.isBusy || (!force && current.isVip && current.offlineRemainingSec > 15 * 60L))
            return@withLock current
        val cm = context?.getSystemService(ConnectivityManager::class.java)
        if (context != null && cm?.getNetworkCapabilities(cm.activeNetwork)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true)
            return@withLock current
        val now = elapsedMsProvider()
        val last = lastRecoveryMs
        if (last != null && now >= last && now - last < 60_000L) return@withLock current
        lastRecoveryMs = now
        try { reverifyOnlineLocked() }
        finally { _state.update { it.copy(isBusy = false) } }
    }

    suspend fun reverifyOnline(): LicenseUiState = onlineRecoveryMutex.withLock {
        try { reverifyOnlineLocked() }
        finally { _state.update { it.copy(isBusy = false) } }
    }

    private suspend fun reverifyOnlineLocked(): LicenseUiState {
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
        if (storage.getKey().orEmpty().trim() != savedKey) return refreshOfflineState()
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
        // storage.clear() keeps the tombstone + high-water floors.
        storage.clear()
        verifier.resetState()
        updateState(
            if (hasTombstone()) {
                tombstoneState(deviceIdProvider(), "")
                    .copy(statusMessage = "Đã xóa key — chuyển về bản Free.")
            } else {
                LicenseUiState(
                    tier = LicenseTier.FREE,
                    status = LicenseStatus.UNACTIVATED,
                    deviceId = deviceIdProvider(),
                    signatureTrusted = verifier.isSignatureTrusted(),
                    statusMessage = "Đã xóa key — chuyển về bản Free."
                )
            }
        )
    }

    /**
     * Direct check, re-derived on every call from token verify +
     * real expiry + trustedNow + tombstone (never from a stored
     * isVip/state), then confirmed by the native guard.
     */
    fun isVipActiveNow(): Boolean {
        if (!verifier.isSignatureTrusted()) return false
        if (!refreshOfflineState().isVip) return false
        val clock = sampleMonotonicClock()
        return verifier.isVipActive(clock.nowEpochSec, clock.elapsedMsSinceVerify)
    }

    /** Native mask gate check: Kotlin NEVER grants feature access without native approval. */
    fun hasFeature(bitMask: Int): Boolean {
        if (!verifier.isSignatureTrusted()) return false
        if (!refreshOfflineState().isVip) return false
        val clock = sampleMonotonicClock()
        return verifier.checkVipFeatureAllowed(
            bitMask, clock.nowEpochSec, clock.elapsedMsSinceVerify
        )
    }

    fun hasBypassProxyRelay(): Boolean = hasFeature(LicenseConstants.BIT_BYPASS_PROXY_RELAY)
    fun hasGlassTransparency(): Boolean = hasFeature(LicenseConstants.BIT_GLASS_TRANSPARENCY)
    fun hasFullAdBlock(): Boolean = hasFeature(LicenseConstants.BIT_FULL_ADBLOCK)

    /**
     * WebView request hot path: use only a previously verified entitlement plus the
     * current trusted clock and native mask. No RSA verification or prefs writes
     * on each image/script/segment. The independent process ticker persists expiry.
     */
    fun hasFullAdBlockFast(): Boolean {
        val bit = LicenseConstants.BIT_FULL_ADBLOCK
        val current = _state.value
        if (!current.hasFeature(bit) || !verifier.isSignatureTrusted() ||
            !storage.isVerifiedCacheCurrent() || hasTombstone()) return false
        val clock = sampleMonotonicClock(persistHighWater = false)
        if (clock.lastVerifiedServerSec <= 0L || clock.elapsedMsSinceVerify < 0L ||
            isBeyondPostExpiryGrace(current.expiresAtEpochSec, clock.nowEpochSec)) return false
        return verifier.checkVipFeatureAllowed(bit, clock.nowEpochSec, clock.elapsedMsSinceVerify)
    }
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

    private fun hasTombstone(): Boolean =
        storage.getRevokedAtEpochSec() > 0L ||
            storage.getRevokedRealExpiresAtEpochSec() > 0L ||
            storage.getRevokedLocked()

    /** Persist the anti-resurrection tombstone and drop native VIP. */
    private fun persistTombstone(deadRealExpiresAtSec: Long, atEpochSec: Long, locked: Boolean = false) {
        storage.saveRevocation(
            revokedRealExpiresAtEpochSec =
                LicenseConstants.normalizeEpochSec(deadRealExpiresAtSec),
            revokedAtEpochSec = maxOf(
                LicenseConstants.normalizeEpochSec(atEpochSec),
                LicenseConstants.normalizeEpochSec(storage.getHighWaterEpochSec())
            ),
            locked = locked
        )
        verifier.resetState()
    }

    private fun tombstoneState(deviceId: String, maskedKey: String): LicenseUiState {
        val locked = storage.getRevokedLocked()
        return LicenseUiState(
            tier = LicenseTier.FREE,
            status = if (locked) LicenseStatus.LOCKED else LicenseStatus.EXPIRED,
            effectiveMask = 0,
            rawMask = 0,
            expiresAtEpochSec =
                LicenseConstants.normalizeEpochSec(storage.getRevokedRealExpiresAtEpochSec()),
            deviceId = deviceId,
            maskedKey = maskedKey,
            vipRemainingSec = 0L,
            offlineRemainingSec = 0L,
            signatureTrusted = true,
            statusMessage = if (locked) {
                "Key đã bị khóa hoặc thu hồi — đã chuyển về bản Free."
            } else {
                "Key VIP đã hết hạn — đã chuyển về bản Free."
            }
        )
    }

    private fun needRealExpirySyncState(deviceId: String, maskedKey: String): LicenseUiState =
        LicenseUiState(
            tier = LicenseTier.FREE,
            status = LicenseStatus.OFFLINE_GRACE_EXCEEDED,
            effectiveMask = 0,
            rawMask = 0,
            expiresAtEpochSec = 0L,
            deviceId = deviceId,
            maskedKey = maskedKey,
            vipRemainingSec = 0L,
            offlineRemainingSec = 0L,
            signatureTrusted = true,
            statusMessage = "Chưa đồng bộ hạn VIP thật — kết nối mạng để đồng bộ khôi phục VIP."
        )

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
                // Real expiry comes ONLY from the server expires_at.
                // Signed token exp / rs256_exp is the offline-capped
                // token window (old tokens: 86400s) and is NEVER a
                // fallback entitlement or display expiry. Missing
                // expires_at fails closed to Free pending a proper
                // online sync; the token is not saved as VIP.
                val realExpiresAtSec =
                    apiResult.expiresAtEpochSec?.let { LicenseConstants.normalizeEpochSec(it) }
                        ?.takeIf { it > 0L } ?: 0L
                if (realExpiresAtSec <= 0L) {
                    if (key.trim() == storage.getKey().orEmpty().trim()) storage.invalidateVerifiedCache()
                    // A malformed/invalid/wrong-app token is rejected
                    // as such (INVALID_KEY etc.), never masked as a
                    // missing-expiry sync state. Only an otherwise
                    // valid token fails closed pending real-expiry sync.
                    if (verifyRes.status !in setOf(
                            LicenseConstants.NATIVE_STATUS_ACTIVE,
                            LicenseConstants.NATIVE_STATUS_EXPIRED,
                            LicenseConstants.NATIVE_STATUS_OFFLINE_EXPIRED
                        )
                    ) {
                        return applyVerifyResult(
                            verifyRes, deviceId, key, recheckBy, anchorServerSec,
                            realExpiresAtEpochSec = 0L,
                            nowEpochSec = anchorServerSec
                        )
                    }
                    verifier.resetState()
                    return updateState(
                        needRealExpirySyncState(deviceId, maskKey(key))
                            .copy(serverTimeAnchorSec = anchorServerSec)
                    )
                }
                // Server ACTIVE but the real expiry is already past
                // server_time, or not newer than the tombstone dead
                // expiry: this is the old/dead entitlement coming
                // back (auto-reverify, network return, old token).
                // It must NOT resurrect VIP.
                val tombstoneDeadSec =
                    LicenseConstants.normalizeEpochSec(storage.getRevokedRealExpiresAtEpochSec())
                if (realExpiresAtSec <= anchorServerSec ||
                    (tombstoneDeadSec > 0L && realExpiresAtSec <= tombstoneDeadSec)
                ) {
                    persistTombstone(
                        deadRealExpiresAtSec = maxOf(realExpiresAtSec, tombstoneDeadSec),
                        atEpochSec = anchorServerSec
                    )
                    return updateState(
                        tombstoneState(deviceId, maskKey(key))
                            .copy(serverTimeAnchorSec = anchorServerSec)
                    )
                }
                val stillEntitled = realExpiresAtSec > anchorServerSec &&
                    (verifyRes.rawMask and LicenseConstants.KINOX_MASK) != 0 &&
                    verifyRes.status in setOf(
                        LicenseConstants.NATIVE_STATUS_EXPIRED,
                        LicenseConstants.NATIVE_STATUS_OFFLINE_EXPIRED
                    )
                if (verifyRes.status == LicenseConstants.NATIVE_STATUS_ACTIVE || stillEntitled) {
                    // The ONLY tombstone-clearing path: fresh server
                    // ACTIVE, real expiry > tombstone and > server_time,
                    // token verified for this device/app.
                    // Persist the token, explicit real expiry, clock and
                    // boot ID together; only that transaction clears the tombstone.
                    if (!storage.saveVerifiedActivation(
                            apiResult.rs256Token, key, anchorServerSec, nowElapsedMs,
                            recheckBy, nowWallSec, realExpiresAtSec, apiResult.serverTimeEpochSec != null
                        )
                    ) {
                        storage.invalidateVerifiedCache()
                        verifier.resetState()
                        return updateState(needRealExpirySyncState(deviceId, maskKey(key)).copy(
                            statusMessage = "Không thể lưu xác thực VIP. Thử đồng bộ lại."
                        ))
                    }
                }
                // If WRONG_APP or invalid signature, never save key/token
                applyVerifyResult(
                    verifyRes, deviceId, key, recheckBy, anchorServerSec,
                    realExpiresAtEpochSec = realExpiresAtSec,
                    nowEpochSec = anchorServerSec
                )
            }
            is LicenseApiResult.WrongApp -> {
                val derived = refreshOfflineState()
                updateState(
                    derived.copy(
                        isBusy = false,
                        status = if (derived.isVip) LicenseStatus.ACTIVE else LicenseStatus.WRONG_APP,
                        statusMessage = apiResult.message
                    )
                )
            }
            is LicenseApiResult.Rejected -> {
                val mappedStatus = when (apiResult.code) {
                    "EXPIRED" -> LicenseStatus.EXPIRED
                    "LOCKED", "BANNED", "REVOKED", "SUSPENDED", "DISABLED" -> LicenseStatus.LOCKED
                    "BOUND_OTHER_DEVICE", "DEVICE_MISMATCH" -> LicenseStatus.DEVICE_MISMATCH
                    "INVALID_KEY", "INVALID", "NOT_FOUND", "NONCE_MISMATCH" -> LicenseStatus.INVALID_KEY
                    else -> LicenseStatus.NETWORK_ERROR
                }
                val mustDrop = mappedStatus in setOf(LicenseStatus.EXPIRED, LicenseStatus.LOCKED)
                if (mustDrop && key.trim() == storage.getKey().orEmpty().trim()) {
                    // Online EXPIRED/LOCKED verdict: persist the
                    // tombstone so the still-stored old token, a
                    // restart, a clock rollback or an auto-reverify
                    // can never resurrect VIP. EXPIRED records the
                    // dead real expiry (renewal must beat it);
                    // LOCKED records no dead expiry (a server-side
                    // unlock may reopen online, never offline).
                    val knownRealExp =
                        LicenseConstants.normalizeEpochSec(storage.getRealExpiresAtEpochSec())
                    persistTombstone(
                        deadRealExpiresAtSec =
                            if (mappedStatus == LicenseStatus.EXPIRED) knownRealExp else 0L,
                        atEpochSec = maxOf(
                            nowEpochSecProvider(),
                            LicenseConstants.normalizeEpochSec(storage.getHighWaterEpochSec()),
                            knownRealExp
                        ),
                        locked = mappedStatus == LicenseStatus.LOCKED
                    )
                    updateState(
                        tombstoneState(deviceId, maskKey(key))
                            .copy(statusMessage = apiResult.message)
                    )
                } else {
                    val derived = refreshOfflineState()
                    updateState(
                        derived.copy(
                            tier = if (derived.isVip) LicenseTier.VIP else LicenseTier.FREE,
                            effectiveMask = if (derived.isVip) derived.effectiveMask else 0,
                            vipRemainingSec = if (derived.isVip) derived.vipRemainingSec else 0L,
                            offlineRemainingSec =
                                if (derived.isVip) derived.offlineRemainingSec else 0L,
                            isBusy = false,
                            status = if (derived.isVip) LicenseStatus.ACTIVE else mappedStatus,
                            statusMessage = apiResult.message
                        )
                    )
                }
            }
            is LicenseApiResult.NetworkError -> {
                val derived = refreshOfflineState()
                updateState(
                    derived.copy(
                        isBusy = false,
                        status = if (derived.isVip) LicenseStatus.ACTIVE else LicenseStatus.NETWORK_ERROR,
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
        // Belt-and-braces anti-resurrection: a tombstone blocks this
        // path too (handleApiResult clears it only for a fresh
        // server ACTIVE with a newer real expiry, before calling).
        if (hasTombstone()) {
            verifier.resetState()
            return updateState(
                tombstoneState(deviceId, masked)
                    .copy(recheckByEpochSec = recheckBySec, serverTimeAnchorSec = serverAnchorSec)
            )
        }
        // Displayed expiry/remaining come ONLY from the real server
        // expiry. The signed token exp may stop at the 3-day offline
        // cap (30-day key), run past a sooner real expiry, or be an
        // old 86400s window -- it never moves the real expiry and is
        // never a fallback. Unknown real expiry fails closed.
        val displayExpiresAtSec =
            LicenseConstants.normalizeEpochSec(realExpiresAtEpochSec).takeIf { it > 0L } ?: 0L
        if (displayExpiresAtSec <= 0L &&
            res.status in setOf(
                LicenseConstants.NATIVE_STATUS_ACTIVE,
                LicenseConstants.NATIVE_STATUS_EXPIRED,
                LicenseConstants.NATIVE_STATUS_OFFLINE_EXPIRED
            )
        ) {
            verifier.resetState()
            return updateState(
                needRealExpirySyncState(deviceId, masked)
                    .copy(recheckByEpochSec = recheckBySec, serverTimeAnchorSec = serverAnchorSec)
            )
        }
        val realRemainingSec = (displayExpiresAtSec - nowEpochSec).coerceAtLeast(0L)
        val stillEntitled = displayExpiresAtSec > nowEpochSec
        val beyondPostExpiryGrace = isBeyondPostExpiryGrace(displayExpiresAtSec, nowEpochSec)
        val inPostExpiryGrace = !stillEntitled && !beyondPostExpiryGrace && displayExpiresAtSec > 0L
        fun expiredState(): LicenseUiState {
            // Dead entitlement: persist the tombstone so no old
            // token/state/clock/auto-reverify can resurrect VIP.
            persistTombstone(
                deadRealExpiresAtSec = displayExpiresAtSec,
                atEpochSec = maxOf(nowEpochSec, displayExpiresAtSec)
            )
            return LicenseUiState(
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
        }
        val next = when (res.status) {
            LicenseConstants.NATIVE_STATUS_ACTIVE -> if (beyondPostExpiryGrace) {
                expiredState()
            } else {
                // Real remaining only; deadline already min(token
                // exp/recheck [native ACTIVE], real expiry + 300s).
                val remainingSec = effectiveRemainingSec(displayExpiresAtSec, nowEpochSec)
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
            LicenseConstants.NATIVE_STATUS_LOCKED -> {
                persistTombstone(
                    deadRealExpiresAtSec = 0L,
                    atEpochSec = nowEpochSec,
                    locked = true
                )
                LicenseUiState(
                tier = LicenseTier.FREE,
                status = LicenseStatus.LOCKED,
                effectiveMask = 0,
                deviceId = deviceId,
                maskedKey = masked,
                isBusy = false,
                statusMessage = "Key đã bị khóa hoặc thu hồi — đã chuyển về bản Free.",
                signatureTrusted = true
                )
            }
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
                        // Process lifetime, not the browser Activity lifecycle: the Player
                        // or background playback must not suspend local expiry checks.
                        CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO).launch {
                            while (isActive) {
                                if (it.state.value.isVip) it.tickRemaining()
                                delay(1000L)
                            }
                        }
                        CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO).launch {
                            while (isActive) {
                                try {
                                    it.recoverOnlineIfNeeded()
                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    it.refreshOfflineState()
                                }
                                delay(60_000L)
                            }
                        }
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
