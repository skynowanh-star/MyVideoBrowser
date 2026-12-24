#include "rs256_core.h"

#include <algorithm>
#include <cctype>
#include <cstring>
#include <limits>

namespace kinox_license {

namespace {

// ---------------------------------------------------------------------------
// Minimal self-contained SHA-256 (FIPS 180-4)
// ---------------------------------------------------------------------------
constexpr uint32_t kSha256K[64] = {
    0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u,
    0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
    0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u,
    0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
    0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu,
    0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
    0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u,
    0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
    0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u,
    0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
    0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u,
    0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
    0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u,
    0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
    0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u,
    0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u
};

inline uint32_t Rotr(uint32_t x, uint32_t n) {
    return (x >> n) | (x << (32u - n));
}

void Sha256Compress(uint32_t state[8], const uint8_t block[64]) {
    uint32_t w[64];
    for (int i = 0; i < 16; ++i) {
        w[i] = (static_cast<uint32_t>(block[i * 4]) << 24) |
               (static_cast<uint32_t>(block[i * 4 + 1]) << 16) |
               (static_cast<uint32_t>(block[i * 4 + 2]) << 8) |
               static_cast<uint32_t>(block[i * 4 + 3]);
    }
    for (int i = 16; i < 64; ++i) {
        uint32_t s0 = Rotr(w[i - 15], 7) ^ Rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
        uint32_t s1 = Rotr(w[i - 2], 17) ^ Rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }

    uint32_t a = state[0], b = state[1], c = state[2], d = state[3];
    uint32_t e = state[4], f = state[5], g = state[6], h = state[7];

    for (int i = 0; i < 64; ++i) {
        uint32_t S1 = Rotr(e, 6) ^ Rotr(e, 11) ^ Rotr(e, 25);
        uint32_t ch = (e & f) ^ ((~e) & g);
        uint32_t temp1 = h + S1 + ch + kSha256K[i] + w[i];
        uint32_t S0 = Rotr(a, 2) ^ Rotr(a, 13) ^ Rotr(a, 22);
        uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        uint32_t temp2 = S0 + maj;

        h = g;
        g = f;
        f = e;
        e = d + temp1;
        d = c;
        c = b;
        b = a;
        a = temp1 + temp2;
    }

    state[0] += a; state[1] += b; state[2] += c; state[3] += d;
    state[4] += e; state[5] += f; state[6] += g; state[7] += h;
}

// ---------------------------------------------------------------------------
// Minimal unsigned BigInt (base 2^32, little-endian limbs) for RSA-2048/4096
// ---------------------------------------------------------------------------
struct BigUint {
    std::vector<uint32_t> limbs;  // limbs[0] is least significant

    void Trim() {
        while (!limbs.empty() && limbs.back() == 0u) {
            limbs.pop_back();
        }
    }

    static BigUint FromBytesBE(const uint8_t* data, size_t len) {
        while (len > 0 && *data == 0) {
            ++data;
            --len;
        }
        BigUint r;
        if (len == 0) return r;
        size_t num_limbs = (len + 3) / 4;
        r.limbs.assign(num_limbs, 0u);
        for (size_t i = 0; i < len; ++i) {
            size_t rev = len - 1 - i;
            r.limbs[rev / 4] |= static_cast<uint32_t>(data[i]) << ((rev % 4) * 8);
        }
        r.Trim();
        return r;
    }

    std::vector<uint8_t> ToBytesBE(size_t out_len) const {
        std::vector<uint8_t> out(out_len, 0u);
        for (size_t i = 0; i < out_len; ++i) {
            size_t limb_idx = i / 4;
            if (limb_idx < limbs.size()) {
                out[out_len - 1 - i] = static_cast<uint8_t>((limbs[limb_idx] >> ((i % 4) * 8)) & 0xFFu);
            }
        }
        return out;
    }

    bool IsZero() const { return limbs.empty(); }

