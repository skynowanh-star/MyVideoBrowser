package com.phuc.kinox.license

import android.content.Context

data class NativeVerifyResult(
    val status: Int,
    val effectiveMask: Int,
    val rawMask: Int,
    val expiryEpochSec: Long,
    val vipRemainingSec: Long,
    val offlineRemainingSec: Long
)

data class NativeLiveStatus(
    val isVipActive: Boolean,
    val status: Int,
    val effectiveMask: Int,
    val vipRemainingSec: Long,
    val offlineRemainingSec: Long
)

interface LicenseVerifierBackend {
    val isNativeAvailable: Boolean
    fun getApiUrl(): String
    fun verifyAppSignature(context: Context?, expectedCertSha256: String? = null): Boolean
    fun isSignatureTrusted(): Boolean
    fun verifyRs256Token(
        jwtToken: String,
        deviceId: String,
        appId: String,
        nowEpochSec: Long,
        lastVerifiedEpochSec: Long,
        elapsedMsSinceVerify: Long,
        recheckByEpochSec: Long = 0L
    ): NativeVerifyResult
    fun isVipActive(nowEpochSec: Long, elapsedMsSinceVerify: Long): Boolean
    fun evaluateLiveStatus(nowEpochSec: Long, elapsedMsSinceVerify: Long): NativeLiveStatus
    fun checkVipFeatureAllowed(featureBitMask: Int, nowEpochSec: Long, elapsedMsSinceVerify: Long): Boolean
    fun resetState()
}

/**
 * JNI bridge to libkinox_license.so (kept intact by proguard-rules.pro under R8 release).
 */
object NativeLicenseGuard : LicenseVerifierBackend {

    override val isNativeAvailable: Boolean = try {
        System.loadLibrary("kinox_license")
        true
    } catch (_: Throwable) {
        false
    }

    @JvmStatic
    external fun nativeGetApiUrl(): String

    @JvmStatic
    external fun nativeVerifyAppSignature(context: Context, expectedCertSha256: String?): Boolean

    @JvmStatic
    external fun nativeIsSignatureTrusted(): Boolean

    @JvmStatic
    external fun nativeVerifyRs256Token(
        jwtToken: String,
        deviceId: String,
        appId: String,
        nowEpochSec: Long,
        lastVerifiedEpochSec: Long,
        elapsedMsSinceVerify: Long,
        recheckByEpochSec: Long
    ): Int

    @JvmStatic
    external fun nativeIsVipActive(nowEpochSec: Long, elapsedMsSinceVerify: Long): Boolean

    @JvmStatic
    external fun nativeCheckVipFeatureAllowed(
        featureBitMask: Int,
        nowEpochSec: Long,
        elapsedMsSinceVerify: Long
    ): Boolean

    @JvmStatic
    external fun nativeGetStatus(): Int

    @JvmStatic
    external fun nativeGetEffectiveMask(): Int

    @JvmStatic
    external fun nativeGetRawMask(): Int

    @JvmStatic
    external fun nativeGetExpiryEpochSec(): Long

    @JvmStatic
    external fun nativeGetVipRemainingSec(): Long

    @JvmStatic
    external fun nativeGetOfflineRemainingSec(): Long

    @JvmStatic
    external fun nativeResetState()

    override fun getApiUrl(): String {
        if (!isNativeAvailable) return ""
        return runCatching { nativeGetApiUrl() }.getOrDefault("")
    }

    override fun verifyAppSignature(context: Context?, expectedCertSha256: String?): Boolean {
        if (!isNativeAvailable || context == null) return false
        return runCatching { nativeVerifyAppSignature(context, expectedCertSha256) }.getOrDefault(false)
    }

    override fun isSignatureTrusted(): Boolean {
        if (!isNativeAvailable) return false
        return runCatching { nativeIsSignatureTrusted() }.getOrDefault(false)
    }

    override fun verifyRs256Token(
        jwtToken: String,
        deviceId: String,
        appId: String,
        nowEpochSec: Long,
        lastVerifiedEpochSec: Long,
        elapsedMsSinceVerify: Long,
        recheckByEpochSec: Long
    ): NativeVerifyResult {
        if (!isNativeAvailable) {
            return NativeVerifyResult(
                status = LicenseConstants.NATIVE_STATUS_TAMPERED,
                effectiveMask = 0,
                rawMask = 0,
                expiryEpochSec = 0L,
                vipRemainingSec = 0L,
                offlineRemainingSec = 0L
            )
        }
        val status = runCatching {
            nativeVerifyRs256Token(
                jwtToken,
                deviceId,
                appId,
                nowEpochSec,
                lastVerifiedEpochSec,
                elapsedMsSinceVerify,
                recheckByEpochSec
            )
        }.getOrDefault(LicenseConstants.NATIVE_STATUS_TAMPERED)

        return NativeVerifyResult(
            status = status,
            effectiveMask = runCatching { nativeGetEffectiveMask() }.getOrDefault(0),
            rawMask = runCatching { nativeGetRawMask() }.getOrDefault(0),
            expiryEpochSec = runCatching { nativeGetExpiryEpochSec() }.getOrDefault(0L),
            vipRemainingSec = runCatching { nativeGetVipRemainingSec() }.getOrDefault(0L),
            offlineRemainingSec = runCatching { nativeGetOfflineRemainingSec() }.getOrDefault(0L)
        )
    }

    override fun isVipActive(nowEpochSec: Long, elapsedMsSinceVerify: Long): Boolean {
        if (!isNativeAvailable) return false
        return runCatching { nativeIsVipActive(nowEpochSec, elapsedMsSinceVerify) }.getOrDefault(false)
    }

    override fun evaluateLiveStatus(nowEpochSec: Long, elapsedMsSinceVerify: Long): NativeLiveStatus {
        if (!isNativeAvailable) {
            return NativeLiveStatus(
                isVipActive = false,
                status = LicenseConstants.NATIVE_STATUS_TAMPERED,
                effectiveMask = 0,
                vipRemainingSec = 0L,
                offlineRemainingSec = 0L
            )
        }
        val active = runCatching { nativeIsVipActive(nowEpochSec, elapsedMsSinceVerify) }.getOrDefault(false)
        val status = runCatching { nativeGetStatus() }.getOrDefault(LicenseConstants.NATIVE_STATUS_TAMPERED)
        val effMask = if (active) runCatching { nativeGetEffectiveMask() }.getOrDefault(0) else 0
        val vipRem = if (active) runCatching { nativeGetVipRemainingSec() }.getOrDefault(0L) else 0L
        val offRem = if (active) runCatching { nativeGetOfflineRemainingSec() }.getOrDefault(0L) else 0L
        return NativeLiveStatus(
            isVipActive = active && effMask != 0,
            status = status,
            effectiveMask = effMask,
            vipRemainingSec = vipRem,
            offlineRemainingSec = offRem
        )
    }

    override fun checkVipFeatureAllowed(
        featureBitMask: Int,
        nowEpochSec: Long,
        elapsedMsSinceVerify: Long
    ): Boolean {
        if (!isNativeAvailable) return false
        return runCatching {
            nativeCheckVipFeatureAllowed(featureBitMask, nowEpochSec, elapsedMsSinceVerify)
        }.getOrDefault(false)
    }

    override fun resetState() {
        if (isNativeAvailable) {
            runCatching { nativeResetState() }
        }
    }
}
