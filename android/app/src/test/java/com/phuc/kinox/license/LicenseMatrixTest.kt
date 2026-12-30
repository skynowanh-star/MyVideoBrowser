package com.phuc.kinox.license

import android.content.Context
import com.phuc.kinox.AdBlockLevel
import com.phuc.kinox.BypassMode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import java.util.Locale

class LicenseMatrixTest {

    private class InMemoryStorage : LicenseStorage {
        private var storedToken: String? = null
        private var storedKey: String? = null
        private var lastVerifiedSec: Long = 0L
        private var lastVerifiedWallSec: Long = 0L
        private var lastElapsedMs: Long = 0L
        private var recheckBySec: Long = 0L
        private var highWaterSec: Long = 0L
        private var highWaterElapsedMs: Long = 0L
        var bootCount = -1
        private var verifiedBoot = -1
        private var highWaterBoot = -1
        override fun getCurrentBootCount() = bootCount
        override fun getVerifiedBootCount() = verifiedBoot
        override fun getHighWaterBootCount() = highWaterBoot
        private var realExpiresAtSec: Long = 0L
        private var revokedRealExpiresAtSec: Long = 0L
        private var revokedAtSec: Long = 0L
        private var revokedLocked: Boolean = false

        // Existing matrix fixtures model already verified storage; tests below
        // explicitly simulate migrated/reboot-invalidated caches.
        var verifiedCacheCurrent = true
        override fun isVerifiedCacheCurrent(): Boolean = verifiedCacheCurrent
        override fun invalidateVerifiedCache() { verifiedCacheCurrent = false }
        override fun markVerifiedCacheCurrent() { verifiedCacheCurrent = true }
        override fun getToken(): String? = storedToken
        override fun getKey(): String? = storedKey
        override fun getLastVerifiedEpochSec(): Long = lastVerifiedSec
        override fun getLastVerifiedWallEpochSec(): Long = lastVerifiedWallSec
        override fun getLastVerifiedElapsedMs(): Long = lastElapsedMs
        override fun getRecheckByEpochSec(): Long = recheckBySec
        override fun getHighWaterEpochSec(): Long = highWaterSec
        override fun getHighWaterElapsedMs(): Long = highWaterElapsedMs
        override fun getRealExpiresAtEpochSec(): Long = realExpiresAtSec
        override fun saveRealExpiresAtEpochSec(epochSec: Long) { realExpiresAtSec = epochSec }
        override fun getRevokedRealExpiresAtEpochSec(): Long = revokedRealExpiresAtSec
        override fun getRevokedAtEpochSec(): Long = revokedAtSec
        override fun getRevokedLocked(): Boolean = revokedLocked
        override fun saveRevocation(
            revokedRealExpiresAtEpochSec: Long,
            revokedAtEpochSec: Long,
            locked: Boolean
        ) {
            // Mirror prod: monotonic merge, never moves backwards.
            revokedRealExpiresAtSec = maxOf(revokedRealExpiresAtSec, revokedRealExpiresAtEpochSec)
            revokedAtSec = maxOf(revokedAtSec, revokedAtEpochSec)
            revokedLocked = revokedLocked || locked
        }
        override fun clearRevocation() {
            revokedRealExpiresAtSec = 0L
            revokedAtSec = 0L
            revokedLocked = false
        }

        override fun updateHighWaterEpochSec(epochSec: Long, elapsedMs: Long) {
            if (epochSec > highWaterSec || (epochSec == highWaterSec && highWaterBoot != bootCount)) {
                highWaterSec = epochSec
                highWaterElapsedMs = elapsedMs
                highWaterBoot = bootCount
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
            this.storedToken = token
            this.storedKey = key
            this.lastVerifiedSec = verifiedEpochSec
            this.lastVerifiedWallSec = verifiedWallEpochSec
            this.lastElapsedMs = verifiedElapsedMs
            this.recheckBySec = recheckByEpochSec
            // Mirror prod: server anchor resets high-water, wall fallback never lowers it.
            highWaterSec = if (trustedServerAnchor) verifiedEpochSec
            else maxOf(highWaterSec, verifiedEpochSec)
            highWaterElapsedMs = verifiedElapsedMs
            highWaterBoot = bootCount
            verifiedBoot = bootCount
        }

        override fun clear() {
            // Tombstone + high-water survive clear(), mirroring prod.
            storedToken = null
            storedKey = null
            lastVerifiedSec = 0L
            lastVerifiedWallSec = 0L
            lastElapsedMs = 0L
            recheckBySec = 0L
            realExpiresAtSec = 0L
        }
    }