    size_t BitLength() const {
        if (limbs.empty()) return 0;
        uint32_t top = limbs.back();
        size_t bits = (limbs.size() - 1) * 32;
        while (top > 0) {
            ++bits;
            top >>= 1;
        }
        return bits;
    }

    bool GetBit(size_t bit_idx) const {
        size_t limb_idx = bit_idx / 32;
        if (limb_idx >= limbs.size()) return false;
        return ((limbs[limb_idx] >> (bit_idx % 32)) & 1u) != 0u;
    }
};

int Compare(const BigUint& a, const BigUint& b) {
    if (a.limbs.size() != b.limbs.size()) {
        return a.limbs.size() < b.limbs.size() ? -1 : 1;
    }
    for (size_t i = a.limbs.size(); i > 0; --i) {
        if (a.limbs[i - 1] != b.limbs[i - 1]) {
            return a.limbs[i - 1] < b.limbs[i - 1] ? -1 : 1;
        }
    }
    return 0;
}

void SubInPlace(BigUint& a, const BigUint& b) {
    uint64_t borrow = 0;
    for (size_t i = 0; i < a.limbs.size(); ++i) {
        uint64_t bi = (i < b.limbs.size()) ? b.limbs[i] : 0;
        uint64_t ai = a.limbs[i];
        uint64_t sub = bi + borrow;
        if (ai >= sub) {
            a.limbs[i] = static_cast<uint32_t>(ai - sub);
            borrow = 0;
        } else {
            a.limbs[i] = static_cast<uint32_t>((1ULL << 32) + ai - sub);
            borrow = 1;
        }
    }
    a.Trim();
}

BigUint Mul(const BigUint& a, const BigUint& b) {
    if (a.IsZero() || b.IsZero()) return {};
    BigUint r;
    r.limbs.assign(a.limbs.size() + b.limbs.size(), 0u);
    for (size_t i = 0; i < a.limbs.size(); ++i) {
        uint64_t carry = 0;
        for (size_t j = 0; j < b.limbs.size(); ++j) {
            uint64_t cur = r.limbs[i + j] + static_cast<uint64_t>(a.limbs[i]) * b.limbs[j] + carry;
            r.limbs[i + j] = static_cast<uint32_t>(cur & 0xFFFFFFFFULL);
            carry = cur >> 32;
        }
        r.limbs[i + b.limbs.size()] = static_cast<uint32_t>(carry);
    }
    r.Trim();
    return r;
}

void ShiftLeft1(BigUint& a) {
    uint32_t carry = 0;
    for (size_t i = 0; i < a.limbs.size(); ++i) {
        uint32_t next_carry = a.limbs[i] >> 31;
        a.limbs[i] = (a.limbs[i] << 1) | carry;
        carry = next_carry;
    }
    if (carry) a.limbs.push_back(carry);
}

BigUint Mod(const BigUint& a, const BigUint& mod) {
    if (mod.IsZero()) return {};
    if (Compare(a, mod) < 0) return a;
    BigUint rem;
    size_t bits = a.BitLength();
    for (size_t i = bits; i > 0; --i) {
        ShiftLeft1(rem);
        if (a.GetBit(i - 1)) {
            if (rem.limbs.empty()) rem.limbs.push_back(1u);
            else rem.limbs[0] |= 1u;
        }
        if (Compare(rem, mod) >= 0) {
            SubInPlace(rem, mod);
        }
    }
    rem.Trim();
    return rem;
}

BigUint ModPow(const BigUint& base, const BigUint& exp, const BigUint& mod) {
    BigUint result;
    result.limbs.push_back(1u);
    BigUint b = Mod(base, mod);
    size_t bits = exp.BitLength();
    for (size_t i = 0; i < bits; ++i) {
        if (exp.GetBit(i)) {
            result = Mod(Mul(result, b), mod);
        }
        if (i + 1 < bits) {
            b = Mod(Mul(b, b), mod);
        }
    }
    return result;
}

// ---------------------------------------------------------------------------
// Minimal ASN.1 DER Reader for RSA SubjectPublicKeyInfo (SPKI)
// ---------------------------------------------------------------------------
struct DerReader {
    const uint8_t* ptr;
    size_t len;
    size_t pos = 0;

