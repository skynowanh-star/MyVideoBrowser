package com.phuc.kinox.license

import com.phuc.kinox.AdBlockLevel
import com.phuc.kinox.BypassMode

object LicenseConstants {
    const val APP_ID = "kinox_android"

    // Shared 3-app feature mask map:
    //   P2M / Keymapper : bits  0..5  = 63
    //   P2MDEX          : bits  6..11 = 4032
    //   KinoX Android   : bits 12..17 = 258048 (4096+8192+16384+32768+65536+131072)
    //   Combo 3-app     : 63 | 4032 | 258048 = 262143
    const val P2M_MASK = 63
    const val P2MDEX_MASK = 4032
    const val KINOX_MASK = 258048
    const val COMBO_MASK = 262143

    const val BIT_BYPASS_PROXY_RELAY = 1 shl 12   // 4096: vượt chặn mạng / proxy / relay Trình phát
    const val BIT_GLASS_TRANSPARENCY = 1 shl 13   // 8192: độ xuyên thấu kính
    const val BIT_FULL_ADBLOCK = 1 shl 14         // 16384: mức chặn quảng cáo đầy đủ
    const val BIT_INTRO_SKIP = 1 shl 15           // 32768: nhảy intro tùy chỉnh

    // Offline grace ceiling while the key is still entitled: 3 days
    // monotonic + 60s UI remaining ticker. This cap does NOT extend a
    // key past its real expiry (see POST_EXPIRY_OFFLINE_GRACE_SEC).
    const val OFFLINE_GRACE_MAX_SEC = 3L * 24L * 3600L // 259,200s
    // Phúc chốt 25/12: after the REAL key expiry, offline VIP may run
    // at most 5 more minutes, then it auto-revokes to Free — even if
    // the signed token / 3-day offline ceiling would run longer.
    // While still entitled, the 3-day offline cap above is unchanged.
    const val POST_EXPIRY_OFFLINE_GRACE_SEC = 5L * 60L // 300s
    const val CLOCK_ROLLBACK_TOLERANCE_SEC = 300L      // 5 minutes
    const val VIP_TICKER_INTERVAL_MS = 60_000L         // 60 seconds

    /**
     * Backend mixes units: expires_at/server_time/recheck_by may be epoch
     * MILLIseconds (Date.getTime()) while rs256_exp/token exp are epoch
     * SECONDS. Anything above 1e10 cannot be epoch seconds for this app
     * (1e10 s = year 2286; epoch ms today is ~1.76e12), so treat it as ms.
     * Every server/storage epoch must pass through here before comparing
     * with token exp — otherwise now(ms) >> exp(s) reads as EXPIRED.
     */
    fun normalizeEpochSec(value: Long): Long =
        if (value > 10_000_000_000L) value / 1000L else value

    // Free-tier basic defaults
    const val FREE_GLASS_TRANSPARENCY = 68
    const val FREE_INTRO_SKIP_SECONDS = 60

    // Native verify status codes (mirrors rs256_core.h)
    const val NATIVE_STATUS_UNACTIVATED = 0
    const val NATIVE_STATUS_ACTIVE = 1
    const val NATIVE_STATUS_EXPIRED = 2
    const val NATIVE_STATUS_LOCKED = 3
    const val NATIVE_STATUS_TAMPERED = 4
    const val NATIVE_STATUS_WRONG_APP = 5
    const val NATIVE_STATUS_DEVICE_MISMATCH = 6
    const val NATIVE_STATUS_OFFLINE_EXPIRED = 7
    const val NATIVE_STATUS_INVALID_SIG = 8
    const val NATIVE_STATUS_MALFORMED = 9
}

enum class KinoXFeature(
    val bitMask: Int,
    val bitIndex: Int,
    val title: String,
    val freeSummary: String,
    val vipSummary: String
) {
    BYPASS_PROXY_RELAY(
        bitMask = LicenseConstants.BIT_BYPASS_PROXY_RELAY,
        bitIndex = 12,
        title = "Vượt chặn mạng / Proxy / Relay Trình phát",
        freeSummary = "Free: tắt vượt chặn mạng, kết nối trực tiếp",
        vipSummary = "VIP: DPI, Auto Proxy, Proxy tay HTTP/SOCKS5, hồ sơ theo trang & relay Trình phát"
    ),
    GLASS_TRANSPARENCY(
        bitMask = LicenseConstants.BIT_GLASS_TRANSPARENCY,
        bitIndex = 13,
        title = "Độ xuyên thấu kính",
        freeSummary = "Free: mức kính cân bằng mặc định (68%)",
        vipSummary = "VIP: tùy chỉnh tự do 10%–100% & mọi preset (Trong veo / Cân bằng / Đậm)"
    ),
    FULL_ADBLOCK(
        bitMask = LicenseConstants.BIT_FULL_ADBLOCK,
        bitIndex = 14,
        title = "Chặn quảng cáo đầy đủ",
        freeSummary = "Free: chặn cơ bản mức Nhẹ (tracker & quảng cáo chính)",
        vipSummary = "VIP: mở mức Vừa / Mạnh, pop-under, banner fixed & danh sách chặn từ xa"
    ),
    INTRO_SKIP(
        bitMask = LicenseConstants.BIT_INTRO_SKIP,
        bitIndex = 15,
        title = "Nhảy Intro tùy chỉnh",
        freeSummary = "Free: nhảy Intro cơ bản +60s",
        vipSummary = "VIP: tùy chọn linh hoạt 60s / 85s / 90s / 120s cho Theater & Trình phát"
    )
}

/**
 * Pure policy functions mapping requested settings to effective Free/VIP values.
 * Guarantees graceful downgrade to Free basic levels without breaking Theater/Sniffer/ExoPlayer.
 */
object KinoXVipGate {
    fun effectiveBypassMode(requested: BypassMode, canBypassVip: Boolean): BypassMode {
        // Phúc chốt 24/12: Free tắt hẳn vượt chặn (kể cả DPI), mọi chế độ chỉ VIP bit12.
        return if (canBypassVip) requested else BypassMode.OFF
    }

    /** Helper đồng bộ MainActivity/LocalDpiProxy/PlayerActivity: chỉ VIP bit12. */
    fun canUseDpiOrProxy(canBypassVip: Boolean): Boolean = canBypassVip

    fun allowPlayerProxyRelay(canBypassVip: Boolean): Boolean = canBypassVip

    fun allowAutoProxyFallback(canBypassVip: Boolean): Boolean = canBypassVip

    fun effectiveGlassTransparency(savedPercent: Int, canGlassVip: Boolean): Int {
        return if (canGlassVip) savedPercent.coerceIn(10, 100) else LicenseConstants.FREE_GLASS_TRANSPARENCY
    }

    fun effectiveAdBlockLevel(requested: AdBlockLevel, canFullAdBlockVip: Boolean): AdBlockLevel {
        if (canFullAdBlockVip) return requested
        return if (requested.ordinal > AdBlockLevel.LIGHT.ordinal) AdBlockLevel.LIGHT else requested
    }

    fun allowRemoteBlocklist(canFullAdBlockVip: Boolean): Boolean = canFullAdBlockVip

    fun effectiveIntroSkipSeconds(savedSeconds: Int, canIntroVip: Boolean): Int {
        if (canIntroVip) return savedSeconds.coerceIn(15, 300)
        return LicenseConstants.FREE_INTRO_SKIP_SECONDS
    }
}
