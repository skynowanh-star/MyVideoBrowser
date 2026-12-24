package com.phuc.kinox.license

import android.content.Context
import com.phuc.kinox.AdBlockLevel
import com.phuc.kinox.BypassMode
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.Locale

class LicenseMatrixTest {

    private class InMemoryStorage : LicenseStorage {
        private var storedToken: String? = null
        private var storedKey: String? = null
        private var lastVerifiedSec: Long = 0L
        private var lastElapsedMs: Long = 0L
        private var recheckBySec: Long = 0L

        override fun getToken(): String? = storedToken
        override fun getKey(): String? = storedKey
        override fun getLastVerifiedEpochSec(): Long = lastVerifiedSec
        override fun getLastVerifiedElapsedMs(): Long = lastElapsedMs
        override fun getRecheckByEpochSec(): Long = recheckBySec

        override fun saveActivation(
            token: String,
            key: String,
            verifiedEpochSec: Long,
            verifiedElapsedMs: Long,
            recheckByEpochSec: Long
        ) {
            this.storedToken = token
            this.storedKey = key
            this.lastVerifiedSec = verifiedEpochSec
            this.lastElapsedMs = verifiedElapsedMs
            this.recheckBySec = recheckByEpochSec
        }

        override fun clear() {
            storedToken = null
            storedKey = null
            lastVerifiedSec = 0L
            lastElapsedMs = 0L
            recheckBySec = 0L
        }
    }

    /**
     * Pure-JVM RS256 verifier mirroring rs256_core.cpp logic for unit testing LicenseManager.
     */
    private class JvmMockRs256Verifier(
        private val keyPair: KeyPair,
        var signatureTrusted: Boolean = true
    ) : LicenseVerifierBackend {
        private var status = LicenseConstants.NATIVE_STATUS_UNACTIVATED
        private var rawMask = 0
        private var effectiveMask = 0
        private var expSec = 0L
        private var recheckBySec = 0L
        private var lastVerifiedSec = 0L
        private var offlineRemainingSec = 0L

        override val isNativeAvailable: Boolean = true
        override fun getApiUrl(): String = "https://mock.kinox.test/exec"
        override fun verifyAppSignature(context: Context?, expectedCertSha256: String?): Boolean = signatureTrusted
        override fun isSignatureTrusted(): Boolean = signatureTrusted

        override fun verifyRs256Token(
            jwtToken: String,
            deviceId: String,
            appId: String,
            nowEpochSec: Long,
            lastVerifiedEpochSec: Long,
            elapsedMsSinceVerify: Long,
            recheckByEpochSec: Long
        ): NativeVerifyResult {
            if (!signatureTrusted) {
                resetState()
                status = LicenseConstants.NATIVE_STATUS_TAMPERED
                return snapshot()
            }
            val parts = jwtToken.split(".")
            if (parts.size != 3) {
                resetState()
                status = LicenseConstants.NATIVE_STATUS_MALFORMED
                return snapshot()
            }
            val sigBytes = Base64.getUrlDecoder().decode(parts[2])
            val sig = Signature.getInstance("SHA256withRSA")
            sig.initVerify(keyPair.public)
            sig.update("${parts[0]}.${parts[1]}".toByteArray(StandardCharsets.UTF_8))
            if (!sig.verify(sigBytes)) {
                resetState()
                status = LicenseConstants.NATIVE_STATUS_INVALID_SIG
                return snapshot()
            }

            val payload = JSONObject(String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8))
            val exp = payload.optLong("exp", payload.optLong("rs256_exp", 0L))
            val tokenDid = payload.optString("device_id", payload.optString("did", ""))
            if (!tokenDid.equals(deviceId, ignoreCase = true)) {
                resetState()
                status = LicenseConstants.NATIVE_STATUS_DEVICE_MISMATCH
                return snapshot()
            }
            val tokenTier = payload.optString("tier", "").lowercase(Locale.ROOT)
            if (tokenTier in setOf("free", "none", "revoked", "expired", "locked")) {
                resetState()
                status = LicenseConstants.NATIVE_STATUS_EXPIRED
                return snapshot()
            }
            val mask = when {
                payload.has("features_mask") -> payload.optInt("features_mask", 0)
                payload.has("feature_mask") -> payload.optInt("feature_mask", 0)
                else -> payload.optInt("mask", 0)
            }
            rawMask = mask
            val eff = mask and LicenseConstants.KINOX_MASK
            if (eff == 0) {
                effectiveMask = 0
                status = LicenseConstants.NATIVE_STATUS_WRONG_APP
                return snapshot()
            }
            expSec = exp
            val tokenRecheck = payload.optLong("recheck_by", 0L)
            val effRecheck = listOf(tokenRecheck, recheckByEpochSec).filter { it > 0L }.minOrNull() ?: 0L
            recheckBySec = effRecheck
            lastVerifiedSec = lastVerifiedEpochSec

            if (nowEpochSec >= exp) {
                effectiveMask = 0
                status = LicenseConstants.NATIVE_STATUS_EXPIRED
                return snapshot()
            }
            var rem = (exp - nowEpochSec).coerceAtLeast(0L)
            if (effRecheck > 0L) {
                if (nowEpochSec >= effRecheck) {
                    effectiveMask = 0
                    offlineRemainingSec = 0L
                    status = LicenseConstants.NATIVE_STATUS_OFFLINE_EXPIRED
                    return snapshot()
                }
                rem = minOf(rem, effRecheck - nowEpochSec)
            }
            if (lastVerifiedEpochSec > 0L) {
                if (nowEpochSec + LicenseConstants.CLOCK_ROLLBACK_TOLERANCE_SEC < lastVerifiedEpochSec) {
                    effectiveMask = 0
                    offlineRemainingSec = 0L
                    status = LicenseConstants.NATIVE_STATUS_OFFLINE_EXPIRED
                    return snapshot()
                }
                val wallOff = (nowEpochSec - lastVerifiedEpochSec).coerceAtLeast(0L)
                val monoOff = (elapsedMsSinceVerify / 1000L).coerceAtLeast(0L)
                val effOff = maxOf(wallOff, monoOff)
                if (effOff > LicenseConstants.OFFLINE_GRACE_MAX_SEC) {
                    effectiveMask = 0
                    offlineRemainingSec = 0L
                    status = LicenseConstants.NATIVE_STATUS_OFFLINE_EXPIRED
                    return snapshot()
                }
                rem = minOf(rem, LicenseConstants.OFFLINE_GRACE_MAX_SEC - effOff)
            }
            effectiveMask = eff
            offlineRemainingSec = rem
            status = LicenseConstants.NATIVE_STATUS_ACTIVE
            return snapshot()
        }

