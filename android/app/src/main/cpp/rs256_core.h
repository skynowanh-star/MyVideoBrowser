#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace kinox_license {

// Shared 3-app feature mask map (P2M + P2MDEX + KinoX Android):
//   P2M / Keymapper : bits  0..5  = 63
//   P2MDEX          : bits  6..11 = 4032
//   KinoX Android   : bits 12..17 = 258048 (4096+8192+16384+32768+65536+131072)
//   Combo 3-app     : 63 | 4032 | 258048 = 262143
constexpr uint32_t kP2MMask = 63u;
constexpr uint32_t kP2MDexMask = 4032u;
constexpr uint32_t kKinoXMask = 258048u;
constexpr uint32_t kCombo3AppMask = 262143u;

// KinoX Android feature bits (inside kKinoXMask = 258048)
constexpr uint32_t kBitBypassProxyRelay = 1u << 12;   // 4096
constexpr uint32_t kBitGlassTransparency = 1u << 13;  // 8192
constexpr uint32_t kBitFullAdBlock = 1u << 14;        // 16384
constexpr uint32_t kBitIntroSkip = 1u << 15;          // 32768

// Offline grace ceiling: 3 days (259,200 seconds) monotonic
constexpr int64_t kOfflineGraceMaxSec = 3LL * 24LL * 3600LL;
// Clock skew tolerance for rollback detection: 5 minutes
constexpr int64_t kClockRollbackToleranceSec = 300LL;

enum VerifyStatus : int32_t {
    kStatusUnactivated = 0,
    kStatusActive = 1,
    kStatusExpired = 2,
    kStatusLocked = 3,
    kStatusTampered = 4,
    kStatusWrongApp = 5,
    kStatusDeviceMismatch = 6,
    kStatusOfflineGraceExceeded = 7,
    kStatusInvalidSignature = 8,
    kStatusMalformedToken = 9
};

struct VerifiedClaims {
    VerifyStatus status = kStatusUnactivated;
    uint32_t raw_mask = 0;
    uint32_t effective_mask = 0;
    int64_t exp_epoch_sec = 0;
    int64_t iat_epoch_sec = 0;
    int64_t recheck_by_epoch_sec = 0;
    int64_t vip_remaining_sec = 0;
    int64_t offline_remaining_sec = 0;
    std::string version;
    std::string device_id;
    std::string tier;
    std::string kid;
};

struct RsaPublicKey {
    std::vector<uint8_t> modulus_be;   // Big-endian unsigned modulus n
    std::vector<uint8_t> exponent_be;  // Big-endian unsigned exponent e
};

// Pure C++ SHA-256
void Sha256(const uint8_t* data, size_t len, uint8_t out_hash[32]);

// Lowercase hex helpers & fail-closed constant-time certificate DER SHA-256 guard
std::string BytesToLowerHex(const uint8_t* data, size_t len);
std::string Sha256LowerHex(const uint8_t* data, size_t len);
bool IsValidSha256LowerHex(const std::string& hex);
bool ConstantTimeEquals(const std::string& a, const std::string& b);
bool VerifyCertDerSha256(
    const uint8_t* cert_der,
    size_t cert_der_len,
    const std::string& expected_sha256_lower_hex
);

// Strict Base64URL decode (unpadded [A-Za-z0-9_-] only; no +, /, =, whitespace)
bool Base64UrlDecodeStrict(const std::string& input, std::vector<uint8_t>& out);

// Parse ASN.1 DER SubjectPublicKeyInfo (SPKI) RSA public key
bool ParseRsaSpkiDer(const std::vector<uint8_t>& der, RsaPublicKey& out_key);

// Verify RS256 (RSA PKCS#1 v1.5 + SHA-256) signature over message
bool VerifyRs256Signature(
    const uint8_t* message,
    size_t message_len,
    const uint8_t* signature,
    size_t signature_len,
    const RsaPublicKey& pub_key
);

// Unified 3-app canonical RS256 token verification:
//   Exact format: v1|k1|<device>|VIP|<mask>|<iat>|<exp>.<base64url(sig)>
//   No fallback to legacy base64 JSON JWT or plaintext tokens.
VerifiedClaims VerifyCanonicalToken(
    const std::string& canonical_token,
    const std::string& expected_device_id,
    uint32_t app_mask,
    int64_t now_epoch_sec,
    int64_t last_verified_epoch_sec,
    int64_t elapsed_ms_since_verify,
    int64_t recheck_by_hint_epoch_sec,
    bool signature_trusted,
    const RsaPublicKey& pub_key
);

// KinoX wrapper enforcing app_mask = kKinoXMask (258048)
VerifiedClaims VerifyKinoXToken(
    const std::string& canonical_token,
    const std::string& expected_device_id,
    int64_t now_epoch_sec,
    int64_t last_verified_epoch_sec,
    int64_t elapsed_ms_since_verify,
    int64_t recheck_by_hint_epoch_sec,
    bool signature_trusted,
    const RsaPublicKey& pub_key
);

// Deobfuscate XOR-masked byte buffer onto stack string
std::string DeobfuscateXor(const uint8_t* encoded, size_t len, uint8_t seed);

// Zero memory securely
void SecureZero(void* ptr, size_t len);

}  // namespace kinox_license
