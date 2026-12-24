#include "../../main/cpp/kinox_keys_obf.h"
#include "../../main/cpp/rs256_core.h"

#include <cassert>
#include <cstring>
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

std::string SignJwtRs256(EVP_PKEY* pkey, const std::string& header_json, const std::string& payload_json) {
    std::string signing_input = Base64UrlEncodeStr(header_json) + "." + Base64UrlEncodeStr(payload_json);
    EVP_MD_CTX* ctx = EVP_MD_CTX_new();
    assert(ctx != nullptr);
    assert(EVP_DigestSignInit(ctx, nullptr, EVP_sha256(), nullptr, pkey) == 1);
    assert(EVP_DigestSignUpdate(ctx, signing_input.data(), signing_input.size()) == 1);
    size_t sig_len = 0;
    assert(EVP_DigestSignFinal(ctx, nullptr, &sig_len) == 1);
    std::vector<uint8_t> sig(sig_len);
    assert(EVP_DigestSignFinal(ctx, sig.data(), &sig_len) == 1);
    EVP_MD_CTX_free(ctx);
    return signing_input + "." + Base64UrlEncode(sig.data(), sig_len);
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

    // 2. Generate ephemeral mock RSA-2048 keypair for matrix tests (never real keys)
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

    const std::string hdr = R"({"alg":"RS256","typ":"JWT","kid":"mock-v1"})";
    const std::string did = "ABCDEF0123456789ABCDEF01";
    const std::string app = "kinox_android";
    const int64_t now = 1800000000LL;
    const int64_t exp_ok = now + 30LL * 24LL * 3600LL;

    // 3. Mask 258048 (KinoX) -> ACTIVE, all 4 gate bits allowed
    {
        std::string jwt = SignJwtRs256(pkey, hdr,
            R"({"device_id":")" + did + R"(","app_id":"kinox_android","tier":"vip","features_mask":258048,"iat":1799990000,"exp":)" + std::to_string(exp_ok) + "}");
        auto c = VerifyKinoXToken(jwt, did, app, now, now, 0, 0, true, pub_key);
        assert(c.status == kStatusActive);
        assert(c.effective_mask == 258048u);
        assert((c.effective_mask & kBitBypassProxyRelay) != 0);
        assert((c.effective_mask & kBitGlassTransparency) != 0);
        assert((c.effective_mask & kBitFullAdBlock) != 0);
        assert((c.effective_mask & kBitIntroSkip) != 0);
    }

    // 4. Mask 262143 (Combo) -> ACTIVE, effective_mask = 258048
    {
        std::string jwt = SignJwtRs256(pkey, hdr,
            R"({"device_id":")" + did + R"(","app_id":"combo","tier":"pro","features_mask":262143,"exp":)" + std::to_string(exp_ok) + "}");
        auto c = VerifyKinoXToken(jwt, did, app, now, now, 0, 0, true, pub_key);
        assert(c.status == kStatusActive);
        assert(c.raw_mask == 262143u);
        assert(c.effective_mask == 258048u);
    }

    // 5. Mask 63 (P2M Keymapper only) -> WRONG_APP
    {
        std::string jwt = SignJwtRs256(pkey, hdr,
            R"({"device_id":")" + did + R"(","features_mask":63,"exp":)" + std::to_string(exp_ok) + "}");
        auto c = VerifyKinoXToken(jwt, did, app, now, now, 0, 0, true, pub_key);
        assert(c.status == kStatusWrongApp);
        assert(c.effective_mask == 0u);
    }

    // 6. Mask 4032 (P2MDEX only) -> WRONG_APP
    {
        std::string jwt = SignJwtRs256(pkey, hdr,
            R"({"device_id":")" + did + R"(","features_mask":4032,"exp":)" + std::to_string(exp_ok) + "}");
        auto c = VerifyKinoXToken(jwt, did, app, now, now, 0, 0, true, pub_key);
        assert(c.status == kStatusWrongApp);
        assert(c.effective_mask == 0u);
    }

    // 7. Tier "free" -> rejected
    {
        std::string jwt = SignJwtRs256(pkey, hdr,
            R"({"device_id":")" + did + R"(","tier":"free","features_mask":258048,"exp":)" + std::to_string(exp_ok) + "}");
        auto c = VerifyKinoXToken(jwt, did, app, now, now, 0, 0, true, pub_key);
        assert(c.status == kStatusExpired);
        assert(c.effective_mask == 0u);
    }

    // 8. Expired token -> EXPIRED
    {
        std::string jwt = SignJwtRs256(pkey, hdr,
            R"({"device_id":")" + did + R"(","features_mask":258048,"exp":)" + std::to_string(now - 10) + "}");
        auto c = VerifyKinoXToken(jwt, did, app, now, now - 100, 0, 0, true, pub_key);
        assert(c.status == kStatusExpired);
        assert(c.effective_mask == 0u);
    }

    // 9. Offline > 3 days (wall clock & recheck_by & monotonic) -> OFFLINE_GRACE_EXCEEDED
    {
        std::string jwt = SignJwtRs256(pkey, hdr,
            R"({"device_id":")" + did + R"(","features_mask":258048,"exp":)" + std::to_string(exp_ok) + "}");
        auto c_within = VerifyKinoXToken(jwt, did, app, now + kOfflineGraceMaxSec - 60, now, 0, 0, true, pub_key);
        assert(c_within.status == kStatusActive);

        auto c_wall = VerifyKinoXToken(jwt, did, app, now + kOfflineGraceMaxSec + 1, now, 0, 0, true, pub_key);
        assert(c_wall.status == kStatusOfflineGraceExceeded);
        assert(c_wall.effective_mask == 0u);

        auto c_mono = VerifyKinoXToken(jwt, did, app, now + 60, now, (kOfflineGraceMaxSec + 5) * 1000LL, 0, true, pub_key);
        assert(c_mono.status == kStatusOfflineGraceExceeded);
        assert(c_mono.effective_mask == 0u);

        auto c_recheck = VerifyKinoXToken(jwt, did, app, now + 1000, now, 0, now + 500, true, pub_key);
        assert(c_recheck.status == kStatusOfflineGraceExceeded);
        assert(c_recheck.effective_mask == 0u);

        auto c_rollback = VerifyKinoXToken(jwt, did, app, now - 600, now, 0, 0, true, pub_key);
        assert(c_rollback.status == kStatusOfflineGraceExceeded);
    }

    // 10. Resigned / untrusted APK cert -> TAMPERED, graceful drop without crash
    {
        std::string jwt = SignJwtRs256(pkey, hdr,
            R"({"device_id":")" + did + R"(","features_mask":258048,"exp":)" + std::to_string(exp_ok) + "}");
        auto c = VerifyKinoXToken(jwt, did, app, now, now, 0, 0, false, pub_key);
        assert(c.status == kStatusTampered);
        assert(c.effective_mask == 0u);
    }

    // 11. Tampered JWT signature -> INVALID_SIGNATURE
    {
        std::string jwt = SignJwtRs256(pkey, hdr,
            R"({"device_id":")" + did + R"(","features_mask":258048,"exp":)" + std::to_string(exp_ok) + "}");
        jwt[jwt.size() - 5] = (jwt[jwt.size() - 5] == 'A') ? 'B' : 'A';
        auto c = VerifyKinoXToken(jwt, did, app, now, now, 0, 0, true, pub_key);
        assert(c.status == kStatusInvalidSignature);
    }

    EVP_PKEY_free(pkey);
    std::cout << "ALL NATIVE C++ RS256 KINOX MATRIX TESTS PASSED!\n";
    return 0;
}
