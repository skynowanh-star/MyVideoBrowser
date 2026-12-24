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
bool g_signature_trusted = false;  // Fail-closed until verified!
VerifyStatus g_status = kStatusUnactivated;
uint32_t g_raw_mask = 0;
uint32_t g_effective_mask = 0;
int64_t g_iat_epoch_sec = 0;
int64_t g_exp_epoch_sec = 0;
int64_t g_recheck_by_epoch_sec = 0;
int64_t g_last_verified_epoch_sec = 0;
int64_t g_vip_remaining_sec = 0;
int64_t g_offline_remaining_sec = 0;

std::string JStringToStd(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* chars = env->GetStringUTFChars(s, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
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
    g_iat_epoch_sec = 0;
    g_exp_epoch_sec = 0;
    g_recheck_by_epoch_sec = 0;
    g_last_verified_epoch_sec = 0;
    g_vip_remaining_sec = 0;
    g_offline_remaining_sec = 0;
}

bool IsVipCurrentlyActiveLocked(int64_t now_epoch_sec, int64_t elapsed_ms_since_verify) {
    if (!g_signature_checked || !g_signature_trusted) {
        g_status = kStatusTampered;
        g_effective_mask = 0;
        g_vip_remaining_sec = 0;
        g_offline_remaining_sec = 0;
        return false;
    }
    if (g_status != kStatusActive) {
        g_effective_mask = 0;
        g_vip_remaining_sec = 0;
        g_offline_remaining_sec = 0;
        return false;
    }
    if ((g_effective_mask & kKinoXMask) == 0u) {
        g_effective_mask = 0;
        g_vip_remaining_sec = 0;
        g_offline_remaining_sec = 0;
        return false;
    }
    if (elapsed_ms_since_verify < 0) {
        g_status = kStatusOfflineGraceExceeded;
        g_effective_mask = 0;
        g_vip_remaining_sec = 0;
        g_offline_remaining_sec = 0;
        return false;
    }

    const int64_t mono_offline = elapsed_ms_since_verify / 1000LL;
    int64_t eff_offline = mono_offline;
    int64_t effective_now = now_epoch_sec;

    if (g_last_verified_epoch_sec > 0) {
        if (now_epoch_sec + kClockRollbackToleranceSec < g_last_verified_epoch_sec) {
            g_status = kStatusOfflineGraceExceeded;
            g_effective_mask = 0;
            g_vip_remaining_sec = 0;
            g_offline_remaining_sec = 0;
            return false;
        }
        const int64_t wall_offline = std::max<int64_t>(0, now_epoch_sec - g_last_verified_epoch_sec);
        eff_offline = std::max(wall_offline, mono_offline);
        effective_now = g_last_verified_epoch_sec + eff_offline;
    } else if (mono_offline > 0) {
        effective_now = now_epoch_sec + mono_offline;
    }

    if (g_iat_epoch_sec <= 0 || g_exp_epoch_sec <= g_iat_epoch_sec ||
        effective_now + kClockRollbackToleranceSec < g_iat_epoch_sec) {
        g_status = kStatusOfflineGraceExceeded;
        g_effective_mask = 0;
        g_vip_remaining_sec = 0;
        g_offline_remaining_sec = 0;
        return false;
    }

    if (effective_now >= g_exp_epoch_sec) {
        g_status = kStatusExpired;
        g_effective_mask = 0;
        g_vip_remaining_sec = 0;
        g_offline_remaining_sec = 0;
        return false;
    }

    if (eff_offline > kOfflineGraceMaxSec) {
        g_status = kStatusOfflineGraceExceeded;
        g_effective_mask = 0;
        g_vip_remaining_sec = 0;
        g_offline_remaining_sec = 0;
        return false;
    }

    if (g_recheck_by_epoch_sec > 0 && effective_now >= g_recheck_by_epoch_sec) {
        g_status = kStatusOfflineGraceExceeded;
        g_effective_mask = 0;
        g_vip_remaining_sec = 0;
        g_offline_remaining_sec = 0;
        return false;
    }

    const int64_t vip_rem = std::max<int64_t>(0, g_exp_epoch_sec - effective_now);
    int64_t off_rem = std::min(vip_rem, std::max<int64_t>(0, kOfflineGraceMaxSec - eff_offline));
    if (g_recheck_by_epoch_sec > 0) {
        off_rem = std::min(off_rem, std::max<int64_t>(0, g_recheck_by_epoch_sec - effective_now));
    }

    g_vip_remaining_sec = vip_rem;
    g_offline_remaining_sec = off_rem;
    return true;
}

int GetAndroidSdkInt(JNIEnv* env) {
    jclass ver_cls = env->FindClass("android/os/Build$VERSION");
    if (!ver_cls || env->ExceptionCheck()) {
        env->ExceptionClear();
        return -1;
    }
    jfieldID sdk_fid = env->GetStaticFieldID(ver_cls, "SDK_INT", "I");
    if (!sdk_fid || env->ExceptionCheck()) {
        env->ExceptionClear();
        return -1;
    }
    jint sdk = env->GetStaticIntField(ver_cls, sdk_fid);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return -1;
    }
    return static_cast<int>(sdk);
}