    /**
     * Pure-JVM canonical RS256 + cert guard verifier mirroring rs256_core.cpp & kinox_license_jni.cpp
     * for unit testing LicenseManager and 3-app combo simulation (P2M=63, P2MDEX=4032, KinoX=258048).
     */
    private class JvmCanonicalRs256Verifier(
        private val keyPair: KeyPair,
        private val appMask: Int = LicenseConstants.KINOX_MASK,
        private val actualCertDer: ByteArray? = "KINOX-FIXED-CERT-DER-V1".toByteArray(StandardCharsets.UTF_8),
        private val compiledExpectedCertSha256: String = sha256LowerHex(
            "KINOX-FIXED-CERT-DER-V1".toByteArray(StandardCharsets.UTF_8)
        )
    ) : LicenseVerifierBackend {
        private var signatureChecked = false
        private var signatureTrusted = false // Fail-closed until verifyAppSignature passes!
        private var status = LicenseConstants.NATIVE_STATUS_UNACTIVATED
        private var rawMask = 0
        private var effectiveMask = 0
        private var iatSec = 0L
        private var expSec = 0L
        private var recheckBySec = 0L
        private var lastVerifiedSec = 0L
        private var vipRemainingSec = 0L
        private var offlineRemainingSec = 0L

        override val isNativeAvailable: Boolean = true
        override fun getApiUrl(): String = "https://mock.kinox.test/exec"

        override fun verifyAppSignature(context: Context?, expectedCertSha256: String?): Boolean {
            signatureChecked = true
            signatureTrusted = false
            val der = actualCertDer
            if (der == null || der.isEmpty()) {
                resetState()
                status = LicenseConstants.NATIVE_STATUS_TAMPERED
                return false
            }
            if (!isValidSha256LowerHex(compiledExpectedCertSha256)) {
                resetState()
                status = LicenseConstants.NATIVE_STATUS_TAMPERED
                return false
            }
            val actualLower = sha256LowerHex(der)
            var matched = constantTimeEquals(actualLower, compiledExpectedCertSha256)
            if (matched && !expectedCertSha256.isNullOrEmpty()) {
                matched = isValidSha256LowerHex(expectedCertSha256) &&
                    constantTimeEquals(actualLower, expectedCertSha256)
            }
            if (!matched) {
                resetState()
                status = LicenseConstants.NATIVE_STATUS_TAMPERED
                return false
            }
            signatureTrusted = true
            return true
        }

        override fun isSignatureTrusted(): Boolean = signatureChecked && signatureTrusted

        override fun verifyRs256Token(
            jwtToken: String,
            deviceId: String,
            appId: String,
            nowEpochSec: Long,
            lastVerifiedEpochSec: Long,
            elapsedMsSinceVerify: Long,
            recheckByEpochSec: Long
        ): NativeVerifyResult {
            if (!isSignatureTrusted()) {
                resetState()
                status = LicenseConstants.NATIVE_STATUS_TAMPERED
                return snapshot()
            }
            if (jwtToken.isEmpty()) {
                resetState()
                status = LicenseConstants.NATIVE_STATUS_UNACTIVATED
                return snapshot()
            }
            // Strict canonical envelope: "<payload>.<base64url(sig)>" with EXACTLY 1 dot (no JWT fallback!)
            val dotIdx = jwtToken.indexOf('.')
            if (dotIdx <= 0 || dotIdx >= jwtToken.length - 1 || jwtToken.indexOf('.', dotIdx + 1) != -1) {
                resetState()
                status = LicenseConstants.NATIVE_STATUS_MALFORMED
                return snapshot()
            }
            val payload = jwtToken.substring(0, dotIdx)
            val sigB64 = jwtToken.substring(dotIdx + 1)
            if (!Regex("^[A-Za-z0-9_-]+$").matches(sigB64)) {
                resetState()
                status = LicenseConstants.NATIVE_STATUS_MALFORMED
                return snapshot()
            }
            val sigBytes = runCatching { Base64.getUrlDecoder().decode(sigB64) }.getOrNull()
            if (sigBytes == null || sigBytes.isEmpty()) {
                resetState()
                status = LicenseConstants.NATIVE_STATUS_MALFORMED
                return snapshot()
            }

            val fields = payload.split("|")
            if (fields.size != 7) {
                resetState()
                status = LicenseConstants.NATIVE_STATUS_MALFORMED
                return snapshot()
            }
            val ver = fields[0]
            val kid = fields[1]
            val tokenDid = fields[2]
            val tokenTier = fields[3]
            val maskLong = fields[4].toLongOrNull()
            val iat = fields[5].toLongOrNull()
            val exp = fields[6].toLongOrNull()
            if (ver != "v1" || kid != "k1" || tokenDid.isEmpty() || tokenTier.isEmpty() ||
                maskLong == null || maskLong < 0L || iat == null || iat <= 0L || exp == null || exp <= 0L
            ) {
                resetState()
                status = LicenseConstants.NATIVE_STATUS_MALFORMED
                return snapshot()
            }

            val sig = Signature.getInstance("SHA256withRSA")
            sig.initVerify(keyPair.public)
            sig.update(payload.toByteArray(StandardCharsets.UTF_8))
            if (!sig.verify(sigBytes)) {
                resetState()
                status = LicenseConstants.NATIVE_STATUS_INVALID_SIG
                return snapshot()
            }

            rawMask = maskLong.toInt()
            iatSec = iat
            expSec = exp
            recheckBySec = recheckByEpochSec.coerceAtLeast(0L)
            lastVerifiedSec = lastVerifiedEpochSec

            if (!tokenDid.equals(deviceId, ignoreCase = true)) {
                effectiveMask = 0
                vipRemainingSec = 0L
                offlineRemainingSec = 0L
                status = LicenseConstants.NATIVE_STATUS_DEVICE_MISMATCH
                return snapshot()
            }
            if (tokenTier != "VIP") {
                effectiveMask = 0
                vipRemainingSec = 0L
                offlineRemainingSec = 0L
                status = if (tokenTier.uppercase(Locale.ROOT) in setOf("LOCKED", "REVOKED", "BANNED")) {
                    LicenseConstants.NATIVE_STATUS_LOCKED
                } else {
                    LicenseConstants.NATIVE_STATUS_EXPIRED
                }
                return snapshot()
            }
            val eff = rawMask and appMask
            if (eff == 0) {
                effectiveMask = 0
                vipRemainingSec = 0L
                offlineRemainingSec = 0L
                status = LicenseConstants.NATIVE_STATUS_WRONG_APP
                return snapshot()
            }
            if (exp <= iat) {
                effectiveMask = 0
                vipRemainingSec = 0L
                offlineRemainingSec = 0L
                status = LicenseConstants.NATIVE_STATUS_MALFORMED
                return snapshot()
            }

            effectiveMask = eff
            status = LicenseConstants.NATIVE_STATUS_ACTIVE
            evaluateLocked(nowEpochSec, elapsedMsSinceVerify)
            return snapshot()
        }

        private fun evaluateLocked(nowEpochSec: Long, elapsedMsSinceVerify: Long): Boolean {
            if (!isSignatureTrusted()) {
                status = LicenseConstants.NATIVE_STATUS_TAMPERED
                effectiveMask = 0
                vipRemainingSec = 0L
                offlineRemainingSec = 0L
                return false
            }
            if (status != LicenseConstants.NATIVE_STATUS_ACTIVE || (effectiveMask and appMask) == 0) {
                effectiveMask = 0
                vipRemainingSec = 0L
                offlineRemainingSec = 0L
                return false
            }
            if (elapsedMsSinceVerify < 0L) {
                status = LicenseConstants.NATIVE_STATUS_OFFLINE_EXPIRED
                effectiveMask = 0
                vipRemainingSec = 0L
                offlineRemainingSec = 0L
                return false
            }
            val monoOffline = elapsedMsSinceVerify / 1000L
            val effOffline: Long
            val effectiveNow: Long
            if (lastVerifiedSec > 0L) {
                if (nowEpochSec + LicenseConstants.CLOCK_ROLLBACK_TOLERANCE_SEC < lastVerifiedSec) {
                    status = LicenseConstants.NATIVE_STATUS_OFFLINE_EXPIRED
                    effectiveMask = 0
                    vipRemainingSec = 0L
                    offlineRemainingSec = 0L
                    return false
                }
                val wallOffline = (nowEpochSec - lastVerifiedSec).coerceAtLeast(0L)
                effOffline = maxOf(wallOffline, monoOffline)
                effectiveNow = lastVerifiedSec + effOffline
            } else {
                effOffline = monoOffline
                effectiveNow = nowEpochSec + monoOffline
            }
            if (iatSec <= 0L || expSec <= iatSec ||
                effectiveNow + LicenseConstants.CLOCK_ROLLBACK_TOLERANCE_SEC < iatSec
            ) {
                status = LicenseConstants.NATIVE_STATUS_OFFLINE_EXPIRED
                effectiveMask = 0
                vipRemainingSec = 0L
                offlineRemainingSec = 0L
                return false
            }
            if (effectiveNow >= expSec) {
                status = LicenseConstants.NATIVE_STATUS_EXPIRED
                effectiveMask = 0
                vipRemainingSec = 0L
                offlineRemainingSec = 0L
                return false
            }
            if (effOffline > LicenseConstants.OFFLINE_GRACE_MAX_SEC) {
                status = LicenseConstants.NATIVE_STATUS_OFFLINE_EXPIRED
                effectiveMask = 0
                vipRemainingSec = 0L
                offlineRemainingSec = 0L
                return false
            }
            if (recheckBySec > 0L && effectiveNow >= recheckBySec) {
                status = LicenseConstants.NATIVE_STATUS_OFFLINE_EXPIRED
                effectiveMask = 0
                vipRemainingSec = 0L
                offlineRemainingSec = 0L
                return false
            }
            val vipRem = (expSec - effectiveNow).coerceAtLeast(0L)
            var offRem = minOf(vipRem, (LicenseConstants.OFFLINE_GRACE_MAX_SEC - effOffline).coerceAtLeast(0L))
            if (recheckBySec > 0L) {
                offRem = minOf(offRem, (recheckBySec - effectiveNow).coerceAtLeast(0L))
            }
            vipRemainingSec = vipRem
            offlineRemainingSec = offRem
            return true
        }

        override fun isVipActive(nowEpochSec: Long, elapsedMsSinceVerify: Long): Boolean =
            evaluateLocked(nowEpochSec, elapsedMsSinceVerify)

        override fun evaluateLiveStatus(nowEpochSec: Long, elapsedMsSinceVerify: Long): NativeLiveStatus {
            val active = evaluateLocked(nowEpochSec, elapsedMsSinceVerify)
            return NativeLiveStatus(
                isVipActive = active,
                status = status,
                effectiveMask = if (active) effectiveMask else 0,
                vipRemainingSec = if (active) vipRemainingSec else 0L,
                offlineRemainingSec = if (active) offlineRemainingSec else 0L
            )
        }

        override fun checkVipFeatureAllowed(featureBitMask: Int, nowEpochSec: Long, elapsedMsSinceVerify: Long): Boolean {
            if (!evaluateLocked(nowEpochSec, elapsedMsSinceVerify)) return false
            val req = featureBitMask and appMask
            return req != 0 && (effectiveMask and req) == req
        }

        override fun resetState() {
            status = LicenseConstants.NATIVE_STATUS_UNACTIVATED
            rawMask = 0
            effectiveMask = 0
            iatSec = 0L
            expSec = 0L
            recheckBySec = 0L
            lastVerifiedSec = 0L
            vipRemainingSec = 0L
            offlineRemainingSec = 0L
        }

        private fun snapshot() = NativeVerifyResult(
            status = status,
            effectiveMask = effectiveMask,
            rawMask = rawMask,
            expiryEpochSec = expSec,
            vipRemainingSec = vipRemainingSec,
            offlineRemainingSec = offlineRemainingSec
        )
    }

    private fun generateMockKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun signCanonicalToken(
        kp: KeyPair,
        deviceId: String,
        mask: Int,
        iat: Long,
        exp: Long,
        tier: String = "VIP",
        ver: String = "v1",
        kid: String = "k1"
    ): String {
        val payload = "$ver|$kid|$deviceId|$tier|$mask|$iat|$exp"
        val sig = Signature.getInstance("SHA256withRSA").apply {
            initSign(kp.private)
            update(payload.toByteArray(StandardCharsets.UTF_8))
        }.sign()
        val sigB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(sig)
        return "$payload.$sigB64"
    }

    private fun signLegacyJwt(kp: KeyPair, claims: JSONObject): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val header = enc.encodeToString("""{"alg":"RS256","typ":"JWT"}""".toByteArray(StandardCharsets.UTF_8))
        val payload = enc.encodeToString(claims.toString().toByteArray(StandardCharsets.UTF_8))
        val input = "$header.$payload"
        val sig = Signature.getInstance("SHA256withRSA").apply {
            initSign(kp.private)
            update(input.toByteArray(StandardCharsets.UTF_8))
        }.sign()
        return "$input.${enc.encodeToString(sig)}"
    }

