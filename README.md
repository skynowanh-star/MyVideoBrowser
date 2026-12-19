# MyVideoBrowser

Trình duyệt iOS (Swift + UIKit, iOS 16+) với lớp phủ trình phát video native
kiểu Cốc Cốc: khi web đang phát video, nút nổi **“Trình phát riêng”** xuất
hiện; bấm vào để video phủ kín màn hình kèm điều khiển native (play/pause,
thanh thời lượng, tốc độ 1x–2x, khóa cảm ứng, vuốt chỉnh sáng/âm lượng,
chạm đúp hoặc vuốt ngang để tua).

Dự án dùng [XcodeGen](https://github.com/yonaskolb/XcodeGen): file
`project.yml` ở thư mục gốc sinh ra `MyVideoBrowser.xcodeproj` và
`Info.plist` (background audio, ATS mở mọi nguồn, xoay ngang/dọc). Không có
file `.xcodeproj` viết tay trong repo.

## Tính năng MVP v1

- Thanh địa chỉ: nhập link hoặc từ khóa (không phải link thì tìm Google).
- Nút Back / Forward / Reload / Home, thanh tiến trình tải trang.
- `WKWebView` phát inline, không bắt chạm mới phát; `AVAudioSession`
  category `.playback`.
- JavaScript chèn mọi frame: giả lập trang luôn “visible”, chặn
  `visibilitychange`, ép `playsinline`, báo trạng thái video về Swift qua
  `videoBridge`, điều khiển qua `window.__playerControl`
  (`togglePlay`, `seekBy`, `seekTo`, `setRate`, `enterTheaterMode`).
- Lớp phủ native: vuốt dọc trái chỉnh độ sáng, vuốt dọc phải chỉnh âm
  lượng hệ thống (không hiện popup), vuốt ngang/chạm đúp tua ±10 giây,
  thanh điều khiển tự ẩn sau 3 giây, khóa cảm ứng.

## Build trên macOS (có Xcode)

```bash
brew install xcodegen
xcodegen generate
open MyVideoBrowser.xcodeproj
```

Hoặc build unsigned IPA bằng dòng lệnh:

```bash
xcodegen generate
xcodebuild \
  -project MyVideoBrowser.xcodeproj \
  -scheme MyVideoBrowser \
  -configuration Release \
  -sdk iphoneos \
  -derivedDataPath build \
  CODE_SIGNING_ALLOWED=NO \
  CODE_SIGNING_REQUIRED=NO

mkdir -p Payload
cp -R build/Build/Products/Release-iphoneos/MyVideoBrowser.app Payload/
zip -r MyBrowser.ipa Payload
```

## Build bằng GitHub Actions (không cần Mac)

1. Đẩy thư mục dự án này lên một repo GitHub (nhánh `main`).
2. Vào tab **Actions** → workflow **Build unsigned IPA** → **Run workflow**
   (workflow cũng tự chạy khi push lên `main`).
3. Chạy xong, tải artifact **MyBrowser-ipa** ở cuối trang run, bên trong là
   `MyBrowser.ipa`.

## Lưu ý quan trọng

- `MyBrowser.ipa` là IPA **chưa ký** (unsigned). Muốn cài lên iPhone thật
  phải ký/sideload bằng chứng chỉ của bạn (ví dụ AltStore, SideStore,
  Sideloadly hoặc tài khoản Apple Developer) — không cài trực tiếp được.
- Phát video khi khóa màn hình/chạy nền **không đảm bảo 100% với mọi web**:
  iOS có thể suspend `WKWebView`, và một số trang (như YouTube) vẫn có thể
  tự dừng phát. JS giả lập visibility + background audio session chỉ tăng
  khả năng phát tiếp, không phải cam kết.
- `NSAllowsArbitraryLoads` được bật để tải mọi nguồn web/video; cân nhắc
  thu hẹp lại nếu đưa app lên App Store.