// Reads raw X.509 DER bytes of the APK signing certificate via PackageManager JNI without crashing.
// Fail-closed: verifies exact package name, uses SigningInfo exclusively on API 28+ (no fallback to
// legacy GET_SIGNATURES), rejects multiple signers, and requires exactly 1 active APK signer.
bool ExtractApkSigningCertDer(JNIEnv* env, jobject context, std::vector<uint8_t>& out_der) {
    out_der.clear();
    if (!context) return false;
    const int sdk_int = GetAndroidSdkInt(env);
    if (sdk_int < 26) return false;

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

    // Fail-closed against repackaging under a different applicationId
    if (JStringToStd(env, pkg) != "com.phuc.kinox") {
        return false;
    }

    jclass pm_cls = env->GetObjectClass(pm);
    jmethodID get_pkg_info = env->GetMethodID(
        pm_cls, "getPackageInfo", "(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;");
    if (!get_pkg_info) {
        env->ExceptionClear();
        return false;
    }

    jobjectArray sig_array = nullptr;
    if (sdk_int >= 28) {
        // API 28+: strictly use GET_SIGNING_CERTIFICATES (0x08000000) — NO fallback to legacy GET_SIGNATURES.
        jobject pkg_info = env->CallObjectMethod(pm, get_pkg_info, pkg, static_cast<jint>(0x08000000));
        if (env->ExceptionCheck() || !pkg_info) {
            env->ExceptionClear();
            return false;
        }
        jclass pi_cls = env->GetObjectClass(pkg_info);
        jfieldID signing_info_fid = env->GetFieldID(pi_cls, "signingInfo", "Landroid/content/pm/SigningInfo;");
        if (!signing_info_fid || env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        jobject signing_info = env->GetObjectField(pkg_info, signing_info_fid);
        if (!signing_info || env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        jclass si_cls = env->GetObjectClass(signing_info);
        jmethodID has_multi = env->GetMethodID(si_cls, "hasMultipleSigners", "()Z");
        jmethodID get_signers = env->GetMethodID(
            si_cls, "getApkContentsSigners", "()[Landroid/content/pm/Signature;");
        if (!has_multi || !get_signers || env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        jboolean multi = env->CallBooleanMethod(signing_info, has_multi);
        if (env->ExceptionCheck() || multi == JNI_TRUE) {
            env->ExceptionClear();
            return false;
        }
        sig_array = static_cast<jobjectArray>(env->CallObjectMethod(signing_info, get_signers));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
    } else {
        // API 26-27 only: GET_SIGNATURES (0x40)
        jobject pkg_info = env->CallObjectMethod(pm, get_pkg_info, pkg, static_cast<jint>(0x00000040));
        if (env->ExceptionCheck() || !pkg_info) {
            env->ExceptionClear();
            return false;
        }
        jclass pi_cls = env->GetObjectClass(pkg_info);
        jfieldID sigs_fid = env->GetFieldID(pi_cls, "signatures", "[Landroid/content/pm/Signature;");
        if (!sigs_fid || env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        sig_array = static_cast<jobjectArray>(env->GetObjectField(pkg_info, sigs_fid));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
    }

    // Strictly require exactly 1 signer certificate
    if (!sig_array || env->GetArrayLength(sig_array) != 1) {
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
    out_der.resize(static_cast<size_t>(cert_len));
    env->GetByteArrayRegion(cert_bytes, 0, cert_len, reinterpret_cast<jbyte*>(out_der.data()));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        out_der.clear();
        return false;
    }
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
    g_signature_trusted = false;  // Fail-closed by default

    std::vector<uint8_t> cert_der;
    if (!ExtractApkSigningCertDer(env, context, cert_der)) {
        ResetStateLocked();
        g_status = kStatusTampered;
        return JNI_FALSE;
    }

    // Build-time CMake-injected expected cert SHA-256 (lowercase hex, 64 chars).
    // Fail-closed: if missing/empty/malformed -> NEVER fallback open.
    if (kinox_obf::kExpectedCertSha256Len != 64u) {
        SecureZero(cert_der.data(), cert_der.size());
        ResetStateLocked();
        g_status = kStatusTampered;
        return JNI_FALSE;
    }

    std::string expected_hex = DeobfuscateXor(
        kinox_obf::kExpectedCertSha256Encoded.data(),
        kinox_obf::kExpectedCertSha256Len,
        kinox_obf::kExpectedCertSeed);

    bool matched = VerifyCertDerSha256(cert_der.data(), cert_der.size(), expected_hex);

    // Optional caller-supplied check can only tighten (never weaken or override CMake pin).
    if (matched && expectedCertSha256 != nullptr) {
        std::string caller_hex = JStringToStd(env, expectedCertSha256);
        if (!caller_hex.empty()) {
            matched = VerifyCertDerSha256(cert_der.data(), cert_der.size(), caller_hex);
        }
        SecureZero(caller_hex.data(), caller_hex.size());
    }

    SecureZero(expected_hex.data(), expected_hex.size());
    SecureZero(cert_der.data(), cert_der.size());

    if (!matched) {
        g_signature_trusted = false;
        ResetStateLocked();
        g_status = kStatusTampered;
        return JNI_FALSE;
    }

    g_signature_trusted = true;
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeIsSignatureTrusted(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return (g_signature_checked && g_signature_trusted) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeVerifyRs256Token(
    JNIEnv* env,
    jclass,
    jstring canonicalToken,
    jstring deviceId,
    jstring /* appId */,
    jlong nowEpochSec,
    jlong lastVerifiedEpochSec,
    jlong elapsedMsSinceVerify,
    jlong recheckByEpochSec) {
    std::lock_guard<std::mutex> lock(g_mutex);

    if (!g_signature_checked || !g_signature_trusted) {
        ResetStateLocked();
        g_status = kStatusTampered;
        return static_cast<jint>(g_status);
    }

    RsaPublicKey pub_key;
    if (!LoadEmbeddedPublicKey(pub_key)) {
        ResetStateLocked();
        g_status = kStatusInvalidSignature;
        return static_cast<jint>(g_status);
    }

    const std::string token_str = JStringToStd(env, canonicalToken);
    const std::string did_str = JStringToStd(env, deviceId);

    VerifiedClaims claims = VerifyKinoXToken(
        token_str,
        did_str,
        static_cast<int64_t>(nowEpochSec),
        static_cast<int64_t>(lastVerifiedEpochSec),
        static_cast<int64_t>(elapsedMsSinceVerify),
        static_cast<int64_t>(recheckByEpochSec),
        g_signature_checked && g_signature_trusted,
        pub_key);

    SecureZero(pub_key.modulus_be.data(), pub_key.modulus_be.size());
    SecureZero(pub_key.exponent_be.data(), pub_key.exponent_be.size());

    g_status = claims.status;
    g_raw_mask = claims.raw_mask;
    g_effective_mask = (claims.status == kStatusActive) ? claims.effective_mask : 0u;
    g_iat_epoch_sec = claims.iat_epoch_sec;
    g_exp_epoch_sec = claims.exp_epoch_sec;
    g_recheck_by_epoch_sec = claims.recheck_by_epoch_sec;
    g_last_verified_epoch_sec = static_cast<int64_t>(lastVerifiedEpochSec);
    g_vip_remaining_sec = (claims.status == kStatusActive) ? claims.vip_remaining_sec : 0;
    g_offline_remaining_sec = (claims.status == kStatusActive) ? claims.offline_remaining_sec : 0;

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
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeGetStatus(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_signature_checked || !g_signature_trusted) {
        return static_cast<jint>(kStatusTampered);
    }
    return static_cast<jint>(g_status);
}

JNIEXPORT jint JNICALL
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeGetEffectiveMask(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return (g_signature_checked && g_signature_trusted) ? static_cast<jint>(g_effective_mask) : 0;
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
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeGetVipRemainingSec(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return (g_signature_checked && g_signature_trusted && g_status == kStatusActive)
               ? static_cast<jlong>(g_vip_remaining_sec)
               : 0L;
}

JNIEXPORT jlong JNICALL
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeGetOfflineRemainingSec(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return (g_signature_checked && g_signature_trusted && g_status == kStatusActive)
               ? static_cast<jlong>(g_offline_remaining_sec)
               : 0L;
}

JNIEXPORT void JNICALL
Java_com_phuc_kinox_license_NativeLicenseGuard_nativeResetState(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    ResetStateLocked();
}

}  // extern "C"