        override fun isVipActive(nowEpochSec: Long, elapsedMsSinceVerify: Long): Boolean {
            if (!signatureTrusted || status != LicenseConstants.NATIVE_STATUS_ACTIVE) return false
            if (effectiveMask and LicenseConstants.KINOX_MASK == 0) return false
            if (nowEpochSec >= expSec) return false
            if (recheckBySec > 0L && nowEpochSec >= recheckBySec) return false
            if (lastVerifiedSec > 0L) {
                val wallOff = (nowEpochSec - lastVerifiedSec).coerceAtLeast(0L)
                val monoOff = (elapsedMsSinceVerify / 1000L).coerceAtLeast(0L)
                if (maxOf(wallOff, monoOff) > LicenseConstants.OFFLINE_GRACE_MAX_SEC) return false
            }
            return true
        }

        override fun checkVipFeatureAllowed(featureBitMask: Int, nowEpochSec: Long, elapsedMsSinceVerify: Long): Boolean {
            if (!isVipActive(nowEpochSec, elapsedMsSinceVerify)) return false
            val req = featureBitMask and LicenseConstants.KINOX_MASK
            return req != 0 && (effectiveMask and req) == req
        }

        override fun resetState() {
            status = LicenseConstants.NATIVE_STATUS_UNACTIVATED
            rawMask = 0
            effectiveMask = 0
            expSec = 0L
            recheckBySec = 0L
            lastVerifiedSec = 0L
            offlineRemainingSec = 0L
        }

