## 1. Kiến trúc và file lõi

KinoX Android: Kotlin/WebView (trình duyệt, sniffer), Media3/ExoPlayer (phát video), JNI/C++ (xác minh license RS256). Repo đa nền tảng; chỉ sửa Android khi nhiệm vụ không yêu cầu iOS/Windows.

Các đường dẫn dưới đây tương đối với thư mục gốc:
- `android/app/src/main/java/com/phuc/kinox/` (gọi tắt là K): `MainActivity.kt` (WebView, URL, Cài đặt, phát hiện video, nút Trình phát); `Core.kt` (Prefs, session, lịch sử, LocalDpiProxy/BypassManager); `Tabs.kt` (tab).
- K: `PlayerActivity.kt`, `TheaterOverlayView.kt`, `QaPlaybackUi.kt` (player/fullscreen); `MediaSourcePolicy.kt`, `InlineMediaDataSource.kt`, `HlsLookahead.kt` (nguồn phát, Direct-First và fallback, tối ưu tải); `PlayerGlassButton.kt`, `VideoButtonPolicy.kt` (nút kính và vòng đời).
- K/`license/`: `NativeLicenseGuard.kt`, `LicenseManager.kt`, `LicenseConstants.kt`, `DeviceIdProvider.kt`, `LicenseApiClient.kt`, `VipLicenseSheet.kt` (VIP, gate, đăng ký và đồng bộ).
- `android/app/src/main/cpp/kinox_license_jni.cpp`, `rs256_core.cpp` cùng thư mục (native license); `android/app/build.gradle.kts`, `android/app/proguard-rules.pro`, `android/tools/verify_release_privacy.py`, `.github/workflows/build-apk.yml` (Release R8, ký, kiểm tra và CI).

## 2. Phiên bản thương mại trên main

- KinoX Android **v1.3.10 (437)**, package `com.phuc.kinox`, tag `v1.3.10`; QA9 + Privacy Hardening, Release R8. [Release](https://github.com/skynowanh-star/MyVideoBrowser/releases/tag/v1.3.10).
- Commit build thương mại: `f049edae7677e045be1dc8f63b20a8ae08bfbe23`. CI Android #51969067060 PASS; kiểm tra tĩnh DEX/native và chữ ký PASS. Chưa nghiệm thu lại trên máy thật riêng cho 1.3.10.
- SHA-256 APK: `d88b97e402eefc6035481e9bb529304249c427b38be194a0d2fad4f2b6093cc8`.

## 3. Vùng cấm phá

- Không đổi lõi xác minh RS256 (JNI/native), bitmask KinoX 258048, gate VIP, đồng bộ/trạng thái thu hồi; không đổi backend hoặc làm yếu xác minh chữ ký.
- Không đổi thuật toán/định dạng `DeviceIdProvider` (16 ký tự đồng bộ 3 app); thu hồi offline đúng `exp+300` giây, không fallback 24h, không hồi sinh VIP từ cache.
- Giữ khóa ký gốc PA1 (`debug.keystore` dùng theo quy trình ký hiện tại, không phải khóa debug tự sinh). Fail-closed nếu thiếu/sai khóa; tuyệt đối không fallback, commit keystore riêng, mật khẩu, private key, token hay secret. SHA-256 chứng thư PA1: `c5d3d9d8522f57c0d9d0f2bdf983156657eb3342d47ccccca793cde448a94d4e`.
- Zero Debug Logs in Release: giữ `BuildConfig.DEBUG`, R8 `-assumenosideeffects`, cổng `verify_release_privacy.py`; không ghi phím/chuột, mật khẩu, clipboard, cookie, VIP key, dữ liệu cá nhân hay dump log. Không ghi thông tin nhạy cảm kể cả Debug; không upload APK Debug. Android/WebView có thể tự phát sinh log hệ thống ngoài phạm vi này.
- Sửa đúng phạm vi, không refactor lan; mọi thay đổi vùng lõi cần chủ dự án duyệt và nghiệm thu hồi quy.

## 4. Quy trình build CI

1. Chỉ mở Public tạm khi chủ dự án duyệt và đã kiểm tra không lộ secret/keystore, kể cả lịch sử Git; nếu không an toàn thì giữ Private. Không tự mở Public cho thay đổi tài liệu.
2. Chạy `.github/workflows/build-apk.yml` cho đúng commit đã duyệt: Release R8, PA1 fail-closed, kiểm thử và privacy gate. Không merge/phát hành bản QA chưa duyệt.
3. CI xanh: tải APK và báo cáo artifact; đối chiếu commit, `sha256sum`, `apksigner verify --print-certs` (chứng thư PA1), kết quả privacy. Nếu sai, dừng phát hành. Chỉ gắn tag/release khi chủ dự án duyệt.
4. Lưu artifact riêng, khóa repo về Private ngay sau khi tải/xuất; nếu không có quyền, báo chủ dự án khóa ngay. Thay đổi chỉ tài liệu dùng commit message có `[skip ci]`; không kích hoạt CI thủ công.