    bool ReadByte(uint8_t& out) {
        if (pos >= len) return false;
        out = ptr[pos++];
        return true;
    }

    bool ReadLength(size_t& out_len) {
        uint8_t first = 0;
        if (!ReadByte(first)) return false;
        if ((first & 0x80u) == 0) {
            out_len = first;
            return pos + out_len <= len;
        }
        uint8_t count = first & 0x7Fu;
        if (count == 0 || count > 4) return false;
        size_t val = 0;
        for (uint8_t i = 0; i < count; ++i) {
            uint8_t b = 0;
            if (!ReadByte(b)) return false;
            val = (val << 8) | b;
        }
        if (pos + val > len) return false;
        out_len = val;
        return true;
    }

    bool ReadTlv(uint8_t expected_tag, DerReader& child) {
        uint8_t tag = 0;
        size_t tlv_len = 0;
        if (!ReadByte(tag) || tag != expected_tag) return false;
        if (!ReadLength(tlv_len)) return false;
        child = DerReader{ptr + pos, tlv_len, 0};
        pos += tlv_len;
        return true;
    }
};

// ---------------------------------------------------------------------------
// Minimal JSON helpers for JWT header & payload
// ---------------------------------------------------------------------------
std::string ToUpperAscii(std::string s) {
    for (char& c : s) {
        c = static_cast<char>(std::toupper(static_cast<unsigned char>(c)));
    }
    return s;
}

std::string ToLowerAscii(std::string s) {
    for (char& c : s) {
        c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    }
    return s;
}

bool FindJsonKeyValueStart(const std::string& json, const std::string& key, size_t& out_val_pos) {
    std::string needle = "\"" + key + "\"";
    size_t pos = 0;
    while ((pos = json.find(needle, pos)) != std::string::npos) {
        size_t p = pos + needle.size();
        while (p < json.size() && std::isspace(static_cast<unsigned char>(json[p]))) ++p;
        if (p < json.size() && json[p] == ':') {
            ++p;
            while (p < json.size() && std::isspace(static_cast<unsigned char>(json[p]))) ++p;
            out_val_pos = p;
            return true;
        }
        pos += needle.size();
    }
    return false;
}

bool ExtractJsonString(const std::string& json, const std::string& key, std::string& out) {
    size_t p = 0;
    if (!FindJsonKeyValueStart(json, key, p)) return false;
    if (p >= json.size() || json[p] != '"') return false;
    ++p;
    std::string res;
    while (p < json.size()) {
        char c = json[p++];
        if (c == '\\' && p < json.size()) {
            res.push_back(json[p++]);
        } else if (c == '"') {
            out = res;
            return true;
        } else {
            res.push_back(c);
        }
    }
    return false;
}

bool ExtractJsonInt64(const std::string& json, const std::string& key, int64_t& out) {
    size_t p = 0;
    if (!FindJsonKeyValueStart(json, key, p)) return false;
    if (p >= json.size()) return false;
    bool quoted = false;
    if (json[p] == '"') {
        quoted = true;
        ++p;
    }
    bool neg = false;
    if (p < json.size() && json[p] == '-') {
        neg = true;
        ++p;
    }
    if (p >= json.size() || !std::isdigit(static_cast<unsigned char>(json[p]))) return false;
    uint64_t val = 0;
    while (p < json.size() && std::isdigit(static_cast<unsigned char>(json[p]))) {
        uint64_t digit = static_cast<uint64_t>(json[p] - '0');
        if (val > (std::numeric_limits<uint64_t>::max() - digit) / 10ULL) return false;
        val = val * 10ULL + digit;
        ++p;
    }
    if (quoted && (p >= json.size() || json[p] != '"')) return false;
    out = neg ? -static_cast<int64_t>(val) : static_cast<int64_t>(val);
    return true;
}

bool IsDeniedTier(const std::string& norm_tier) {
    return norm_tier == "free" ||
           norm_tier == "none" ||
           norm_tier == "basic" ||
           norm_tier == "revoked" ||
           norm_tier == "expired" ||
           norm_tier == "locked" ||
           norm_tier == "blocked" ||
           norm_tier == "suspended" ||
           norm_tier == "disabled";
}

}  // namespace

void Sha256(const uint8_t* data, size_t len, uint8_t out_hash[32]) {
    uint32_t state[8] = {
        0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
        0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u
    };

    size_t full_blocks = len / 64;
    for (size_t i = 0; i < full_blocks; ++i) {
        Sha256Compress(state, data + i * 64);
    }

    uint8_t tail[128];
    std::memset(tail, 0, sizeof(tail));
    size_t rem = len % 64;
    if (rem > 0) {
        std::memcpy(tail, data + full_blocks * 64, rem);
    }
    tail[rem] = 0x80u;

    size_t total_tail_len = (rem < 56) ? 64 : 128;
    uint64_t bit_len = static_cast<uint64_t>(len) * 8ULL;
    for (int i = 0; i < 8; ++i) {
        tail[total_tail_len - 1 - i] = static_cast<uint8_t>((bit_len >> (i * 8)) & 0xFFu);
    }

    Sha256Compress(state, tail);
    if (total_tail_len == 128) {
        Sha256Compress(state, tail + 64);
    }

    for (int i = 0; i < 8; ++i) {
        out_hash[i * 4] = static_cast<uint8_t>((state[i] >> 24) & 0xFFu);
        out_hash[i * 4 + 1] = static_cast<uint8_t>((state[i] >> 16) & 0xFFu);
        out_hash[i * 4 + 2] = static_cast<uint8_t>((state[i] >> 8) & 0xFFu);
        out_hash[i * 4 + 3] = static_cast<uint8_t>(state[i] & 0xFFu);
    }
}

bool Base64UrlDecode(const std::string& input, std::vector<uint8_t>& out) {
    out.clear();
    if (input.empty()) return false;
    uint32_t buf = 0;
    int bits = 0;
    for (char ch : input) {
        if (ch == '=') break;
        int val = -1;
        if (ch >= 'A' && ch <= 'Z') val = ch - 'A';
        else if (ch >= 'a' && ch <= 'z') val = ch - 'a' + 26;
        else if (ch >= '0' && ch <= '9') val = ch - '0' + 52;
        else if (ch == '-' || ch == '+') val = 62;
        else if (ch == '_' || ch == '/') val = 63;
        else if (std::isspace(static_cast<unsigned char>(ch))) continue;
        else return false;

        buf = (buf << 6) | static_cast<uint32_t>(val);
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            out.push_back(static_cast<uint8_t>((buf >> bits) & 0xFFu));
        }
    }
    return !out.empty();
}

