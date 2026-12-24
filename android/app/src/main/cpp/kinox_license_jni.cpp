#include <jni.h>
#include <algorithm>
#include <cctype>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "kinox_keys_obf.h"
#include "rs256_core.h"

namespace {

using namespace kinox_license;

std::mutex g_mutex;
bool g_signature_checked = false;
bool g_signature_trusted = true;
VerifyStatus g_status = kStatusUnactivated;
uint32_t g_raw_mask = 0;
uint32_t g_effective_mask = 0;
int64_t g_exp_epoch_sec = 0;
int64_t g_recheck_by_epoch_sec = 0;
int64_t g_last_verified_epoch_sec = 0;
int64_t g_offline_remaining_sec = 0;

std::string JStringToStd(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* chars = env->GetStringUTFChars(s, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

std::string BytesToUpperHex(const uint8_t* data, size_t len) {
    static constexpr char kHex[] = "0123456789ABCDEF";
    std::string out;
    out.reserve(len * 2);
    for (size_t i = 0; i < len; ++i) {
        out.push_back(kHex[(data[i] >> 4) & 0x0Fu]);
        out.push_back(kHex[data[i] & 0x0Fu]);
    }
    return out;
}

bool LoadEmbeddedPublicKey(RsaPublicKey& out_key) {
    std::vector<uint8_t> der(sizeof(kinox_obf::kPubKeyDerEncoded));
    for (size_t i = 0; i < der.size(); ++i) {
        uint8_t key_byte = static_cast<uint8_t>((kinox_obf::kPubKeySeed + i * 31u) ^ 0xA5u);
        der[i] = static_cast<uint8_t>(kinox_obf::kPubKeyDerEncoded[i] ^ key_byte);
    }
    bool ok = ParseRsaSpkiDer(der, out_key);
    SecureZero(der.data(), der.size());
    return ok;
}

void ResetStateLocked() {
    g_status = kStatusUnactivated;
    g_raw_mask = 0;
    g_effective_mask = 0;
    g_exp_epoch_sec = 0;
    g_recheck_by_epoch_sec = 0;
    g_last_verified_epoch_sec = 0;
    g_offline_remaining_sec = 0;
}

bool IsVipCurrentlyActiveLocked(int64_t now_epoch_sec, int64_t elapsed_ms_since_verify) {
    if (!g_signature_trusted) {
        g_status = kStatusTampered;
        g_effective_mask = 0;
        return false;
    }
    if (g_status != kStatusActive) return false;
    if ((g_effective_mask & kKinoXMask) == 0u) return false;
    if (g_exp_epoch_sec <= 0 || now_epoch_sec >= g_exp_epoch_sec) {
        g_status = kStatusExpired;
        g_effective_mask = 0;
        g_offline_remaining_sec = 0;
        return false;
    }

    int64_t remaining = std::max<int64_t>(0, g_exp_epoch_sec - now_epoch_sec);
    if (g_recheck_by_epoch_sec > 0) {
        if (now_epoch_sec >= g_recheck_by_epoch_sec) {
            g_status = kStatusOfflineGraceExceeded;
            g_effective_mask = 0;
            g_offline_remaining_sec = 0;
            return false;
        }
        remaining = std::min(remaining, g_recheck_by_epoch_sec - now_epoch_sec);
    }

    if (g_last_verified_epoch_sec > 0) {
        if (now_epoch_sec + kClockRollbackToleranceSec < g_last_verified_epoch_sec) {
            g_status = kStatusOfflineGraceExceeded;
            g_effective_mask = 0;
            g_offline_remaining_sec = 0;
            return false;
        }
        int64_t wall_offline = std::max<int64_t>(0, now_epoch_sec - g_last_verified_epoch_sec);
        int64_t mono_offline = elapsed_ms_since_verify > 0 ? (elapsed_ms_since_verify / 1000LL) : 0LL;
        int64_t eff_offline = std::max(wall_offline, mono_offline);
        if (eff_offline > kOfflineGraceMaxSec) {
            g_status = kStatusOfflineGraceExceeded;
            g_effective_mask = 0;
            g_offline_remaining_sec = 0;
            return false;
        }
        remaining = std::min(remaining, kOfflineGraceMaxSec - eff_offline);
    }
    g_offline_remaining_sec = remaining;
    return true;
}

// Reads first APK signing certificate SHA-256 via PackageManager JNI without ever crashing
bool ExtractApkSigningCertSha256(JNIEnv* env, jobject context, std::string& out_hex) {
    if (!context) return false;
    jclass ctx_cls = env->GetObjectClass(context);
    if (!ctx_cls) return false;

    jmethodID get_pm = env->GetMethodID(ctx_cls, "getPackageManager", "()Landroid/content/pm/PackageManager;");
    jmethodID get_pkg = env->GetMethodID(ctx_cls, "getPackageName", "()Ljava/lang/String;");
    if (!get_pm || !get_pkg) {
        env->ExceptionClear();
        return false;
    }

    jobject pm = env->CallObjectMethod(context, get_pm);
    jstring pkg = static_cast<jstring>(env->CallObjectMethod(context, get_pkg));
    if (env->ExceptionCheck() || !pm || !pkg) {
        env->ExceptionClear();
        return false;
    }

    jclass pm_cls = env->GetObjectClass(pm);
    jmethodID get_pkg_info = env->GetMethodID(
        pm_cls, "getPackageInfo", "(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;");
    if (!get_pkg_info) {
        env->ExceptionClear();
        return false;
    }

    // Try GET_SIGNING_CERTIFICATES (0x08000000, API 28+) first, fallback to GET_SIGNATURES (0x40)
    jobject pkg_info = env->CallObjectMethod(pm, get_pkg_info, pkg, static_cast<jint>(0x08000000));
    if (env->ExceptionCheck() || !pkg_info) {
        env->ExceptionClear();
        pkg_info = env->CallObjectMethod(pm, get_pkg_info, pkg, static_cast<jint>(0x00000040));
    }
    if (env->ExceptionCheck() || !pkg_info) {
        env->ExceptionClear();
        return false;
    }

    jclass pi_cls = env->GetObjectClass(pkg_info);
    jobjectArray sig_array = nullptr;

    jfieldID signing_info_fid = env->GetFieldID(pi_cls, "signingInfo", "Landroid/content/pm/SigningInfo;");
    if (signing_info_fid) {
        jobject signing_info = env->GetObjectField(pkg_info, signing_info_fid);
        if (signing_info) {
            jclass si_cls = env->GetObjectClass(signing_info);
            jmethodID get_signers = env->GetMethodID(
                si_cls, "getApkContentsSigners", "()[Landroid/content/pm/Signature;");
            if (get_signers) {
                sig_array = static_cast<jobjectArray>(env->CallObjectMethod(signing_info, get_signers));
            }
        }
    }
    env->ExceptionClear();

    if (!sig_array) {
        jfieldID sigs_fid = env->GetFieldID(pi_cls, "signatures", "[Landroid/content/pm/Signature;");
        if (sigs_fid) {
            sig_array = static_cast<jobjectArray>(env->GetObjectField(pkg_info, sigs_fid));
        }
        env->ExceptionClear();
    }

    if (!sig_array || env->GetArrayLength(sig_array) <= 0) {
        return false;
    }

    jobject sig_obj = env->GetObjectArrayElement(sig_array, 0);
    if (!sig_obj) return false;

    jclass sig_cls = env->GetObjectClass(sig_obj);
    jmethodID to_byte_array = env->GetMethodID(sig_cls, "toByteArray", "()[B");
    if (!to_byte_array) {
        env->ExceptionClear();
        return false;
    }

    jbyteArray cert_bytes = static_cast<jbyteArray>(env->CallObjectMethod(sig_obj, to_byte_array));
    if (env->ExceptionCheck() || !cert_bytes) {
        env->ExceptionClear();
        return false;
    }

    jsize cert_len = env->GetArrayLength(cert_bytes);
    if (cert_len <= 0) return false;
    std::vector<uint8_t> raw(static_cast<size_t>(cert_len));
    env->GetByteArrayRegion(cert_bytes, 0, cert_len, reinterpret_cast<jbyte*>(raw.data()));

    uint8_t digest[32];
    Sha256(raw.data(), raw.size(), digest);
    out_hex = BytesToUpperHex(digest, sizeof(digest));
    SecureZero(digest, sizeof(digest));
    return true;
}

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeGetApiUrl(JNIEnv* env, jclass) {
    std::string url = DeobfuscateXor(
        kinox_obf::kApiUrlEncoded,
        sizeof(kinox_obf::kApiUrlEncoded),
        kinox_obf::kApiUrlSeed);
    jstring result = env->NewStringUTF(url.c_str());
    SecureZero(url.data(), url.size());
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeVerifyAppSignature(
    JNIEnv* env, jclass, jobject context, jstring expectedCertSha256) {
    std::lock_guard<std::mutex> lock(g_mutex);
    g_signature_checked = true;

    std::string actual_hex;
    if (!ExtractApkSigningCertSha256(env, context, actual_hex)) {
        // Cannot read cert -> fail safe: drop VIP cleanly, never crash
        g_signature_trusted = false;
        ResetStateLocked();
        g_status = kStatusTampered;
        return JNI_FALSE;
    }

    // Priority 1: native obfuscated release cert digest if pinned
    std::string pinned_hex;
    if (kinox_obf::kReleaseCertSha256Len > 0) {
        pinned_hex = DeobfuscateXor(
            kinox_obf::kReleaseCertSha256Encoded,
            kinox_obf::kReleaseCertSha256Len,
            kinox_obf::kReleaseCertSeed);
    } else if (expectedCertSha256 != nullptr) {
        pinned_hex = JStringToStd(env, expectedCertSha256);
    }

    if (!pinned_hex.empty()) {
        std::string norm_pinned;
        norm_pinned.reserve(pinned_hex.size());
        for (char c : pinned_hex) {
            if (c != ':' && !std::isspace(static_cast<unsigned char>(c))) {
                norm_pinned.push_back(static_cast<char>(std::toupper(static_cast<unsigned char>(c))));
            }
        }
        bool matched = (actual_hex == norm_pinned);
        SecureZero(pinned_hex.data(), pinned_hex.size());
        g_signature_trusted = matched;
        if (!matched) {
            ResetStateLocked();
            g_status = kStatusTampered;
            return JNI_FALSE;
        }
    } else {
        // No cert pinned yet (acceptance/dev keystore): trust valid APK cert
        g_signature_trusted = true;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeIsSignatureTrusted(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return g_signature_trusted ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeVerifyRs256Token(
    JNIEnv* env,
    jclass,
    jstring jwtToken,
    jstring deviceId,
    jstring appId,
    jlong nowEpochSec,
    jlong lastVerifiedEpochSec,
    jlong elapsedMsSinceVerify,
    jlong recheckByEpochSec) {
    std::lock_guard<std::mutex> lock(g_mutex);

    RsaPublicKey pub_key;
    if (!LoadEmbeddedPublicKey(pub_key)) {
        ResetStateLocked();
        g_status = kStatusInvalidSignature;
        return static_cast<jint>(g_status);
    }

    const std::string token_str = JStringToStd(env, jwtToken);
    const std::string did_str = JStringToStd(env, deviceId);
    const std::string app_str = JStringToStd(env, appId);

    VerifiedClaims claims = VerifyKinoXToken(
        token_str,
        did_str,
        app_str,
        static_cast<int64_t>(nowEpochSec),
        static_cast<int64_t>(lastVerifiedEpochSec),
        static_cast<int64_t>(elapsedMsSinceVerify),
        static_cast<int64_t>(recheckByEpochSec),
        g_signature_trusted,
        pub_key);

    SecureZero(pub_key.modulus_be.data(), pub_key.modulus_be.size());
    SecureZero(pub_key.exponent_be.data(), pub_key.exponent_be.size());

    g_status = claims.status;
    g_raw_mask = claims.raw_mask;
    g_effective_mask = (claims.status == kStatusActive) ? claims.effective_mask : 0u;
    g_exp_epoch_sec = claims.exp_epoch_sec;
    g_recheck_by_epoch_sec = claims.recheck_by_epoch_sec;
    g_last_verified_epoch_sec = static_cast<int64_t>(lastVerifiedEpochSec);
    g_offline_remaining_sec = claims.offline_remaining_sec;

    return static_cast<jint>(g_status);
}

JNIEXPORT jboolean JNICALL
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeIsVipActive(
    JNIEnv*, jclass, jlong nowEpochSec, jlong elapsedMsSinceVerify) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return IsVipCurrentlyActiveLocked(
               static_cast<int64_t>(nowEpochSec),
               static_cast<int64_t>(elapsedMsSinceVerify))
               ? JNI_TRUE
               : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeCheckVipFeatureAllowed(
    JNIEnv*, jclass, jint featureBitMask, jlong nowEpochSec, jlong elapsedMsSinceVerify) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!IsVipCurrentlyActiveLocked(
            static_cast<int64_t>(nowEpochSec),
            static_cast<int64_t>(elapsedMsSinceVerify))) {
        return JNI_FALSE;
    }
    uint32_t req = static_cast<uint32_t>(featureBitMask) & kKinoXMask;
    if (req == 0u) return JNI_FALSE;
    return ((g_effective_mask & req) == req) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeGetEffectiveMask(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return g_signature_trusted ? static_cast<jint>(g_effective_mask) : 0;
}

JNIEXPORT jint JNICALL
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeGetRawMask(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return static_cast<jint>(g_raw_mask);
}

JNIEXPORT jlong JNICALL
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeGetExpiryEpochSec(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return static_cast<jlong>(g_exp_epoch_sec);
}

JNIEXPORT jlong JNICALL
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeGetOfflineRemainingSec(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return static_cast<jlong>(g_offline_remaining_sec);
}

JNIEXPORT void JNICALL
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeResetState(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    ResetStateLocked();
}

}  // extern "C"