        private fun snapshot() = NativeVerifyResult(
            status = status,
            effectiveMask = effectiveMask,
            rawMask = rawMask,
            expiryEpochSec = expSec,
            offlineRemainingSec = offlineRemainingSec
        )
    }

    private fun generateMockKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun signMockJwt(kp: KeyPair, claims: JSONObject): String {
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

    @Test
    fun deviceIdFormulaMatchesShared3AppSpec() {
        val id1 = DeviceIdProvider.computeDeviceId("abc1234567890def", "samsung", "SM-S928B", "qcom") { "fb-uuid" }
        val expected = DeviceIdProvider.sha256Hex("p2m-dev:abc1234567890def:samsung:SM-S928B:qcom")
            .take(24).uppercase(Locale.ROOT)
        assertEquals(expected, id1)
        assertEquals(24, id1.length)

        // Broken emulator ANDROID_ID must use fallback UUID formula
        val fbId = DeviceIdProvider.computeDeviceId("9774d56d682e549c", "google", "sdk", "ranchu") { "uuid-1" }
        val expectedFb = DeviceIdProvider.sha256Hex("p2m-fb:uuid-1:google:sdk").take(24).uppercase(Locale.ROOT)
        assertEquals(expectedFb, fbId)
    }

    @Test
    fun maskMatrix_258048_and_262143_unlockVip_while_63_and_4032_rejectWithoutSaving() = runBlocking {
        val kp = generateMockKeyPair()
        val did = "11223344556677889900AABB"
        val now = 1_800_000_000L
        val exp = now + 30L * 24L * 3600L

        for (validMask in listOf(258048, 262143)) {
            val storage = InMemoryStorage()
            val verifier = JvmMockRs256Verifier(kp)
            var capturedAppId = ""
            val transport = object : LicenseHttpTransport {
                override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                    val req = JSONObject(jsonBody)
                    capturedAppId = req.getString("app_id")
                    val nonce = req.getString("nonce")
                    val token = signMockJwt(kp, JSONObject().apply {
                        put("device_id", did)
                        put("app_id", "kinox_android")
                        put("tier", "vip")
                        put("features_mask", validMask)
                        put("exp", exp)
                    })
                    val resp = JSONObject().apply {
                        put("status", "ACTIVE")
                        put("nonce", nonce)
                        put("features_mask", validMask)
                        put("rs256_token", token)
                        put("rs256_exp", exp)
                    }
                    return HttpResponse(200, resp.toString())
                }
            }
            val mgr = LicenseManager(
                context = null,
                storage = storage,
                verifier = verifier,
                apiClient = LicenseApiClient(transport = transport, endpointProvider = { "https://mock/exec" }),
                deviceIdProvider = { did },
                nowEpochSecProvider = { now },
                elapsedMsProvider = { 1000L }
            )
            mgr.initialize()
            val st = mgr.activateKey("MOCK-KINOX-ONE-TIME-KEY")
            assertEquals("kinox_android", capturedAppId)
            assertTrue("Mask $validMask must unlock VIP", st.isVip)
            assertEquals(258048, st.effectiveMask)
            assertTrue(mgr.hasBypassProxyRelay())
            assertTrue(mgr.hasGlassTransparency())
            assertTrue(mgr.hasFullAdBlock())
            assertTrue(mgr.hasIntroSkip())
        }

        for (wrongMask in listOf(63, 4032)) {
            val storage = InMemoryStorage()
            val verifier = JvmMockRs256Verifier(kp)
            val transport = object : LicenseHttpTransport {
                override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                    val req = JSONObject(jsonBody)
                    val token = signMockJwt(kp, JSONObject().apply {
                        put("device_id", did)
                        put("features_mask", wrongMask)
                        put("exp", exp)
                    })
                    val resp = JSONObject().apply {
                        put("status", "ACTIVE")
                        put("nonce", req.getString("nonce"))
                        put("features_mask", wrongMask)
                        put("rs256_token", token)
                    }
                    return HttpResponse(200, resp.toString())
                }
            }
            val mgr = LicenseManager(
                context = null,
                storage = storage,
                verifier = verifier,
                apiClient = LicenseApiClient(transport = transport, endpointProvider = { "https://mock/exec" }),
                deviceIdProvider = { did },
                nowEpochSecProvider = { now },
                elapsedMsProvider = { 1000L }
            )
            mgr.initialize()
            val st = mgr.activateKey("MOCK-OTHER-APP-KEY")
            assertFalse("Mask $wrongMask must be rejected", st.isVip)
            assertEquals(LicenseStatus.WRONG_APP, st.status)
            assertNull("Wrong-app key must not be persisted", storage.getKey())
            assertNull("Wrong-app token must not be persisted", storage.getToken())
        }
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
        val verifier = JvmMockRs256Verifier(kp)
        val transport = object : LicenseHttpTransport {
            override suspend fun postJson(url: String, jsonBody: String): HttpResponse {
                if (!online) throw RuntimeException("No internet")
                val req = JSONObject(jsonBody)
                val token = signMockJwt(kp, JSONObject().apply {
                    put("device_id", did)
                    put("app_id", "kinox_android")
                    put("tier", "vip")
                    put("features_mask", 258048)
                    put("exp", exp)
                })
                val resp = JSONObject().apply {
                    put("status", "ACTIVE")
                    put("nonce", req.getString("nonce"))
                    put("features_mask", 258048)
                    put("rs256_token", token)
                    put("rs256_exp", exp)
                    put("recheck_by", now + LicenseConstants.OFFLINE_GRACE_MAX_SEC)
                }
                return HttpResponse(200, resp.toString())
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

        // Advance 3 days + 10 seconds while offline -> must downgrade smoothly to Free
        online = false
        now += LicenseConstants.OFFLINE_GRACE_MAX_SEC + 10L
        elapsed += (LicenseConstants.OFFLINE_GRACE_MAX_SEC + 10L) * 1000L
        val downgraded = mgr.reverifyOnline()
        assertFalse(downgraded.isVip)
        assertEquals(LicenseStatus.OFFLINE_GRACE_EXCEEDED, downgraded.status)
        assertFalse(mgr.hasBypassProxyRelay())
        assertFalse(mgr.hasGlassTransparency())
        assertFalse(mgr.hasFullAdBlock())
        assertFalse(mgr.hasIntroSkip())

        // Verify Free basic fallback policy values
        assertEquals(BypassMode.OFF, KinoXVipGate.effectiveBypassMode(BypassMode.MANUAL_PROXY, false))
        assertEquals(BypassMode.DPI, KinoXVipGate.effectiveBypassMode(BypassMode.DPI, false))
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
    fun resignedApkDropsVipCleanlyWithoutCrash() {
        val kp = generateMockKeyPair()
        val storage = InMemoryStorage()
        val verifier = JvmMockRs256Verifier(kp, signatureTrusted = false)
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
}