bool ParseRsaSpkiDer(const std::vector<uint8_t>& der, RsaPublicKey& out_key) {
    DerReader root{der.data(), der.size(), 0};
    DerReader spki_seq{};
    if (!root.ReadTlv(0x30, spki_seq)) return false;

    DerReader alg_seq{};
    if (!spki_seq.ReadTlv(0x30, alg_seq)) return false;

    DerReader bit_str{};
    if (!spki_seq.ReadTlv(0x03, bit_str)) return false;
    uint8_t unused_bits = 1;
    if (!bit_str.ReadByte(unused_bits) || unused_bits != 0) return false;

    DerReader rsa_seq{};
    if (!bit_str.ReadTlv(0x30, rsa_seq)) return false;

    DerReader mod_int{};
    DerReader exp_int{};
    if (!rsa_seq.ReadTlv(0x02, mod_int)) return false;
    if (!rsa_seq.ReadTlv(0x02, exp_int)) return false;

    size_t mod_off = (mod_int.len > 0 && mod_int.ptr[0] == 0x00) ? 1 : 0;
    size_t exp_off = (exp_int.len > 0 && exp_int.ptr[0] == 0x00) ? 1 : 0;
    if (mod_int.len <= mod_off || exp_int.len <= exp_off) return false;

    out_key.modulus_be.assign(mod_int.ptr + mod_off, mod_int.ptr + mod_int.len);
    out_key.exponent_be.assign(exp_int.ptr + exp_off, exp_int.ptr + exp_int.len);
    return out_key.modulus_be.size() >= 128;
}