    companion object {
        private fun sha256LowerHex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder(64)
            for (b in digest) sb.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF))
            return sb.toString()
        }

        private fun isValidSha256LowerHex(hex: String): Boolean =
            hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }

        private fun constantTimeEquals(a: String, b: String): Boolean {
            var diff = if (a.length == b.length) 0 else 1
            val minLen = minOf(a.length, b.length)
            for (i in 0 until minLen) {
                diff = diff or (a[i].code xor b[i].code)
            }
            return diff == 0
        }
    }

    @Test
    fun deviceIdFormulaMatchesShared3AppSpec() {
        // Primary: Widevine PROPERTY_DEVICE_UNIQUE_ID bytes as lowercase
        // hex, "p2m-wv:<hex>" -> SHA-256 -> first 16 hex, uppercase.
        // Same physical device must give this exact id in all 3 apps.
        val wvId = DeviceIdProvider.computeDeviceId(
            widevineIdHex = "0123456789ABCDEF0011223344556677",
            androidId = "abc1234567890def", brand = "samsung", model = "SM-S928B", hardware = "qcom"
        ) { "fb-uuid" }
        val expectedWv = DeviceIdProvider.sha256Hex("p2m-wv:0123456789abcdef0011223344556677")
            .take(16).uppercase(Locale.ROOT)
        assertEquals(expectedWv, wvId)
        assertEquals(16, wvId.length)

        // Widevine unavailable/empty/all-zero -> machine-info fallback
        // with its own "p2m-fb:" prefix, still 16 hex.
        for (wv in listOf<String?>(null, "", "0000000000000000")) {
            val fbId = DeviceIdProvider.computeDeviceId(
                widevineIdHex = wv,
                androidId = "abc1234567890def", brand = "samsung", model = "SM-S928B", hardware = "qcom"
            ) { "fb-uuid" }
            val expectedFb = DeviceIdProvider.sha256Hex("p2m-fb:abc1234567890def:samsung:SM-S928B:qcom")
                .take(16).uppercase(Locale.ROOT)
            assertEquals(expectedFb, fbId)
            assertEquals(16, fbId.length)
        }

        // No Widevine and broken-emulator ANDROID_ID -> persisted-UUID fallback.
        val uuidFbId = DeviceIdProvider.computeDeviceId(
            widevineIdHex = null,
            androidId = "9774d56d682e549c", brand = "google", model = "sdk", hardware = "ranchu"
        ) { "uuid-1" }
        val expectedUuidFb = DeviceIdProvider.sha256Hex("p2m-fb:uuid-1:google:sdk")
            .take(16).uppercase(Locale.ROOT)
        assertEquals(expectedUuidFb, uuidFbId)

        // Legacy (pre-Widevine) formula is unchanged at 24 hex; it is
        // only sent as legacy_device_id for backend migration.
        val legacyId = DeviceIdProvider.computeLegacyDeviceId(
            "abc1234567890def", "samsung", "SM-S928B", "qcom"
        ) { "fb-uuid" }
        val expectedLegacy = DeviceIdProvider.sha256Hex("p2m-dev:abc1234567890def:samsung:SM-S928B:qcom")
            .take(24).uppercase(Locale.ROOT)
        assertEquals(expectedLegacy, legacyId)
        assertEquals(24, legacyId.length)
        val legacyFbId = DeviceIdProvider.computeLegacyDeviceId(
            "9774d56d682e549c", "google", "sdk", "ranchu"
        ) { "uuid-1" }
        assertEquals(
            DeviceIdProvider.sha256Hex("p2m-fb:uuid-1:google:sdk").take(24).uppercase(Locale.ROOT),
            legacyFbId
        )
    }

    @Test
    fun widevineMigration_sendsLegacyDeviceId_andLegacyTokenKeepsExpiryRevoke() = runBlocking {
        // Existing VIP bound to the legacy 24-hex id: the update must not
        // drop it to Free offline, activation/verify must send the new
        // 16-hex device_id plus legacy_device_id for backend migration,
        // and real-expiry + 5m revoke must behave exactly as before.
        val kp = generateMockKeyPair()
        val newDid = DeviceIdProvider.computeDeviceId(
            widevineIdHex = "aabbccddeeff00112233445566778899",
            androidId = "abc1234567890def", brand = "samsung", model = "SM-S928B", hardware = "qcom"
        ) { "fb-uuid" }
        val legacyDid = DeviceIdProvider.computeLegacyDeviceId(
            "abc1234567890def", "samsung", "SM-S928B", "qcom"
        ) { "fb-uuid" }
        assertEquals(16, newDid.length)
        assertEquals(24, legacyDid.length)
        var now = 1_800_000_000L
        var elapsed = 10_000L
        val realExp = now + 3600L
        val tokenExp = now + LicenseConstants.OFFLINE_GRACE_MAX_SEC
        val storage = InMemoryStorage()
        val verifier = JvmCanonicalRs256Verifier(kp)
        var capturedDeviceId = ""
        var capturedLegacyDeviceId = ""
        val transport = object : LicenseHttpTransport {
            override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                val req = JSONObject(jsonBody)
                capturedDeviceId = req.getString("device_id")
                capturedLegacyDeviceId = req.optString("legacy_device_id", "")
                // Backend has not migrated yet: token still bound to legacy id.
                val token = signCanonicalToken(kp, legacyDid, LicenseConstants.KINOX_MASK, now - 60L, tokenExp)
                val resp = JSONObject().apply {
                    put("status", "ACTIVE")
                    put("nonce", req.getString("nonce"))
                    put("features_mask", LicenseConstants.KINOX_MASK)
                    put("canonical_token", token)
                    put("server_time", now * 1000L)
                    put("expires_at", realExp * 1000L)
                    put("rs256_exp", tokenExp)
                    put("recheck_by", tokenExp * 1000L)
                }
                return HttpResponse(200, resp.toString(), now)
            }
        }
        val mgr = LicenseManager(
            context = null,
            storage = storage,
            verifier = verifier,
            apiClient = LicenseApiClient(
                transport = transport,
                endpointProvider = { "https://mock/exec" },
                legacyDeviceIdProvider = { legacyDid }
            ),
            deviceIdProvider = { newDid },
            legacyDeviceIdProvider = { legacyDid },
            nowEpochSecProvider = { now },
            elapsedMsProvider = { elapsed }
        )
        mgr.initialize()
        val activated = mgr.activateKey("MOCK-LEGACY-MIGRATION")
        assertEquals("primary device_id is the unified Widevine id", newDid, capturedDeviceId)
        assertEquals("legacy id sent alongside for migration", legacyDid, capturedLegacyDeviceId)
        assertTrue("legacy-bound token must not drop VIP at update", activated.isVip)
        assertEquals(newDid, activated.deviceId)
        assertEquals(realExp, activated.expiresAtEpochSec)
        assertEquals(3600L, activated.vipRemainingSec)

        // Offline refresh with the legacy-bound token still VIP.
        val offline = mgr.refreshOfflineState()
        assertTrue(offline.isVip)
        assertEquals(newDid, offline.deviceId)

        // Real expiry + 5m: revoke exactly as before the migration.
        val advanceSec = 3600L + LicenseConstants.POST_EXPIRY_OFFLINE_GRACE_SEC
        now += advanceSec
        elapsed += advanceSec * 1000L
        val revoked = mgr.tickRemaining()
        assertFalse("legacy token must still revoke at real expiry + 5m", revoked.isVip)
        assertEquals(LicenseStatus.EXPIRED, revoked.status)
        assertEquals(realExp, revoked.expiresAtEpochSec)
        assertFalse(mgr.hasBypassProxyRelay())
    }

    @Test
    fun certGuard_matchPasses_wrongOrMissingOrNonLowercaseFailsClosed() {
        val kp = generateMockKeyPair()
        val certDer = "KINOX-NEW-FIXED-KEYSTORE-CERT".toByteArray(StandardCharsets.UTF_8)
        val wrongDer = "RESIGNED-ATTACKER-CERT".toByteArray(StandardCharsets.UTF_8)
        val expectedLower = sha256LowerHex(certDer)

        // 1. Exact lowercase hex match -> trusted
        val okVerifier = JvmCanonicalRs256Verifier(kp, actualCertDer = certDer, compiledExpectedCertSha256 = expectedLower)
        assertFalse("Must be fail-closed before verifyAppSignature", okVerifier.isSignatureTrusted())
        assertTrue(okVerifier.verifyAppSignature(null))
        assertTrue(okVerifier.isSignatureTrusted())

        // 2. Wrong cert DER -> fail-closed
        val wrongCert = JvmCanonicalRs256Verifier(kp, actualCertDer = wrongDer, compiledExpectedCertSha256 = expectedLower)
        assertFalse(wrongCert.verifyAppSignature(null))
        assertFalse(wrongCert.isSignatureTrusted())

        // 3. Unreadable / null cert -> fail-closed
        val unreadableCert = JvmCanonicalRs256Verifier(kp, actualCertDer = null, compiledExpectedCertSha256 = expectedLower)
        assertFalse(unreadableCert.verifyAppSignature(null))

        // 4. Missing / empty expected hash -> fail-closed (NO fallback open)
        val missingExpected = JvmCanonicalRs256Verifier(kp, actualCertDer = certDer, compiledExpectedCertSha256 = "")
        assertFalse(missingExpected.verifyAppSignature(null))

        // 5. Uppercase or colon-formatted expected hash -> fail-closed
        val upperExpected = JvmCanonicalRs256Verifier(kp, actualCertDer = certDer, compiledExpectedCertSha256 = expectedLower.uppercase(Locale.ROOT))
        assertFalse(upperExpected.verifyAppSignature(null))
        val colonExpected = JvmCanonicalRs256Verifier(kp, actualCertDer = certDer, compiledExpectedCertSha256 = "${expectedLower.take(2)}:${expectedLower.drop(2)}")
        assertFalse(colonExpected.verifyAppSignature(null))
    }

    @Test
    fun canonicalTokenOnly_rejectsLegacyJwtAndPlaintextWithoutFallback() = runBlocking {
        val kp = generateMockKeyPair()
        val did = "11223344556677889900AABB"
        val now = 1_800_000_000L
        val exp = now + 30L * 24L * 3600L

        val legacyJwt = signLegacyJwt(kp, JSONObject().apply {
            put("device_id", did)
            put("tier", "VIP")
            put("features_mask", 258048)
            put("iat", now - 60L)
            put("exp", exp)
        })
        val plaintext = "v1|k1|$did|VIP|258048|${now - 60L}|$exp"

        for (badToken in listOf(legacyJwt, plaintext)) {
            val storage = InMemoryStorage()
            val verifier = JvmCanonicalRs256Verifier(kp)
            val transport = object : LicenseHttpTransport {
                override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                    val req = JSONObject(jsonBody)
                    val resp = JSONObject().apply {
                        put("status", "ACTIVE")
                        put("nonce", req.getString("nonce"))
                        put("features_mask", 258048)
                        put("rs256_token", badToken)
                        put("server_time", now)
                    }
                    return HttpResponse(200, resp.toString(), now)
                }
            }
            val mgr = LicenseManager(
                context = null,
                storage = storage,
                verifier = verifier,
                apiClient = LicenseApiClient(transport = transport, endpointProvider = { "https://mock/exec" }),
                deviceIdProvider = { did },
                nowEpochSecProvider = { now },
                elapsedMsProvider = { 10_000L }
            )
            mgr.initialize()
            val st = mgr.activateKey("MOCK-NON-CANONICAL")
            assertFalse("Non-canonical token MUST be rejected", st.isVip)
            assertEquals(LicenseStatus.INVALID_KEY, st.status)
            assertNull("Rejected token must not be persisted", storage.getToken())
            assertFalse(mgr.hasBypassProxyRelay())
        }
    }

    @Test
    fun maskMatrix_258048_and_262143_unlockVip_while_63_and_4032_rejectWithoutSaving() = runBlocking {
        val kp = generateMockKeyPair()
        val did = "11223344556677889900AABB"
        val now = 1_800_000_000L
        val iat = now - 60L
        val exp = now + 30L * 24L * 3600L

        for (validMask in listOf(258048, 262143)) {
            val storage = InMemoryStorage()
            val verifier = JvmCanonicalRs256Verifier(kp)
            var capturedAppId = ""
            val transport = object : LicenseHttpTransport {
                override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                    val req = JSONObject(jsonBody)
                    capturedAppId = req.getString("app_id")
                    val nonce = req.getString("nonce")
                    val token = signCanonicalToken(kp, did, validMask, iat, exp)
                    val resp = JSONObject().apply {
                        put("status", "ACTIVE")
                        put("nonce", nonce)
                        put("features_mask", validMask)
                        put("canonical_token", token)
                        put("server_time", now)
                        put("expires_at", exp)
                        put("rs256_exp", exp)
                    }
                    return HttpResponse(200, resp.toString(), now)
                }
            }
            val mgr = LicenseManager(
                context = null,
                storage = storage,
                verifier = verifier,
                apiClient = LicenseApiClient(transport = transport, endpointProvider = { "https://mock/exec" }),
                deviceIdProvider = { did },
                nowEpochSecProvider = { now },
                elapsedMsProvider = { 1_000L }
            )
            mgr.initialize()
            val st = mgr.activateKey("MOCK-KINOX-ONE-TIME-KEY")
            assertEquals("kinox_android", capturedAppId)
            assertTrue("Mask $validMask must unlock VIP", st.isVip)
            assertEquals(258048, st.effectiveMask)
            assertEquals(exp - now, st.vipRemainingSec)
            assertTrue(mgr.hasBypassProxyRelay())
            assertTrue(mgr.hasGlassTransparency())
            assertTrue(mgr.hasFullAdBlock())
            assertTrue(mgr.hasIntroSkip())
        }

        for (wrongMask in listOf(63, 4032)) {
            val storage = InMemoryStorage()
            val verifier = JvmCanonicalRs256Verifier(kp)
            val transport = object : LicenseHttpTransport {
                override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                    val req = JSONObject(jsonBody)
                    val token = signCanonicalToken(kp, did, wrongMask, iat, exp)
                    val resp = JSONObject().apply {
                        put("status", "ACTIVE")
                        put("nonce", req.getString("nonce"))
                        put("features_mask", wrongMask)
                        put("canonical_token", token)
                        put("server_time", now)
                    }
                    return HttpResponse(200, resp.toString(), now)
                }
            }
            val mgr = LicenseManager(
                context = null,
                storage = storage,
                verifier = verifier,
                apiClient = LicenseApiClient(transport = transport, endpointProvider = { "https://mock/exec" }),
                deviceIdProvider = { did },
                nowEpochSecProvider = { now },
                elapsedMsProvider = { 1_000L }
            )
            mgr.initialize()
            val st = mgr.activateKey("MOCK-OTHER-APP-KEY")
            assertFalse("Mask $wrongMask must be rejected", st.isVip)
            assertEquals(LicenseStatus.WRONG_APP, st.status)
            assertNull("Wrong-app key must not be persisted", storage.getKey())
            assertNull("Wrong-app token must not be persisted", storage.getToken())
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun vipRemainingMonotonicServerTimeAnd60sTicker_resistsClockRollbackAndAutoLocksOnExpiry() = runTest {
        val kp = generateMockKeyPair()
        val did = "CAFEBABE0011223344556677"
        val serverStart = 1_800_000_000L
        // Phone wall clock intentionally lags server time by 20 minutes to prove server_time anchoring
        var phoneWallSec = serverStart - 1200L
        var elapsedMs = 50_000L
        val exp = serverStart + 180L // 3 minutes total VIP validity

        val storage = InMemoryStorage()
        val verifier = JvmCanonicalRs256Verifier(kp)
        val transport = object : LicenseHttpTransport {
            override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                val req = JSONObject(jsonBody)
                val token = signCanonicalToken(kp, did, LicenseConstants.KINOX_MASK, serverStart - 10L, exp)
                val resp = JSONObject().apply {
                    put("status", "ACTIVE")
                    put("nonce", req.getString("nonce"))
                    put("features_mask", LicenseConstants.KINOX_MASK)
                    put("canonical_token", token)
                    put("server_time", serverStart)
                    put("expires_at", exp)
                    put("rs256_exp", exp)
                }
                return HttpResponse(200, resp.toString(), serverStart)
            }
        }

        val mgr = LicenseManager(
            context = null,
            storage = storage,
            verifier = verifier,
            apiClient = LicenseApiClient(transport = transport, endpointProvider = { "https://mock/exec" }),
            deviceIdProvider = { did },
            nowEpochSecProvider = { phoneWallSec },
            elapsedMsProvider = { elapsedMs }
        )
        mgr.initialize()
        val activated = mgr.activateKey("MOCK-TICKER-KEY")
        assertTrue(activated.isVip)
        assertEquals(180L, activated.vipRemainingSec)
        assertEquals("3m", LicenseManager.formatVipRemaining(activated.vipRemainingSec))

        val tickerJob = mgr.startVipTicker(this)
        runCurrent()
        assertEquals(180L, mgr.state.value.vipRemainingSec)

        // Advance 60s monotonically while phone wall clock is frozen (anti-clock-freeze!)
        elapsedMs += 60_000L
        advanceTimeBy(LicenseConstants.VIP_TICKER_INTERVAL_MS)
        runCurrent()
        assertTrue(mgr.state.value.isVip)
        assertEquals(120L, mgr.state.value.vipRemainingSec)
        assertEquals("2m", LicenseManager.formatVipRemaining(mgr.state.value.vipRemainingSec))

        // Advance another 60s -> 60s remaining
        elapsedMs += 60_000L
        advanceTimeBy(LicenseConstants.VIP_TICKER_INTERVAL_MS)
        runCurrent()
        assertTrue(mgr.state.value.isVip)
        assertEquals(60L, mgr.state.value.vipRemainingSec)

        // Advance another 60s -> hits exp (180s) -> auto-locks VIP on the 60s tick!
        elapsedMs += 60_000L
        advanceTimeBy(LicenseConstants.VIP_TICKER_INTERVAL_MS)
        runCurrent()
        assertFalse("VIP must auto-lock when monotonic remaining hits 0", mgr.state.value.isVip)
        assertEquals(LicenseStatus.EXPIRED, mgr.state.value.status)
        assertEquals(0L, mgr.state.value.vipRemainingSec)
        assertFalse(mgr.hasBypassProxyRelay())

        tickerJob.cancel()
    }

    @Test
    fun offlineOver3DaysDowngradesToFree_andRecoversWhenOnline() = runBlocking {
        val kp = generateMockKeyPair()
        val did = "AABBCCDDEEFF001122334455"
        var now = 1_800_000_000L
        var elapsed = 10_000L
        val exp = now + 30L * 24L * 3600L
        var online = true

        val storage = InMemoryStorage()
        val verifier = JvmCanonicalRs256Verifier(kp)
        val transport = object : LicenseHttpTransport {
            override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                if (!online) throw RuntimeException("No internet")
                val req = JSONObject(jsonBody)
                val token = signCanonicalToken(kp, did, LicenseConstants.KINOX_MASK, now - 60L, exp)
                val resp = JSONObject().apply {
                    put("status", "ACTIVE")
                    put("nonce", req.getString("nonce"))
                    put("features_mask", LicenseConstants.KINOX_MASK)
                    put("canonical_token", token)
                    put("server_time", now)
                    put("expires_at", exp)
                    put("rs256_exp", exp)
                    put("recheck_by", now + LicenseConstants.OFFLINE_GRACE_MAX_SEC)
                }
                return HttpResponse(200, resp.toString(), now)
            }
        }

        val mgr = LicenseManager(
            context = null,
            storage = storage,
            verifier = verifier,
            apiClient = LicenseApiClient(transport = transport, endpointProvider = { "https://mock/exec" }),
            deviceIdProvider = { did },
            nowEpochSecProvider = { now },
            elapsedMsProvider = { elapsed }
        )
        mgr.initialize()
        assertTrue(mgr.activateKey("MOCK-KEY-OFFLINE-TEST").isVip)

        // Roll back wall clock by 10 minutes while offline -> must fail closed!
        val savedNow = now
        now -= 600L
        val rolledBack = mgr.refreshOfflineState()
        assertFalse(rolledBack.isVip)
        assertEquals(LicenseStatus.OFFLINE_GRACE_EXCEEDED, rolledBack.status)
        now = savedNow

        // Within 3 days (2d 23h) -> still VIP
        now = savedNow + LicenseConstants.OFFLINE_GRACE_MAX_SEC - 3600L
        elapsed = 10_000L + (LicenseConstants.OFFLINE_GRACE_MAX_SEC - 3600L) * 1000L
        val within3d = mgr.refreshOfflineState()
        assertTrue(within3d.isVip)
        assertEquals(3600L, within3d.offlineRemainingSec)

        // Advance 3 days + 10 seconds while offline -> must downgrade smoothly to Free
        online = false
        now = savedNow + LicenseConstants.OFFLINE_GRACE_MAX_SEC + 10L
        elapsed = 10_000L + (LicenseConstants.OFFLINE_GRACE_MAX_SEC + 10L) * 1000L
        val downgraded = mgr.reverifyOnline()
        assertFalse(downgraded.isVip)
        assertEquals(LicenseStatus.OFFLINE_GRACE_EXCEEDED, downgraded.status)
        assertFalse(mgr.hasBypassProxyRelay())
        assertFalse(mgr.hasGlassTransparency())
        assertFalse(mgr.hasFullAdBlock())
        assertFalse(mgr.hasIntroSkip())

        // Verify Free basic fallback policy values
        assertEquals(BypassMode.OFF, KinoXVipGate.effectiveBypassMode(BypassMode.MANUAL_PROXY, false))
        assertEquals(BypassMode.OFF, KinoXVipGate.effectiveBypassMode(BypassMode.DPI, false))
        assertFalse(KinoXVipGate.allowPlayerProxyRelay(false))
        assertEquals(68, KinoXVipGate.effectiveGlassTransparency(95, false))
        assertEquals(AdBlockLevel.LIGHT, KinoXVipGate.effectiveAdBlockLevel(AdBlockLevel.STRICT, false))
        assertEquals(60, KinoXVipGate.effectiveIntroSkipSeconds(120, false))

        // Network returns -> auto reverifyOnline recovers VIP seamlessly
        online = true
        val recovered = mgr.reverifyOnline()
        assertTrue("VIP must auto-recover when network returns", recovered.isVip)
        assertEquals(LicenseStatus.ACTIVE, recovered.status)
        assertTrue(mgr.hasBypassProxyRelay())
        assertTrue(mgr.hasGlassTransparency())
        assertTrue(mgr.hasFullAdBlock())
        assertTrue(mgr.hasIntroSkip())
    }

    @Test
    fun serverMsFieldsAndOfflineCappedTokenExp_displayRealExpiryNotThreeDayCap() = runBlocking {
        // Regression: 30-day combo key showed expiry +3 days and EXPIRED.
        // Backend sends expires_at/server_time/recheck_by in epoch ms and
        // the signed token exp/rs256_exp capped at the 3-day offline window.
        val kp = generateMockKeyPair()
        val did = "AABBCCDDEEFF001122334455"
        var now = 1_800_000_000L
        var elapsed = 10_000L
        val realExp = now + 30L * 24L * 3600L
        val tokenExp = now + LicenseConstants.OFFLINE_GRACE_MAX_SEC
        val storage = InMemoryStorage()
        val verifier = JvmCanonicalRs256Verifier(kp)
        val transport = object : LicenseHttpTransport {
            override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                val req = JSONObject(jsonBody)
                val token = signCanonicalToken(kp, did, 262143, now - 60L, tokenExp)
                val resp = JSONObject().apply {
                    put("status", "ACTIVE")
                    put("nonce", req.getString("nonce"))
                    put("features_mask", 262143)
                    put("canonical_token", token)
                    put("server_time", now * 1000L)
                    put("expires_at", realExp * 1000L)
                    put("rs256_exp", tokenExp)
                    put("recheck_by", tokenExp * 1000L)
                }
                return HttpResponse(200, resp.toString(), now)
            }
        }
        val mgr = LicenseManager(
            context = null,
            storage = storage,
            verifier = verifier,
            apiClient = LicenseApiClient(transport = transport, endpointProvider = { "https://mock/exec" }),
            deviceIdProvider = { did },
            nowEpochSecProvider = { now },
            elapsedMsProvider = { elapsed }
        )
        mgr.initialize()
        val activated = mgr.activateKey("MOCK-COMBO-30D")
        assertTrue("ms server_time must not read as expired", activated.isVip)
        assertEquals("displayed expiry is the real 30-day expiry", realExp, activated.expiresAtEpochSec)
        assertEquals(30L * 24L * 3600L, activated.vipRemainingSec)
        assertEquals(
            "offline remaining stays the separate 3-day ceiling",
            LicenseConstants.OFFLINE_GRACE_MAX_SEC, activated.offlineRemainingSec
        )

        // Past the offline cap/token exp, still 27 days of real validity:
        // must report offline-grace, never key EXPIRED, and keep real expiry.
        now += LicenseConstants.OFFLINE_GRACE_MAX_SEC + 10L
        elapsed += (LicenseConstants.OFFLINE_GRACE_MAX_SEC + 10L) * 1000L
        val offline = mgr.refreshOfflineState()
        assertFalse(offline.isVip)
        assertEquals(LicenseStatus.OFFLINE_GRACE_EXCEEDED, offline.status)
        assertEquals(realExp, offline.expiresAtEpochSec)
        assertEquals(27L * 24L * 3600L - 10L, offline.vipRemainingSec)
        assertEquals(0L, offline.offlineRemainingSec)
    }

    @Test
    fun realExpiryBeforeTokenCap_revokesAfterFiveMinuteOfflineGrace_notThreeDayCap() = runBlocking {
        // Phúc chốt 25/12: còn hạn thì trần offline 3 ngày giữ nguyên;
        // hết hạn thật thì offline thêm tối đa 5 phút rồi thu hồi VIP,
        // kể cả khi signed token/recheck còn tới trần 3 ngày.
        val kp = generateMockKeyPair()
        val did = "AABBCCDDEEFF001122334455"
        var now = 1_800_000_000L
        var elapsed = 10_000L
        val realExp = now + 3600L // key thật còn 1 giờ
        val tokenExp = now + LicenseConstants.OFFLINE_GRACE_MAX_SEC // token trần 3 ngày
        val storage = InMemoryStorage()
        val verifier = JvmCanonicalRs256Verifier(kp)
        val transport = object : LicenseHttpTransport {
            override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                val req = JSONObject(jsonBody)
                val token = signCanonicalToken(kp, did, LicenseConstants.KINOX_MASK, now - 60L, tokenExp)
                val resp = JSONObject().apply {
                    put("status", "ACTIVE")
                    put("nonce", req.getString("nonce"))
                    put("features_mask", LicenseConstants.KINOX_MASK)
                    put("canonical_token", token)
                    put("server_time", now * 1000L)
                    put("expires_at", realExp * 1000L)
                    put("rs256_exp", tokenExp)
                    put("recheck_by", tokenExp * 1000L)
                }
                return HttpResponse(200, resp.toString(), now)
            }
        }
        val mgr = LicenseManager(
            context = null,
            storage = storage,
            verifier = verifier,
            apiClient = LicenseApiClient(transport = transport, endpointProvider = { "https://mock/exec" }),
            deviceIdProvider = { did },
            nowEpochSecProvider = { now },
            elapsedMsProvider = { elapsed }
        )
        mgr.initialize()
        val activated = mgr.activateKey("MOCK-REAL-EXP-1H")
        assertTrue(activated.isVip)
        assertEquals("real expiry wins over the later token cap", realExp, activated.expiresAtEpochSec)
        assertEquals(3600L, activated.vipRemainingSec)
        assertEquals(
            "offline ceiling stays the separate 3-day cap while entitled",
            LicenseConstants.OFFLINE_GRACE_MAX_SEC, activated.offlineRemainingSec
        )

        // Real expiry + 299s: still inside the 5-minute offline grace.
        var advanceSec = 3600L + LicenseConstants.POST_EXPIRY_OFFLINE_GRACE_SEC - 1L
        now += advanceSec
        elapsed += advanceSec * 1000L
        val inGrace = mgr.tickRemaining()
        assertTrue("VIP may run at most 5m past real expiry", inGrace.isVip)
        assertEquals(1L, inGrace.vipRemainingSec)
        assertTrue(mgr.hasBypassProxyRelay())
        assertTrue(mgr.hasFullAdBlockFast())

        // Real expiry + 300s: revoke to Free even though the native
        // token and the 3-day offline ceiling are still running.
        advanceSec = 1L
        now += advanceSec
        elapsed += advanceSec * 1000L
        // The request hot path must reject at the boundary even before the UI ticker.
        assertFalse(mgr.hasFullAdBlockFast())
        val revoked = mgr.tickRemaining()
        assertFalse("VIP must revoke at real expiry + 5m", revoked.isVip)
        assertEquals(LicenseStatus.EXPIRED, revoked.status)
        assertEquals(realExp, revoked.expiresAtEpochSec)
        assertEquals(0L, revoked.vipRemainingSec)
        assertEquals(0L, revoked.offlineRemainingSec)
        assertFalse(mgr.isVipActiveNow())
        assertFalse(mgr.hasBypassProxyRelay())
        assertFalse(mgr.hasFullAdBlock())

        // Still EXPIRED (not offline-grace) well before the 3-day cap.
        advanceSec = 24L * 3600L
        now += advanceSec
        elapsed += advanceSec * 1000L
        val later = mgr.refreshOfflineState()
        assertFalse(later.isVip)
        assertEquals(LicenseStatus.EXPIRED, later.status)
    }


    @Test
    fun trustedNow_rebootHighWaterAdvancesOneToOne_rollbackCannotExtendVip() = runBlocking {
        // Regression: post-reboot trustedNow re-added the whole boot
        // elapsed to an already-updated high-water mark on every
        // sample, so it compounded and revoked VIP early. It must
        // advance exactly 1:1 with real time, and a rolled-back wall
        // clock must never pull it below the high-water floor.
        val kp = generateMockKeyPair()
        val did = "00112233445566778899AABB"
        val serverStart = 1_800_000_000L
        var wall = serverStart
        var elapsed = 100_000_000L
        val realExp = serverStart + 30L * 24L * 3600L
        val tokenExp = serverStart + LicenseConstants.OFFLINE_GRACE_MAX_SEC
        val storage = InMemoryStorage()
        val transport = object : LicenseHttpTransport {
            override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                val req = JSONObject(jsonBody)
                val token = signCanonicalToken(kp, did, 262143, serverStart - 60L, tokenExp)
                val resp = JSONObject().apply {
                    put("status", "ACTIVE")
                    put("nonce", req.getString("nonce"))
                    put("features_mask", 262143)
                    put("canonical_token", token)
                    put("server_time", serverStart)
                    put("expires_at", realExp)
                    put("rs256_exp", tokenExp)
                    put("recheck_by", tokenExp)
                }
                return HttpResponse(200, resp.toString(), serverStart)
            }
        }
        val mgr = LicenseManager(
            context = null,
            storage = storage,
            verifier = JvmCanonicalRs256Verifier(kp),
            apiClient = LicenseApiClient(transport = transport, endpointProvider = { "https://mock/exec" }),
            deviceIdProvider = { did },
            nowEpochSecProvider = { wall },
            elapsedMsProvider = { elapsed }
        )
        mgr.initialize()
        assertTrue(mgr.activateKey("MOCK-TRUSTEDNOW-REBOOT").isVip)

        // One hour of normal use: high-water = serverStart + 3600.
        wall += 3600L
        elapsed += 3600_000L
        val used = mgr.refreshOfflineState()
        assertTrue(used.isVip)
        assertEquals(30L * 24L * 3600L - 3600L, used.vipRemainingSec)

        // Reboot (elapsedRealtime restarts) + wall rolled back to
        // serverStart + 600. Sample 10 times, 60s apart: trustedNow
        // must stay on the high-water floor and advance 1:1 only.
        elapsed = 60_000L
        wall = serverStart + 600L
        var state = used
        repeat(10) {
            elapsed += 60_000L
            wall += 60L
            state = mgr.refreshOfflineState()
            assertTrue("rollback after reboot must not kill or extend VIP", state.isVip)
        }
        // trustedNow = (serverStart + 3600) + 660s of boot time.
        assertEquals(
            "trustedNow advances 1:1 after reboot, never compounds",
            30L * 24L * 3600L - 4260L,
            state.vipRemainingSec
        )

        // Wall rolled back before the verify moment: fail closed.
        wall = serverStart - 600L
        val rolledBack = mgr.refreshOfflineState()
        assertFalse(rolledBack.isVip)
        assertEquals(LicenseStatus.OFFLINE_GRACE_EXCEEDED, rolledBack.status)
    }

    @Test
    fun knownBootReboot_longUptimeAndRepeatedReboot_preserveDeadlineRejectRollback() = runBlocking {
        val kp = generateMockKeyPair()
        val did = "00112233445566778899AABB"
        val serverStart = 1_800_000_000L
        var wall = serverStart
        var elapsed = 1_000L
        val realExp = serverStart + 30L * 24L * 3600L
        val tokenExp = serverStart + LicenseConstants.OFFLINE_GRACE_MAX_SEC
        val storage = InMemoryStorage().apply { bootCount = 100 }
        val transport = object : LicenseHttpTransport {
            override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                val req = JSONObject(jsonBody)
                val token = signCanonicalToken(kp, did, 262143, serverStart - 60L, tokenExp)
                val resp = JSONObject().apply {
                    put("status", "ACTIVE")
                    put("nonce", req.getString("nonce"))
                    put("features_mask", 262143)
                    put("canonical_token", token)
                    put("server_time", serverStart)
                    put("expires_at", realExp)
                    put("rs256_exp", tokenExp)
                    put("recheck_by", tokenExp)
                }
                return HttpResponse(200, resp.toString(), serverStart)
            }
        }
        fun newManager() = LicenseManager(
            context = null,
            storage = storage,
            verifier = JvmCanonicalRs256Verifier(kp),
            apiClient = LicenseApiClient(transport = transport, endpointProvider = { "https://mock/exec" }),
            deviceIdProvider = { did },
            nowEpochSecProvider = { wall },
            elapsedMsProvider = { elapsed }
        )
        val mgr = newManager()
        mgr.initialize()
        assertTrue(mgr.activateKey("MOCK-TRUSTEDNOW-REBOOT").isVip)


        // Actual reboot, but new uptime exceeds the verification uptime
        // and the last sampled uptime. Boot count, not uptime comparison,
        // distinguishes it. The wall clock reflects powered-off time.
        storage.bootCount++
        elapsed = 5_000L
        wall = serverStart + 86400L
        val restarted = newManager().also { it.initialize() }
        assertTrue(restarted.state.value.isVip)
        assertEquals(realExp - wall, restarted.state.value.vipRemainingSec)
        assertEquals(tokenExp - wall, restarted.state.value.offlineRemainingSec)
        val remaining = restarted.state.value.vipRemainingSec
        repeat(20) { restarted.refreshOfflineState() }
        assertEquals(remaining, restarted.state.value.vipRemainingSec)
        // Another reboot with rolled-back wall must fail closed, key retained.
        storage.bootCount++
        elapsed = 10_000L
        wall -= 3600L
        val rollback = newManager().also { it.initialize() }
        assertFalse(rollback.state.value.isVip)
        assertTrue(rollback.hasSavedKey())
        // Correct clock restores legitimately, but never beyond the original signed deadline.
        wall = tokenExp + 1
        assertFalse(rollback.refreshOfflineState().isVip)
    }

    @Test
    fun transientHttpAndAmbiguousResponsesNotInvalidKey_explicitDenialStillAuthoritative() = runBlocking {
        var code = 429
        var responseBody = ""
        val api = LicenseApiClient(
            endpointProvider = { "https://mock/exec" },
            transport = object : LicenseHttpTransport {
                override suspend fun postJson(url: String, jsonBody: String) =
                    HttpResponse(code, responseBody, null)
            }
        )
        for ((http, body) in listOf(429 to "", 503 to "", 403 to "{}",
                200 to "{}", 200 to "{\"status\":\"UNAVAILABLE\"}")) {
            code = http
            responseBody = body
            assertTrue(api.verify("SAVED", "DEVICE") is LicenseApiResult.NetworkError)
        }
        code = 403
        responseBody = "{\"status\":\"LOCKED\"}"
        assertEquals("LOCKED", (api.verify("SAVED", "DEVICE") as LicenseApiResult.Rejected).code)
        code = 200
        responseBody = "{\"status\":\"EXPIRED\"}"
        assertEquals("EXPIRED", (api.verify("SAVED", "DEVICE") as LicenseApiResult.Rejected).code)
        responseBody = "{\"status\":\"INVALID_KEY\"}"
        assertEquals("INVALID_KEY", (api.verify("SAVED", "DEVICE") as LicenseApiResult.Rejected).code)
    }

    @Test
    fun automaticRecovery_savedKeyRetriesAfterTransientFailureAndDailyTokenExpiry() = runBlocking {
        val kp = generateMockKeyPair()
        val did = "00112233445566778899AABB"
        val serverStart = 1_800_000_000L
        var wall = serverStart
        var elapsed = 1_000L
        val realExp = serverStart + 30L * 24L * 3600L
        var tokenExp = serverStart + 86400L
        var fail = false
        var requests = 0
        val storage = InMemoryStorage().apply { bootCount = 100 }
        val transport = object : LicenseHttpTransport {
            override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                requests++
                if (fail) throw java.io.IOException("offline")
                val req = JSONObject(jsonBody)
                val token = signCanonicalToken(kp, did, 262143, wall - 60L, tokenExp)
                val resp = JSONObject().apply {
                    put("status", "ACTIVE")
                    put("nonce", req.getString("nonce"))
                    put("features_mask", 262143)
                    put("canonical_token", token)
                    put("server_time", wall)
                    put("expires_at", realExp)
                    put("rs256_exp", tokenExp)
                    put("recheck_by", tokenExp)
                }
                return HttpResponse(200, resp.toString(), wall)
            }
        }
        fun newManager() = LicenseManager(
            context = null,
            storage = storage,
            verifier = JvmCanonicalRs256Verifier(kp),
            apiClient = LicenseApiClient(transport = transport, endpointProvider = { "https://mock/exec" }),
            deviceIdProvider = { did },
            nowEpochSecProvider = { wall },
            elapsedMsProvider = { elapsed }
        )
        val mgr = newManager()
        mgr.initialize()
        assertTrue(mgr.activateKey("MOCK-TRUSTEDNOW-REBOOT").isVip)



        assertEquals(1, requests)
        // Daily token ends while real entitlement remains and network stays online.
        wall = tokenExp + 1
        elapsed += 86401_000L
        assertFalse(mgr.tickRemaining().isVip)
        fail = true
        assertFalse(mgr.recoverOnlineIfNeeded().isVip)
        assertTrue(mgr.hasSavedKey())
        assertEquals(2, requests)
        mgr.recoverOnlineIfNeeded(force = true)
        assertEquals(2, requests)
        fail = false
        elapsed += 60_000L
        wall += 60L
        tokenExp = wall + 86400L
        assertTrue(mgr.recoverOnlineIfNeeded().isVip)
        assertEquals(3, requests)
        assertEquals(realExp - wall, mgr.state.value.vipRemainingSec)
    }

    @Test
    fun trustedNow_forwardWallJumpRevokesOffline_onlineServerAnchorRecovers() = runBlocking {
        // Tua giờ tiến: trustedNow/high-water jump with the wall clock
        // and VIP revokes offline even after the wall is set back.
        // Only a fresh online server anchor resets the floor.
        val kp = generateMockKeyPair()
        val did = "00112233445566778899AABB"
        val serverStart = 1_800_000_000L
        var serverNow = serverStart
        var wall = serverStart
        var elapsed = 10_000L
        val realExp = serverStart + 30L * 24L * 3600L
        val storage = InMemoryStorage()
        val transport = object : LicenseHttpTransport {
            override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                val req = JSONObject(jsonBody)
                val tokenExp = serverNow + LicenseConstants.OFFLINE_GRACE_MAX_SEC
                val token = signCanonicalToken(kp, did, 262143, serverNow - 60L, tokenExp)
                val resp = JSONObject().apply {
                    put("status", "ACTIVE")
                    put("nonce", req.getString("nonce"))
                    put("features_mask", 262143)
                    put("canonical_token", token)
                    put("server_time", serverNow)
                    put("expires_at", realExp)
                    put("rs256_exp", tokenExp)
                    put("recheck_by", tokenExp)
                }
                return HttpResponse(200, resp.toString(), serverNow)
            }
        }
        val mgr = LicenseManager(
            context = null,
            storage = storage,
            verifier = JvmCanonicalRs256Verifier(kp),
            apiClient = LicenseApiClient(transport = transport, endpointProvider = { "https://mock/exec" }),
            deviceIdProvider = { did },
            nowEpochSecProvider = { wall },
            elapsedMsProvider = { elapsed }
        )
        mgr.initialize()
        assertTrue(mgr.activateKey("MOCK-TRUSTEDNOW-FORWARD").isVip)

        // Wall jumps 10 days forward while offline: past the 3-day
        // offline ceiling, VIP must drop.
        wall += 10L * 24L * 3600L
        elapsed += 3600_000L
        val jumped = mgr.refreshOfflineState()
        assertFalse(jumped.isVip)

        // Wall set back to near-normal: high-water floor still holds,
        // VIP does not come back offline.
        wall = serverStart + 7200L
        elapsed += 3600_000L
        val setBack = mgr.refreshOfflineState()
        assertFalse("setting the wall back must not resurrect VIP offline", setBack.isVip)

        // Online reverify: server anchor (serverStart + 7200) is
        // authoritative, resets the poisoned high-water, VIP returns
        // with the real remaining time.
        serverNow = serverStart + 7200L
        val recovered = mgr.reverifyOnline()
        assertTrue("online server anchor must recover VIP", recovered.isVip)
        assertEquals(realExp, recovered.expiresAtEpochSec)
        assertEquals(30L * 24L * 3600L - 7200L, recovered.vipRemainingSec)
    }

    @Test
    fun resignedApkDropsVipCleanlyWithoutCrash() {
        val kp = generateMockKeyPair()
        val storage = InMemoryStorage()
        val verifier = JvmCanonicalRs256Verifier(
            kp,
            actualCertDer = "TAMPERED-CERT".toByteArray(StandardCharsets.UTF_8),
            compiledExpectedCertSha256 = sha256LowerHex("REAL-CERT".toByteArray(StandardCharsets.UTF_8))
        )
        val mgr = LicenseManager(
            context = null,
            storage = storage,
            verifier = verifier,
            apiClient = LicenseApiClient(
                transport = object : LicenseHttpTransport {
                    override suspend fun postJson(url: String, jsonBody: String) = HttpResponse(200, "{}")
                },
                endpointProvider = { "https://mock/exec" }
            ),
            deviceIdProvider = { "DEADBEEF0011223344556677" }
        )
        mgr.initialize()
        assertFalse(mgr.state.value.isVip)
        assertEquals(LicenseStatus.TAMPERED_RESIGNED, mgr.state.value.status)
        assertFalse(mgr.hasBypassProxyRelay())
        assertFalse(mgr.hasFullAdBlock())
    }

    @Test
    fun threeAppComboSimulation_sharedVectorsAcrossP2M_P2MDEX_KinoX() {
        val kp = generateMockKeyPair()
        val sharedDid = DeviceIdProvider.computeDeviceId("99887766554433221122334455667788", "aabbccddeeff0011", "samsung", "SM-S928B", "qcom") { "fb" }
        val wrongDid = DeviceIdProvider.computeDeviceId("11112222333344445555666677778888", "1122334455667788", "xiaomi", "24031PN0DC", "qcom") { "fb" }
        val now = 1_800_000_000L
        val iat = now - 60L
        val expOk = now + 30L * 24L * 3600L

        val realCert = "FIXED-APP-CERT".toByteArray(StandardCharsets.UTF_8)
        val realSha = sha256LowerHex(realCert)
        val badCert = "RESIGNED-APP-CERT".toByteArray(StandardCharsets.UTF_8)

        fun evalApp(
            appMask: Int,
            token: String,
            did: String,
            evalNow: Long = now,
            lastVerified: Long = now,
            elapsedMs: Long = 0L,
            certOk: Boolean = true
        ): NativeVerifyResult {
            val v = JvmCanonicalRs256Verifier(
                keyPair = kp,
                appMask = appMask,
                actualCertDer = if (certOk) realCert else badCert,
                compiledExpectedCertSha256 = realSha
            )
            v.verifyAppSignature(null)
            return v.verifyRs256Token(token, did, "app", evalNow, lastVerified, elapsedMs, 0L)
        }

        val tokCombo = signCanonicalToken(kp, sharedDid, LicenseConstants.COMBO_MASK, iat, expOk)
        val tokP2m = signCanonicalToken(kp, sharedDid, LicenseConstants.P2M_MASK, iat, expOk)
        val tokDex = signCanonicalToken(kp, sharedDid, LicenseConstants.P2MDEX_MASK, iat, expOk)
        val tokKinox = signCanonicalToken(kp, sharedDid, LicenseConstants.KINOX_MASK, iat, expOk)
        val tokExpired = signCanonicalToken(kp, sharedDid, LicenseConstants.COMBO_MASK, now - 3600L, now - 1L)

        // Combo 262143 opens all 3 apps with exact effective masks 63 / 4032 / 258048
        assertEquals(63, evalApp(LicenseConstants.P2M_MASK, tokCombo, sharedDid).effectiveMask)
        assertEquals(4032, evalApp(LicenseConstants.P2MDEX_MASK, tokCombo, sharedDid).effectiveMask)
        assertEquals(258048, evalApp(LicenseConstants.KINOX_MASK, tokCombo, sharedDid).effectiveMask)

        // Single-app masks only open their own app
        assertEquals(LicenseConstants.NATIVE_STATUS_ACTIVE, evalApp(LicenseConstants.P2M_MASK, tokP2m, sharedDid).status)
        assertEquals(LicenseConstants.NATIVE_STATUS_WRONG_APP, evalApp(LicenseConstants.P2MDEX_MASK, tokP2m, sharedDid).status)
        assertEquals(LicenseConstants.NATIVE_STATUS_WRONG_APP, evalApp(LicenseConstants.KINOX_MASK, tokP2m, sharedDid).status)

        assertEquals(LicenseConstants.NATIVE_STATUS_WRONG_APP, evalApp(LicenseConstants.P2M_MASK, tokDex, sharedDid).status)
        assertEquals(LicenseConstants.NATIVE_STATUS_ACTIVE, evalApp(LicenseConstants.P2MDEX_MASK, tokDex, sharedDid).status)
        assertEquals(LicenseConstants.NATIVE_STATUS_WRONG_APP, evalApp(LicenseConstants.KINOX_MASK, tokDex, sharedDid).status)

        assertEquals(LicenseConstants.NATIVE_STATUS_WRONG_APP, evalApp(LicenseConstants.P2M_MASK, tokKinox, sharedDid).status)
        assertEquals(LicenseConstants.NATIVE_STATUS_WRONG_APP, evalApp(LicenseConstants.P2MDEX_MASK, tokKinox, sharedDid).status)
        assertEquals(LicenseConstants.NATIVE_STATUS_ACTIVE, evalApp(LicenseConstants.KINOX_MASK, tokKinox, sharedDid).status)

        // Shared negative vectors across all 3 apps
        for (appMask in listOf(LicenseConstants.P2M_MASK, LicenseConstants.P2MDEX_MASK, LicenseConstants.KINOX_MASK)) {
            assertEquals(LicenseConstants.NATIVE_STATUS_DEVICE_MISMATCH, evalApp(appMask, tokCombo, wrongDid).status)
            assertEquals(LicenseConstants.NATIVE_STATUS_EXPIRED, evalApp(appMask, tokExpired, sharedDid).status)
            assertEquals(
                LicenseConstants.NATIVE_STATUS_ACTIVE,
                evalApp(appMask, tokCombo, sharedDid, elapsedMs = (LicenseConstants.OFFLINE_GRACE_MAX_SEC - 60L) * 1000L).status
            )
            assertEquals(
                LicenseConstants.NATIVE_STATUS_OFFLINE_EXPIRED,
                evalApp(appMask, tokCombo, sharedDid, elapsedMs = (LicenseConstants.OFFLINE_GRACE_MAX_SEC + 1L) * 1000L).status
            )
            assertEquals(
                LicenseConstants.NATIVE_STATUS_TAMPERED,
                evalApp(appMask, tokCombo, sharedDid, certOk = false).status
            )
        }
    }
    @Test
    fun legacyMissingRealExpiry_old86400Token_failClosedFree_onlineSyncRestores() = runBlocking {
        // Phúc 25/12: key hết hạn thật 21:44, tắt mạng, KinoX vẫn VIP
        // 23h47 vì token cũ 86400s bị dùng làm hạn thật. Legacy install
        // không có realExpiresAt phải fail-closed Free, không bịa
        // remaining từ token; đồng bộ online có expires_at mới mở lại.
        val kp = generateMockKeyPair()
        val did = "AABBCCDDEEFF001122334455"
        var now = 1_800_000_000L
        var elapsed = 10_000L
        val oldTokenExp = now + 86_400L
        val storage = InMemoryStorage()
        val oldToken = signCanonicalToken(kp, did, 262143, now - 60L, oldTokenExp)
        storage.saveActivation(oldToken, "MOCK-LEGACY-86400", now, elapsed, oldTokenExp, now, true)
        // Deliberately NO saveRealExpiresAtEpochSec: legacy state.
        var serverRealExp = 0L
        val transport = object : LicenseHttpTransport {
            override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                val req = JSONObject(jsonBody)
                val token = signCanonicalToken(kp, did, 262143, now - 60L, now + 86_400L)
                val resp = JSONObject().apply {
                    put("status", "ACTIVE")
                    put("nonce", req.getString("nonce"))
                    put("features_mask", 262143)
                    put("canonical_token", token)
                    put("server_time", now)
                    if (serverRealExp > 0L) put("expires_at", serverRealExp)
                    put("rs256_exp", now + 86_400L)
                    put("recheck_by", now + 86_400L)
                }
                return HttpResponse(200, resp.toString(), now)
            }
        }
        fun newMgr() = LicenseManager(
            context = null,
            storage = storage,
            verifier = JvmCanonicalRs256Verifier(kp),
            apiClient = LicenseApiClient(transport = transport, endpointProvider = { "https://mock/exec" }),
            deviceIdProvider = { did },
            nowEpochSecProvider = { now },
            elapsedMsProvider = { elapsed }
        )
        val mgr = newMgr()
        mgr.initialize()
        assertFalse("legacy token alone must not grant VIP", mgr.state.value.isVip)
        assertEquals(0L, mgr.state.value.expiresAtEpochSec)
        assertEquals(0L, mgr.state.value.vipRemainingSec)
        assertFalse(mgr.tickRemaining().isVip)
        assertFalse(mgr.isVipActiveNow())
        assertFalse(mgr.hasBypassProxyRelay())

        // Server ACTIVE but still no expires_at (only rs256_exp=86400):
        // still Free, remaining never invented from the token window.
        val noRealExp = mgr.reverifyOnline()
        assertFalse(noRealExp.isVip)
        assertEquals(0L, noRealExp.expiresAtEpochSec)
        assertEquals(0L, noRealExp.vipRemainingSec)

        // Proper online sync with the real expiry restores VIP with
        // the REAL remaining (1h), not the 86400s token window.
        serverRealExp = now + 3600L
        val synced = mgr.reverifyOnline()
        assertTrue(synced.isVip)
        assertEquals(serverRealExp, synced.expiresAtEpochSec)
        assertEquals(3600L, synced.vipRemainingSec)

        // Legacy cache with a previously synthesized expiry must also
        // remain Free after upgrade, not just a cache with no expiry.
        storage.saveRealExpiresAtEpochSec(now + 86_400L)
        storage.verifiedCacheCurrent = false
        val migrated = newMgr()
        migrated.initialize()
        assertFalse(migrated.state.value.isVip)
        assertFalse(migrated.tickRemaining().isVip)
        assertTrue(migrated.reverifyOnline().isVip)
        assertEquals(3600L, migrated.state.value.vipRemainingSec)

        // A fresh response for this same key without expires_at may not
        // leave an authoritative cached token behind on restart.
        serverRealExp = 0L
        assertFalse(migrated.reverifyOnline().isVip)
        assertFalse(migrated.tickRemaining().isVip)
        val restarted = newMgr()
        restarted.initialize()
        assertFalse(restarted.state.value.isVip)
        assertFalse(restarted.hasBypassProxyRelay())
        serverRealExp = now + 3600L
        assertTrue(restarted.reverifyOnline().isVip)
    }

    @Test
    fun expiredTombstone_survivesRestartRollbackClearOldTokenAutoReverify_newExpiryReopens() = runBlocking {
        val kp = generateMockKeyPair()
        val did = "AABBCCDDEEFF001122334455"
        val start = 1_800_000_000L
        var now = start
        var elapsed = 10_000L
        val realExp = start + 3600L
        val tokenExp = start + LicenseConstants.OFFLINE_GRACE_MAX_SEC
        val storage = InMemoryStorage()
        var serverNow = start
        var serverRealExp = realExp
        val transport = object : LicenseHttpTransport {
            override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                val req = JSONObject(jsonBody)
                val token = signCanonicalToken(
                    kp, did, 262143, serverNow - 60L,
                    serverNow + LicenseConstants.OFFLINE_GRACE_MAX_SEC
                )
                val resp = JSONObject().apply {
                    put("status", "ACTIVE")
                    put("nonce", req.getString("nonce"))
                    put("features_mask", 262143)
                    put("canonical_token", token)
                    put("server_time", serverNow)
                    put("expires_at", serverRealExp)
                    put("rs256_exp", serverNow + LicenseConstants.OFFLINE_GRACE_MAX_SEC)
                    put("recheck_by", serverNow + LicenseConstants.OFFLINE_GRACE_MAX_SEC)
                }
                return HttpResponse(200, resp.toString(), serverNow)
            }
        }
        fun newMgr() = LicenseManager(
            context = null,
            storage = storage,
            verifier = JvmCanonicalRs256Verifier(kp),
            apiClient = LicenseApiClient(transport = transport, endpointProvider = { "https://mock/exec" }),
            deviceIdProvider = { did },
            nowEpochSecProvider = { now },
            elapsedMsProvider = { elapsed }
        )
        val mgr = newMgr()
        mgr.initialize()
        assertTrue(mgr.activateKey("MOCK-TOMBSTONE").isVip)
        val oldToken = storage.getToken()!!
        assertEquals(tokenExp, start + LicenseConstants.OFFLINE_GRACE_MAX_SEC)

        // +299s past real expiry: grace. +300s: revoke + tombstone,
        // even though the previously published state said VIP.
        var advance = 3600L + LicenseConstants.POST_EXPIRY_OFFLINE_GRACE_SEC - 1L
        now += advance; elapsed += advance * 1000L
        assertTrue(mgr.tickRemaining().isVip)
        assertEquals(1L, mgr.state.value.vipRemainingSec)
        advance = 1L
        now += advance; elapsed += advance * 1000L
        assertTrue("stale state still says VIP before the tick", mgr.state.value.isVip)
        val revoked = mgr.tickRemaining()
        assertFalse(revoked.isVip)
        assertEquals(LicenseStatus.EXPIRED, revoked.status)
        assertEquals(realExp, storage.getRevokedRealExpiresAtEpochSec())
        assertFalse(mgr.isVipActiveNow())
        assertFalse(mgr.hasBypassProxyRelay())

        // Clock rollback + reboot (elapsed restarts): still Free.
        now = start + 600L
        elapsed = 60_000L
        assertFalse(mgr.refreshOfflineState().isVip)
        assertEquals(LicenseStatus.EXPIRED, mgr.state.value.status)

        // Restart (new manager, same storage): still Free.
        val restarted = newMgr()
        restarted.initialize()
        assertFalse(restarted.state.value.isVip)
        assertEquals(LicenseStatus.EXPIRED, restarted.state.value.status)
        assertFalse(restarted.hasFullAdBlock())

        // clearLicense must not erase the tombstone.
        restarted.clearLicense()
        assertEquals(realExp, storage.getRevokedRealExpiresAtEpochSec())
        assertFalse(restarted.state.value.isVip)

        // Restoring the old token/state by hand: still Free offline.
        storage.saveActivation(oldToken, "MOCK-TOMBSTONE", start, 10_000L, tokenExp, start, true)
        storage.saveRealExpiresAtEpochSec(realExp)
        now = start + 600L
        elapsed = 120_000L
        assertFalse(restarted.refreshOfflineState().isVip)
        assertFalse(restarted.tickRemaining().isVip)

        // Auto-reverify/network return with the OLD expiry: no resurrection.
        serverNow = realExp + 3600L
        now = serverNow
        elapsed += 3600_000L
        serverRealExp = realExp
        val autoOld = restarted.reverifyOnline()
        assertFalse("old-expiry ACTIVE must not resurrect VIP", autoOld.isVip)
        assertEquals(LicenseStatus.EXPIRED, autoOld.status)
        assertFalse(restarted.refreshOfflineState().isVip)

        // Fresh server ACTIVE with a NEW real expiry > tombstone and
        // > server_time: VIP legitimately returns.
        serverRealExp = serverNow + 30L * 24L * 3600L
        val renewed = restarted.reverifyOnline()
        assertTrue(renewed.isVip)
        assertEquals(serverRealExp, renewed.expiresAtEpochSec)
        assertEquals(30L * 24L * 3600L, renewed.vipRemainingSec)
        assertEquals(0L, storage.getRevokedRealExpiresAtEpochSec())
        assertTrue(restarted.hasBypassProxyRelay())
    }

    @Test
    fun onlineExpiredOrLockedVerdict_tombstones_oldTokenCannotResurrectOffline() = runBlocking {
        // Server says EXPIRED/LOCKED while the stored token and real
        // expiry still look valid offline: the verdict must stick.
        for (verdict in listOf("EXPIRED", "KEY_EXPIRED", "LOCKED")) {
            val kp = generateMockKeyPair()
            val did = "AABBCCDDEEFF001122334455"
            val now = 1_800_000_000L
            val realExp = now + 30L * 24L * 3600L
            val storage = InMemoryStorage()
            var mode = "ACTIVE"
            var activeRealExp = realExp
            val transport = object : LicenseHttpTransport {
                override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                    val req = JSONObject(jsonBody)
                    val resp = if (mode == "ACTIVE") {
                        val token = signCanonicalToken(
                            kp, did, 262143, now - 60L,
                            now + LicenseConstants.OFFLINE_GRACE_MAX_SEC
                        )
                        JSONObject().apply {
                            put("status", "ACTIVE")
                            put("nonce", req.getString("nonce"))
                            put("features_mask", 262143)
                            put("canonical_token", token)
                            put("server_time", now)
                            put("expires_at", activeRealExp)
                            put("rs256_exp", now + LicenseConstants.OFFLINE_GRACE_MAX_SEC)
                            put("recheck_by", now + LicenseConstants.OFFLINE_GRACE_MAX_SEC)
                        }
                    } else {
                        JSONObject().apply {
                            put("status", mode)
                            put("code", mode)
                            put("nonce", req.getString("nonce"))
                            put("message", "verdict $mode")
                        }
                    }
                    return HttpResponse(200, resp.toString(), now)
                }
            }
            val mgr = LicenseManager(
                context = null,
                storage = storage,
                verifier = JvmCanonicalRs256Verifier(kp),
                apiClient = LicenseApiClient(transport = transport, endpointProvider = { "https://mock/exec" }),
                deviceIdProvider = { did },
                nowEpochSecProvider = { now },
                elapsedMsProvider = { 10_000L }
            )
            mgr.initialize()
            assertTrue(mgr.activateKey("MOCK-VERDICT-$verdict").isVip)

            mode = verdict
            val dropped = mgr.reverifyOnline()
            assertFalse("$verdict verdict must drop VIP", dropped.isVip)
            assertEquals(
                if (verdict != "LOCKED") LicenseStatus.EXPIRED else LicenseStatus.LOCKED,
                dropped.status
            )
            // Offline refresh/tick/gates with the old token: still Free.
            assertFalse(mgr.refreshOfflineState().isVip)
            assertFalse(mgr.tickRemaining().isVip)
            assertFalse(mgr.isVipActiveNow())
            assertFalse(mgr.hasIntroSkip())

            // EXPIRED needs a newer expiry to reopen; LOCKED reopens
            // on a fresh server ACTIVE (server-side unlock) -- online only.
            mode = "ACTIVE"
            activeRealExp = if (verdict != "LOCKED") realExp + 86_400L else realExp
            val reopened = mgr.reverifyOnline()
            assertTrue("$verdict reopened only by fresh server ACTIVE", reopened.isVip)
            assertEquals(activeRealExp, reopened.expiresAtEpochSec)
        }
    }

}
