<div align="center">

<img src="app/src/main/res/drawable-nodpi/duckchess_logo.png" alt="duckchess logo" width="96" />

# duckchess — Android Live Analyzer (`v3.0`)

**Trợ lý phân tích cờ vua trực tiếp theo thời gian thực trên mọi máy Android & giả lập (BlueStacks / LDPlayer)**

![Platform](https://img.shields.io/badge/Platform-Android%207.0--15%2B-3DDC84?style=flat-square&logo=android&logoColor=white)
![Language](https://img.shields.io/badge/Kotlin-2.0%2B-7F52FF?style=flat-square&logo=kotlin&logoColor=white)
![Engine](https://img.shields.io/badge/Engine-Stockfish%20WASM%20Universal-black?style=flat-square)
![Release](https://img.shields.io/badge/Version-v3.0-D9FF61?style=flat-square)

</div>

> [!NOTE]
> **Phạm vi sử dụng:** Học tập, phân tích thế cờ, luyện khai cuộc và rèn tư duy chiến thuật. Không sử dụng để gian lận trong các ván đấu trực tuyến có xếp hạng.
> - Phiên bản dành cho **Windows PC**: [duckconvitt/duckchess](https://github.com/duckconvitt/duckchess)

---

## Tải về & Cài đặt nhanh (`duckchess-live.apk`)

1. Tải trực tiếp file **[`duckchess-live.apk` (Bản mới nhất `v2.2`)](https://github.com/duckconvitt/duckchess-android/releases/latest/download/duckchess-live.apk)** hoặc xem đầy đủ tại mục **[Releases](https://github.com/duckconvitt/duckchess-android/releases)**.
2. Cài đặt lên mọi điện thoại Android (Android 7.0 – Android 15+, gói Universal siêu nhẹ `~3.8 MB` tương thích mọi kiến trúc chip `arm64`, `armv7`, `x86_64`) hoặc kéo thả trực tiếp file `.apk` vào giả lập **BlueStacks / LDPlayer**.
3. **2 Chế độ hoạt động linh hoạt (`v2.2`)**:
   - **🌐 Chơi Ngay Trong App (Chess.com / Lichess — Khuyên dùng)**: Mở bàn cờ Web trực tiếp ngay bên trong **duckchess** — **không cần cấp quyền quay màn hình**, **không bao giờ bị lỗi màn hình đen (`FLAG_SECURE`)** như khi dùng app Chess.com cài ngoài!
   - **▶ Khung Nổi Ngoài App**: Dùng đè lên trình duyệt **Chrome** hoặc các ứng dụng cờ không chặn quay màn hình. Khi app ngoài chặn quay màn hình (màn hình đen), thanh nổi tự động cảnh báo và có nút **`🌐 Mở Web Cờ`** chuyển ngay chỉ với 1 chạm.
4. **Mẹo để nhận diện mượt 100%**: Ưu tiên để **bàn cờ & quân cờ mặc định** và đóng gọn bảng cài đặt `⚙` để không che bàn cờ.

---

## Tính năng nổi bật (`v3.0`)

| Nhóm tính năng | Chi tiết |
| :--- | :--- |
| **1. Web Cờ Trực Tiếp Trong App & Android 15** | • Mở nhanh **Chess.com**, **Lichess** hoặc link web cờ bất kỳ ngay trong `duckchess` (lưu sẵn phiên đăng nhập), hỗ trợ `targetSdk 35` (Android 15) với safe-area insets.<br>• Chế độ Khung nổi tự động phát hiện khung hình đen (`FLAG_SECURE`) và có nút chuyển nhanh **`🌐 Mở Web Cờ`**. |
| **2. Multi-PV, Đáp Trả & Cache Engine** | • Hiển thị nhiều biến gợi ý **Multi-PV** kèm đánh giá & chuỗi nước tiếp theo (SAN PV), bộ nhớ đệm LRU giúp tua lại lịch sử tức thì.<br>• Tùy chọn vẽ **mũi tên đáp trả dự kiến (`PV[1]`)** bằng nét đứt ngay trên bàn cờ. |
| **3. Lịch Sử Nước Đi, FEN / PGN & Blunder Alert** | • Ghi lại toàn bộ lịch sử nước đi, chấm điểm từng nước (`!!`, `★`, `?!`, `?`, `??`), tính **độ chính xác (%)** cho Trắng/Đen và cảnh báo **Blunder / Sai lầm** theo thời gian thực.<br>• Hỗ trợ **Copy FEN**, **Nhập FEN/PGN** để phân tích ngoại tuyến, và **Xuất/Chia sẻ PGN** kèm đánh giá.<br>• Thanh tua nước đi `\|◀ ◀ ▶ Live ▶\|` ngay trên màn hình chính. |
| **4. Vision Tối Ưu & Kiến Trúc Thống Nhất** | • Xác thực nhanh vùng bàn cờ đã biết (`verifyCachedRegion`) và trích xuất pixel hàng loạt giảm GC.<br>• Hợp nhất pipeline nhận diện + engine qua `LiveChessSession`, chống nhiễu Premove & kéo/giữ quân chính xác. |
| **5. Thanh nổi gọn nhẹ & Khai cuộc trực tiếp (`⚙`)** | • Hiển thị trực tiếp **Mũi tên gợi ý** (`!!` Thiên tài, `★` Tốt nhất, `✓` Khá, Premove) và **Adaptive Eval Bar**.<br>• Bấm **`⚙`** ngay trên thanh nổi để chỉnh **Realtime ELO**, chọn **45+ Khai cuộc Trắng / Đen**, và bấm nhanh **`📋 Copy FEN`** / **`📜 Copy PGN`**. |

---

## Tự build từ mã nguồn

Yêu cầu: **JDK 17–21** và **Android SDK (`compileSdk 35`, `targetSdk 35`)**.

```bash
# Chạy toàn bộ kiểm thử JUnit (ChessPosition, OpeningBook, PgnCodec, MoveQuality, Vision)
./gradlew testDebugUnitTest

# Đóng gói APK Release Universal (~3.5 MB, tương thích mọi dòng máy Android 7.0 – 15+)
./gradlew assembleRelease
```