bool VerifyRs256Signature(
    const uint8_t* message,
    size_t message_len,
    const uint8_t* signature,
    size_t signature_len,
    const RsaPublicKey& pub_key
) {
    const size_t k = pub_key.modulus_be.size();
    if (k < 128 || signature_len != k) return false;

    BigUint n = BigUint::FromBytesBE(pub_key.modulus_be.data(), pub_key.modulus_be.size());
    BigUint e = BigUint::FromBytesBE(pub_key.exponent_be.data(), pub_key.exponent_be.size());
    BigUint s = BigUint::FromBytesBE(signature, signature_len);
    if (n.IsZero() || e.IsZero() || Compare(s, n) >= 0) return false;

    BigUint m = ModPow(s, e, n);
    std::vector<uint8_t> em = m.ToBytesBE(k);

    static constexpr uint8_t kDigestInfoPrefix[19] = {
        0x30, 0x31, 0x30, 0x0d, 0x06, 0x09, 0x60, 0x86, 0x48, 0x01,
        0x65, 0x03, 0x04, 0x02, 0x01, 0x05, 0x00, 0x04, 0x20
    };
    const size_t t_len = sizeof(kDigestInfoPrefix) + 32;
    if (k < t_len + 11) return false;

    uint8_t hash[32];
    Sha256(message, message_len, hash);

    uint8_t diff = 0;
    diff |= static_cast<uint8_t>(em[0] ^ 0x00u);
    diff |= static_cast<uint8_t>(em[1] ^ 0x01u);
    const size_t ps_end = k - t_len - 1;
    for (size_t i = 2; i < ps_end; ++i) {
        diff |= static_cast<uint8_t>(em[i] ^ 0xFFu);
    }
    diff |= static_cast<uint8_t>(em[ps_end] ^ 0x00u);
    for (size_t i = 0; i < sizeof(kDigestInfoPrefix); ++i) {
        diff |= static_cast<uint8_t>(em[ps_end + 1 + i] ^ kDigestInfoPrefix[i]);
    }
    for (size_t i = 0; i < 32; ++i) {
        diff |= static_cast<uint8_t>(em[ps_end + 1 + sizeof(kDigestInfoPrefix) + i] ^ hash[i]);
    }

    SecureZero(hash, sizeof(hash));
    return diff == 0;
}

