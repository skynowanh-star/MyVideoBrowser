# KinoX Android (Kotlin)

Android port of KinoX iOS v3.3.2: glassmorphism browser, ad/pop-up blocking,
Speed Dial home, watch history with one-tap resume, Media3 ExoPlayer +
Theater mode, intro skip, dark/light/system themes, address bar top/bottom,
two-layer bypass (local DPI proxy with DoH + ClientHello split, free proxy
hunter, manual proxy) via AndroidX WebKit ProxyController — no VPN and no
runtime permissions (only INTERNET / ACCESS_NETWORK_STATE / WAKE_LOCK).

Build: GitHub Actions `Build Android APK` produces `KinoX-Android.apk`
(debug-signed, installable directly). Locally: `cd android && gradle wrapper
--gradle-version 8.7 && ./gradlew assembleDebug` (JDK 17, SDK 34).
