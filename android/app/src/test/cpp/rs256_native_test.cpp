#include "../../main/cpp/kinox_keys_obf.h"
#include "../../main/cpp/rs256_core.h"

#include <cassert>
#include <cstring>
#include <iomanip>
#include <iostream>
#include <string>
#include <vector>

#include <openssl/evp.h>
#include <openssl/rsa.h>
#include <openssl/x509.h>

using namespace kinox_license;

namespace {

std::string Base64UrlEncode(const uint8_t* data, size_t len) {
    static constexpr char kTable[] =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    std::string out;
    out.reserve(((len + 2) / 3) * 4);
    for (size_t i = 0; i < len; i += 3) {
        uint32_t v = static_cast<uint32_t>(data[i]) << 16;
        if (i + 1 < len) v |= static_cast<uint32_t>(data[i + 1]) << 8;
        if (i + 2 < len) v |= static_cast<uint32_t>(data[i + 2]);
        out.push_back(kTable[(v >> 18) & 0x3Fu]);
        out.push_back(kTable[(v >> 12) & 0x3Fu]);
        if (i + 1 < len) out.push_back(kTable[(v >> 6) & 0x3Fu]);
        if (i + 2 < len) out.push_back(kTable[v & 0x3Fu]);
    }
    return out;
}

std::string Base64UrlEncodeStr(const std::string& s) {
    return Base64UrlEncode(reinterpret_cast<const uint8_t*>(s.data()), s.size());
}

std::string SignCanonicalRs256(EVP_PKEY* pkey, const std::string& payload) {
    EVP_MD_CTX* ctx = EVP_MD_CTX_new();
    assert(ctx != nullptr);
    assert(EVP_DigestSignInit(ctx, nullptr, EVP_sha256(), nullptr, pkey) == 1);
    assert(EVP_DigestSignUpdate(ctx, payload.data(), payload.size()) == 1);
    size_t sig_len = 0;
    assert(EVP_DigestSignFinal(ctx, nullptr, &sig_len) == 1);
    std::vector<uint8_t> sig(sig_len);
    assert(EVP_DigestSignFinal(ctx, sig.data(), &sig_len) == 1);
    EVP_MD_CTX_free(ctx);
    return payload + "." + Base64UrlEncode(sig.data(), sig_len);
}

std::string MakeCanonicalToken(
    EVP_PKEY* pkey,
    const std::string& device_id,
    uint32_t mask,
    int64_t iat,
    int64_t exp,
    const std::string& tier = "VIP",
    const std::string& ver = "v1",
    const std::string& kid = "k1"
) {
    std::string payload = ver + "|" + kid + "|" + device_id + "|" + tier + "|" +
                          std::to_string(mask) + "|" + std::to_string(iat) + "|" +
                          std::to_string(exp);
    return SignCanonicalRs256(pkey, payload);
}

std::string SignLegacyJwtRs256(EVP_PKEY* pkey, const std::string& header_json, const std::string& payload_json) {
    std::string signing_input = Base64UrlEncodeStr(header_json) + "." + Base64UrlEncodeStr(payload_json);
    return SignCanonicalRs256(pkey, signing_input);
}

std::vector<uint8_t> GenerateSelfSignedCertDer(EVP_PKEY* pkey, long serial) {
    X509* x509 = X509_new();
    assert(x509 != nullptr);
    X509_set_version(x509, 2);
    ASN1_INTEGER_set(X509_get_serialNumber(x509), serial);
    X509_gmtime_adj(X509_get_notBefore(x509), 0);
    X509_gmtime_adj(X509_get_notAfter(x509), 31536000L);
    X509_set_pubkey(x509, pkey);
    X509_NAME* name = X509_get_subject_name(x509);
    X509_NAME_add_entry_by_txt(name, "C", MBSTRING_ASC, reinterpret_cast<const unsigned char*>("VN"), -1, -1, 0);
    X509_NAME_add_entry_by_txt(name, "O", MBSTRING_ASC, reinterpret_cast<const unsigned char*>("P2M"), -1, -1, 0);
    X509_NAME_add_entry_by_txt(name, "CN", MBSTRING_ASC, reinterpret_cast<const unsigned char*>("KinoX Test"), -1, -1, 0);
    X509_set_issuer_name(x509, name);
    assert(X509_sign(x509, pkey, EVP_sha256()) > 0);

    int der_len = i2d_X509(x509, nullptr);
    assert(der_len > 0);
    std::vector<uint8_t> der(static_cast<size_t>(der_len));
    uint8_t* p = der.data();
    assert(i2d_X509(x509, &p) == der_len);
    X509_free(x509);
    return der;
}

const char* StatusName(VerifyStatus st) {
    switch (st) {
        case kStatusUnactivated: return "UNACTIVATED";
        case kStatusActive: return "ACTIVE";
        case kStatusExpired: return "EXPIRED";
        case kStatusLocked: return "LOCKED";
        case kStatusTampered: return "TAMPERED";
        case kStatusWrongApp: return "WRONG_APP";
        case kStatusDeviceMismatch: return "DEVICE_MISMATCH";
        case kStatusOfflineGraceExceeded: return "OFFLINE_EXCEEDED";
        case kStatusInvalidSignature: return "INVALID_SIG";
        case kStatusMalformedToken: return "MALFORMED";
    }
    return "UNKNOWN";
}

}  // namespace