VerifiedClaims VerifyKinoXToken(
    const std::string& jwt_token,
    const std::string& expected_device_id,
    const std::string& expected_app_id,
    int64_t now_epoch_sec,
    int64_t last_verified_epoch_sec,
    int64_t elapsed_ms_since_verify,
    int64_t recheck_by_hint_epoch_sec,
    bool signature_trusted,
    const RsaPublicKey& pub_key
) {
    VerifiedClaims out;

    // Resigned / tampered APK: drop VIP gracefully without crashing
    if (!signature_trusted) {
        out.status = kStatusTampered;
        return out;
    }

    if (jwt_token.empty()) {
        out.status = kStatusUnactivated;
        return out;
    }

    const size_t dot1 = jwt_token.find('.');
    if (dot1 == std::string::npos) {
        out.status = kStatusMalformedToken;
        return out;
    }
    const size_t dot2 = jwt_token.find('.', dot1 + 1);
    if (dot2 == std::string::npos || jwt_token.find('.', dot2 + 1) != std::string::npos) {
        out.status = kStatusMalformedToken;
        return out;
    }

    const std::string header_b64 = jwt_token.substr(0, dot1);
    const std::string payload_b64 = jwt_token.substr(dot1 + 1, dot2 - dot1 - 1);
    const std::string sig_b64 = jwt_token.substr(dot2 + 1);

    std::vector<uint8_t> header_bytes, payload_bytes, sig_bytes;
    if (!Base64UrlDecode(header_b64, header_bytes) ||
        !Base64UrlDecode(payload_b64, payload_bytes) ||
        !Base64UrlDecode(sig_b64, sig_bytes)) {
        out.status = kStatusMalformedToken;
        return out;
    }

    const std::string header_json(header_bytes.begin(), header_bytes.end());
    std::string alg;
    if (!ExtractJsonString(header_json, "alg", alg) || ToUpperAscii(alg) != "RS256") {
        out.status = kStatusInvalidSignature;
        return out;
    }
    ExtractJsonString(header_json, "kid", out.kid);

    const std::string signing_input = jwt_token.substr(0, dot2);
    if (!VerifyRs256Signature(
            reinterpret_cast<const uint8_t*>(signing_input.data()),
            signing_input.size(),
            sig_bytes.data(),
            sig_bytes.size(),
            pub_key)) {
        out.status = kStatusInvalidSignature;
        return out;
    }

    const std::string payload_json(payload_bytes.begin(), payload_bytes.end());

    // Extract exp or rs256_exp
    int64_t exp = 0;
    if (!ExtractJsonInt64(payload_json, "exp", exp) || exp <= 0) {
        if (!ExtractJsonInt64(payload_json, "rs256_exp", exp) || exp <= 0) {
            out.status = kStatusMalformedToken;
            return out;
        }
    }
    out.exp_epoch_sec = exp;
    ExtractJsonInt64(payload_json, "iat", out.iat_epoch_sec);

    // Optional recheck_by in JWT payload or caller hint
    int64_t token_recheck_by = 0;
    ExtractJsonInt64(payload_json, "recheck_by", token_recheck_by);
    int64_t effective_recheck_by = 0;
    if (token_recheck_by > 0 && recheck_by_hint_epoch_sec > 0) {
        effective_recheck_by = std::min(token_recheck_by, recheck_by_hint_epoch_sec);
    } else if (token_recheck_by > 0) {
        effective_recheck_by = token_recheck_by;
    } else if (recheck_by_hint_epoch_sec > 0) {
        effective_recheck_by = recheck_by_hint_epoch_sec;
    }
    out.recheck_by_epoch_sec = effective_recheck_by;

    // Extract device_id (support both device_id and did)
    std::string token_did;
    if (!ExtractJsonString(payload_json, "device_id", token_did)) {
        ExtractJsonString(payload_json, "did", token_did);
    }
    out.device_id = token_did;
    if (token_did.empty() || ToUpperAscii(token_did) != ToUpperAscii(expected_device_id)) {
        out.status = kStatusDeviceMismatch;
        return out;
    }

    // Extract optional app_id / app claim (if explicitly bound to another app, reject)
    std::string token_app;
    if (!ExtractJsonString(payload_json, "app_id", token_app)) {
        ExtractJsonString(payload_json, "app", token_app);
    }
    out.app_id = token_app;
    if (!token_app.empty()) {
        std::string norm_app = ToLowerAscii(token_app);
        std::string norm_expected = ToLowerAscii(expected_app_id);
        if (norm_app != norm_expected &&
            norm_app != "kinox" &&
            norm_app != "kinox_android" &&
            norm_app != "combo" &&
            norm_app != "all") {
            out.status = kStatusWrongApp;
            return out;
        }
    }

    // Extract optional tier claim: reject explicit Free/Revoked/Locked tiers
    std::string token_tier;
    if (ExtractJsonString(payload_json, "tier", token_tier)) {
        out.tier = token_tier;
        std::string norm_tier = ToLowerAscii(token_tier);
        if (IsDeniedTier(norm_tier)) {
            out.status = (norm_tier == "revoked" || norm_tier == "locked" || norm_tier == "blocked")
                             ? kStatusLocked
                             : kStatusExpired;
            out.effective_mask = 0u;
            return out;
        }
    }

    // Extract features_mask (support features_mask, feature_mask, and mask)
    int64_t mask_signed = 0;
    if (!ExtractJsonInt64(payload_json, "features_mask", mask_signed)) {
        if (!ExtractJsonInt64(payload_json, "feature_mask", mask_signed)) {
            if (!ExtractJsonInt64(payload_json, "mask", mask_signed)) {
                out.status = kStatusMalformedToken;
                return out;
            }
        }
    }
    if (mask_signed < 0) {
        out.status = kStatusWrongApp;
        return out;
    }
    out.raw_mask = static_cast<uint32_t>(mask_signed);
    const uint32_t effective = out.raw_mask & kKinoXMask;

    // Mask gate: KinoX requires (features_mask & 258048) != 0
    if (effective == 0u) {
        out.status = kStatusWrongApp;
        out.effective_mask = 0u;
        return out;
    }

    // Expiry check (rs256_exp / exp)
    if (now_epoch_sec >= exp) {
        out.status = kStatusExpired;
        out.effective_mask = 0u;
        return out;
    }

    // Offline 3-day ceiling check using recheck_by + last_verified + monotonic clock
    int64_t remaining = std::max<int64_t>(0, exp - now_epoch_sec);
    if (effective_recheck_by > 0) {
        if (now_epoch_sec >= effective_recheck_by) {
            out.status = kStatusOfflineGraceExceeded;
            out.effective_mask = 0u;
            out.offline_remaining_sec = 0;
            return out;
        }
        remaining = std::min(remaining, effective_recheck_by - now_epoch_sec);
    }

    if (last_verified_epoch_sec > 0) {
        if (now_epoch_sec + kClockRollbackToleranceSec < last_verified_epoch_sec) {
            out.status = kStatusOfflineGraceExceeded;
            out.effective_mask = 0u;
            out.offline_remaining_sec = 0;
            return out;
        }
        const int64_t wall_offline_sec = std::max<int64_t>(0, now_epoch_sec - last_verified_epoch_sec);
        const int64_t mono_offline_sec = elapsed_ms_since_verify > 0 ? (elapsed_ms_since_verify / 1000LL) : 0LL;
        const int64_t effective_offline_sec = std::max(wall_offline_sec, mono_offline_sec);
        if (effective_offline_sec > kOfflineGraceMaxSec) {
            out.status = kStatusOfflineGraceExceeded;
            out.effective_mask = 0u;
            out.offline_remaining_sec = 0;
            return out;
        }
        remaining = std::min(remaining, kOfflineGraceMaxSec - effective_offline_sec);
    } else {
        remaining = std::min(remaining, kOfflineGraceMaxSec);
    }

    out.offline_remaining_sec = remaining;
    out.effective_mask = effective;
    out.status = kStatusActive;
    return out;
}

std::string DeobfuscateXor(const uint8_t* encoded, size_t len, uint8_t seed) {
    std::string out(len, '\0');
    for (size_t i = 0; i < len; ++i) {
        uint8_t key_byte = static_cast<uint8_t>((seed + i * 31u) ^ 0xA5u);
        out[i] = static_cast<char>(encoded[i] ^ key_byte);
    }
    return out;
}

void SecureZero(void* ptr, size_t len) {
    volatile uint8_t* p = reinterpret_cast<volatile uint8_t*>(ptr);
    while (len--) {
        *p++ = 0;
    }
}

}  // namespace kinox_license