int main() {
    // 1. Verify embedded obfuscated API URL & real P2M RS256 public key SPKI DER
    std::string url = DeobfuscateXor(
        kinox_obf::kApiUrlEncoded, sizeof(kinox_obf::kApiUrlEncoded), kinox_obf::kApiUrlSeed);
    assert(url == "https://script.google.com/macros/s/AKfycby40oYqQnQZVsOu9qLMg53ySoc7FJkPl1SMbLN47o5oPwu9sIPy_pe5cP9ELRYqjeXx/exec");

    std::vector<uint8_t> embedded_der(sizeof(kinox_obf::kPubKeyDerEncoded));
    for (size_t i = 0; i < embedded_der.size(); ++i) {
        uint8_t k = static_cast<uint8_t>((kinox_obf::kPubKeySeed + i * 31u) ^ 0xA5u);
        embedded_der[i] = static_cast<uint8_t>(kinox_obf::kPubKeyDerEncoded[i] ^ k);
    }
    RsaPublicKey embedded_pub;
    assert(ParseRsaSpkiDer(embedded_der, embedded_pub));
    assert(embedded_pub.modulus_be.size() == 256);

    // 2. Verify build-time CMake-injected expected cert SHA-256 deobfuscation
    if (kinox_obf::kExpectedCertSha256Len > 0) {
        std::string compiled_cert = DeobfuscateXor(
            kinox_obf::kExpectedCertSha256Encoded.data(),
            kinox_obf::kExpectedCertSha256Len,
            kinox_obf::kExpectedCertSeed);
        assert(IsValidSha256LowerHex(compiled_cert));
        std::cout << "[CERT PIN] Compiled expected SHA-256 (deobfuscated): " << compiled_cert << "\n";
    }

    // 3. Generate ephemeral mock RSA-2048 keypair & two distinct X.509 certs for cert guard + RS256 tests
    EVP_PKEY_CTX* kctx = EVP_PKEY_CTX_new_id(EVP_PKEY_RSA, nullptr);
    assert(kctx != nullptr);
    assert(EVP_PKEY_keygen_init(kctx) == 1);
    assert(EVP_PKEY_CTX_set_rsa_keygen_bits(kctx, 2048) == 1);
    EVP_PKEY* pkey = nullptr;
    assert(EVP_PKEY_keygen(kctx, &pkey) == 1);
    EVP_PKEY_CTX_free(kctx);

    int der_len = i2d_PUBKEY(pkey, nullptr);
    assert(der_len > 0);
    std::vector<uint8_t> spki_der(static_cast<size_t>(der_len));
    uint8_t* p = spki_der.data();
    assert(i2d_PUBKEY(pkey, &p) == der_len);

    RsaPublicKey pub_key;
    assert(ParseRsaSpkiDer(spki_der, pub_key));

    // 4. Cert guard tests: DER bytes -> lowercase hex, constant-time, strictly fail-closed
    {
        auto cert1_der = GenerateSelfSignedCertDer(pkey, 1001L);
        auto cert2_der = GenerateSelfSignedCertDer(pkey, 2002L);
        std::string cert1_sha = Sha256LowerHex(cert1_der.data(), cert1_der.size());
        std::string cert2_sha = Sha256LowerHex(cert2_der.data(), cert2_der.size());
        assert(cert1_sha.size() == 64u);
        assert(IsValidSha256LowerHex(cert1_sha));
        assert(cert1_sha != cert2_sha);

        // Matching DER cert + lowercase hex -> PASS
        assert(VerifyCertDerSha256(cert1_der.data(), cert1_der.size(), cert1_sha));
        // Wrong cert DER (re-signed APK) -> FAIL-CLOSED
        assert(!VerifyCertDerSha256(cert2_der.data(), cert2_der.size(), cert1_sha));
        // Empty / null cert DER (unreadable cert) -> FAIL-CLOSED
        assert(!VerifyCertDerSha256(nullptr, 0, cert1_sha));
        assert(!VerifyCertDerSha256(cert1_der.data(), 0, cert1_sha));
        // Missing / empty expected hash -> FAIL-CLOSED (no fallback open!)
        assert(!VerifyCertDerSha256(cert1_der.data(), cert1_der.size(), ""));
        // Short / malformed expected hash -> FAIL-CLOSED
        assert(!VerifyCertDerSha256(cert1_der.data(), cert1_der.size(), cert1_sha.substr(0, 63)));
        // Uppercase expected hash -> FAIL-CLOSED (spec requires lowercase hex, no colons/spaces)
        std::string upper_sha = cert1_sha;
        for (char& c : upper_sha) {
            if (c >= 'a' && c <= 'f') c = static_cast<char>(c - 'a' + 'A');
        }
        assert(!VerifyCertDerSha256(cert1_der.data(), cert1_der.size(), upper_sha));
        // Colon-separated hash -> FAIL-CLOSED
        std::string colon_sha = cert1_sha.substr(0, 2) + ":" + cert1_sha.substr(2);
        assert(!VerifyCertDerSha256(cert1_der.data(), cert1_der.size(), colon_sha));
        // Space-padded hash -> FAIL-CLOSED
        assert(!VerifyCertDerSha256(cert1_der.data(), cert1_der.size(), " " + cert1_sha));
    }

    const std::string did = "ABCDEF0123456789ABCDEF01";
    const std::string wrong_did = "000011112222333344445555";
    const int64_t now = 1800000000LL;
    const int64_t iat = now - 60LL;
    const int64_t exp_ok = now + 30LL * 24LL * 3600LL;

    // 5. KinoX-specific feature bits & strict canonical checks
    {
        std::string tok = MakeCanonicalToken(pkey, did, kKinoXMask, iat, exp_ok);
        auto c = VerifyKinoXToken(tok, did, now, now, 0, 0, true, pub_key);
        assert(c.status == kStatusActive);
        assert(c.effective_mask == kKinoXMask);
        assert(c.vip_remaining_sec == exp_ok - now);
        assert(c.offline_remaining_sec == kOfflineGraceMaxSec);
        assert((c.effective_mask & kBitBypassProxyRelay) != 0);
        assert((c.effective_mask & kBitGlassTransparency) != 0);
        assert((c.effective_mask & kBitFullAdBlock) != 0);
        assert((c.effective_mask & kBitIntroSkip) != 0);

        // Monotonic ticker +60s with wall clock frozen -> vip_remaining decreases by exactly 60s
        auto c_tick = VerifyKinoXToken(tok, did, now, now, 60LL * 1000LL, 0, true, pub_key);
        assert(c_tick.status == kStatusActive);
        assert(c_tick.vip_remaining_sec == (exp_ok - now) - 60LL);
        assert(c_tick.offline_remaining_sec == kOfflineGraceMaxSec - 60LL);

        // Tampered canonical signature -> INVALID_SIGNATURE
        std::string bad_sig = tok;
        bad_sig[bad_sig.size() - 5] = (bad_sig[bad_sig.size() - 5] == 'A') ? 'B' : 'A';
        assert(VerifyKinoXToken(bad_sig, did, now, now, 0, 0, true, pub_key).status == kStatusInvalidSignature);

        // Non-canonical legacy 3-part base64 JSON JWT -> MALFORMED (NO fallback!)
        std::string legacy_jwt = SignLegacyJwtRs256(
            pkey,
            R"({"alg":"RS256","typ":"JWT","kid":"k1"})",
            R"({"device_id":")" + did + R"(","tier":"VIP","features_mask":258048,"iat":)" +
                std::to_string(iat) + R"(,"exp":)" + std::to_string(exp_ok) + "}");
        assert(VerifyKinoXToken(legacy_jwt, did, now, now, 0, 0, true, pub_key).status == kStatusMalformedToken);

        // Plaintext / unsigned payload -> MALFORMED (NO fallback!)
        std::string plaintext = "v1|k1|" + did + "|VIP|258048|" + std::to_string(iat) + "|" + std::to_string(exp_ok);
        assert(VerifyKinoXToken(plaintext, did, now, now, 0, 0, true, pub_key).status == kStatusMalformedToken);

        // Wrong version / kid -> MALFORMED
        assert(VerifyKinoXToken(MakeCanonicalToken(pkey, did, kKinoXMask, iat, exp_ok, "VIP", "v2", "k1"),
                                did, now, now, 0, 0, true, pub_key).status == kStatusMalformedToken);
        assert(VerifyKinoXToken(MakeCanonicalToken(pkey, did, kKinoXMask, iat, exp_ok, "VIP", "v1", "k2"),
                                did, now, now, 0, 0, true, pub_key).status == kStatusMalformedToken);

        // Denied tiers -> rejected
        assert(VerifyKinoXToken(MakeCanonicalToken(pkey, did, kKinoXMask, iat, exp_ok, "FREE"),
                                did, now, now, 0, 0, true, pub_key).status == kStatusExpired);
        assert(VerifyKinoXToken(MakeCanonicalToken(pkey, did, kKinoXMask, iat, exp_ok, "LOCKED"),
                                did, now, now, 0, 0, true, pub_key).status == kStatusLocked);

        // Future iat beyond tolerance -> rejected
        assert(VerifyKinoXToken(MakeCanonicalToken(pkey, did, kKinoXMask, now + 600, exp_ok),
                                did, now, now, 0, 0, true, pub_key).status == kStatusOfflineGraceExceeded);
        // exp <= iat -> MALFORMED
        assert(VerifyKinoXToken(MakeCanonicalToken(pkey, did, kKinoXMask, now, now),
                                did, now, now, 0, 0, true, pub_key).status == kStatusMalformedToken);
    }

    // 6. 3-APP COMBO SIMULATION (P2M=63, P2MDEX=4032, KinoX=258048, Combo=262143)
    struct VectorSpec {
        const char* name;
        std::string token;
        std::string device_id;
        int64_t eval_now;
        int64_t last_verified;
        int64_t elapsed_ms;
        int64_t recheck_by;
        bool cert_ok;
        VerifyStatus exp_p2m;
        uint32_t mask_p2m;
        VerifyStatus exp_p2mdex;
        uint32_t mask_p2mdex;
        VerifyStatus exp_kinox;
        uint32_t mask_kinox;
    };

    const std::string tok_combo = MakeCanonicalToken(pkey, did, kCombo3AppMask, iat, exp_ok);
    const std::string tok_p2m = MakeCanonicalToken(pkey, did, kP2MMask, iat, exp_ok);
    const std::string tok_p2mdex = MakeCanonicalToken(pkey, did, kP2MDexMask, iat, exp_ok);
    const std::string tok_kinox = MakeCanonicalToken(pkey, did, kKinoXMask, iat, exp_ok);
    const std::string tok_expired = MakeCanonicalToken(pkey, did, kCombo3AppMask, now - 7200, now - 10);
    const std::string tok_legacy_jwt = SignLegacyJwtRs256(
        pkey,
        R"({"alg":"RS256","typ":"JWT"})",
        R"({"device_id":")" + did + R"(","tier":"VIP","features_mask":262143,"iat":)" +
            std::to_string(iat) + R"(,"exp":)" + std::to_string(exp_ok) + "}");

    const std::vector<VectorSpec> vectors = {
        {"Valid Combo (mask=262143)", tok_combo, did, now, now, 0, 0, true,
            kStatusActive, kP2MMask, kStatusActive, kP2MDexMask, kStatusActive, kKinoXMask},
        {"Valid KinoX only (mask=258048)", tok_kinox, did, now, now, 0, 0, true,
            kStatusWrongApp, 0u, kStatusWrongApp, 0u, kStatusActive, kKinoXMask},
        {"Valid P2M only (mask=63)", tok_p2m, did, now, now, 0, 0, true,
            kStatusActive, kP2MMask, kStatusWrongApp, 0u, kStatusWrongApp, 0u},
        {"Valid P2MDEX only (mask=4032)", tok_p2mdex, did, now, now, 0, 0, true,
            kStatusWrongApp, 0u, kStatusActive, kP2MDexMask, kStatusWrongApp, 0u},
        {"Wrong device_id", tok_combo, wrong_did, now, now, 0, 0, true,
            kStatusDeviceMismatch, 0u, kStatusDeviceMismatch, 0u, kStatusDeviceMismatch, 0u},
        {"Expired token (now >= exp)", tok_expired, did, now, now - 100, 0, 0, true,
            kStatusExpired, 0u, kStatusExpired, 0u, kStatusExpired, 0u},
        {"Offline within 3d (2d23h mono)", tok_combo, did, now, now, (kOfflineGraceMaxSec - 3600LL) * 1000LL, 0, true,
            kStatusActive, kP2MMask, kStatusActive, kP2MDexMask, kStatusActive, kKinoXMask},
        {"Offline > 3d mono (wall frozen)", tok_combo, did, now, now, (kOfflineGraceMaxSec + 5LL) * 1000LL, 0, true,
            kStatusOfflineGraceExceeded, 0u, kStatusOfflineGraceExceeded, 0u, kStatusOfflineGraceExceeded, 0u},
        {"Clock rollback (-10m)", tok_combo, did, now - 600, now, 0, 0, true,
            kStatusOfflineGraceExceeded, 0u, kStatusOfflineGraceExceeded, 0u, kStatusOfflineGraceExceeded, 0u},
        {"Wrong / missing cert (fail-closed)", tok_combo, did, now, now, 0, 0, false,
            kStatusTampered, 0u, kStatusTampered, 0u, kStatusTampered, 0u},
        {"Legacy JWT fallback attempt", tok_legacy_jwt, did, now, now, 0, 0, true,
            kStatusMalformedToken, 0u, kStatusMalformedToken, 0u, kStatusMalformedToken, 0u},
    };

    std::cout << "\n=== 3-APP COMBO SIMULATION (P2M=63 | P2MDEX=4032 | KinoX=258048) ===\n";
    for (const auto& v : vectors) {
        auto r_p2m = VerifyCanonicalToken(v.token, v.device_id, kP2MMask, v.eval_now, v.last_verified, v.elapsed_ms, v.recheck_by, v.cert_ok, pub_key);
        auto r_dex = VerifyCanonicalToken(v.token, v.device_id, kP2MDexMask, v.eval_now, v.last_verified, v.elapsed_ms, v.recheck_by, v.cert_ok, pub_key);
        auto r_knx = VerifyKinoXToken(v.token, v.device_id, v.eval_now, v.last_verified, v.elapsed_ms, v.recheck_by, v.cert_ok, pub_key);

        assert(r_p2m.status == v.exp_p2m && r_p2m.effective_mask == v.mask_p2m);
        assert(r_dex.status == v.exp_p2mdex && r_dex.effective_mask == v.mask_p2mdex);
        assert(r_knx.status == v.exp_kinox && r_knx.effective_mask == v.mask_kinox);

        std::cout << "  [PASS] " << std::left << std::setw(36) << v.name
                  << " | P2M=" << StatusName(r_p2m.status) << "(" << r_p2m.effective_mask << ")"
                  << " | P2MDEX=" << StatusName(r_dex.status) << "(" << r_dex.effective_mask << ")"
                  << " | KinoX=" << StatusName(r_knx.status) << "(" << r_knx.effective_mask << ")\n";
    }

    EVP_PKEY_free(pkey);
    std::cout << "\nALL NATIVE C++ RS256, CERT GUARD & 3-APP COMBO MATRIX TESTS PASSED!\n";
    return 0;
}
