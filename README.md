<div align="center">

<img src="app/src/main/res/drawable-nodpi/duckchess_logo.png" alt="duckchess logo" width="96" />

# duckchess — Android Live Analyzer (`v2.6`)

**Trợ lý phân tích cờ vua AI theo thời gian thực trên mọi máy Android & giả lập (BlueStacks / LDPlayer)**

![Platform](https://img.shields.io/badge/Platform-Android%207.0--15%2B-3DDC84?style=flat-square&logo=android&logoColor=white)
![Language](https://img.shields.io/badge/Kotlin-1.9%2B-7F52FF?style=flat-square&logo=kotlin&logoColor=white)
![Engine](https://img.shields.io/badge/Engine-Stockfish%2019%20NNUE-black?style=flat-square)
![Release](https://img.shields.io/badge/Version-v2.6-D9FF61?style=flat-square)

</div>

> [!NOTE]
> **Phạm vi sử dụng:** Học tập, phân tích thế cờ, luyện khai cuộc và rèn tư duy chiến thuật. Không sử dụng để gian lận trong các ván đấu trực tuyến có xếp hạng.
> - Phiên bản dành cho **Windows PC**: [duckconvitt/duckchess](https://github.com/duckconvitt/duckchess)

---

## Tải về & Cài đặt nhanh (`duckchess-live.apk`)

1. Tải trực tiếp file **[`duckchess-live.apk` (Bản mới nhất `v2.6`)](https://github.com/duckconvitt/duckchess-android/releases/latest/download/duckchess-live.apk)** hoặc xem đầy đủ tại mục **[Releases](https://github.com/duckconvitt/duckchess-android/releases)**.
2. Cài đặt lên mọi điện thoại Android (Android 7.0 – Android 15+, gói Universal siêu nhẹ `~3.0 MB` tối ưu R8 tương thích mọi kiến trúc chip `arm64`, `armv7`, `x86_64`) hoặc kéo thả trực tiếp file `.apk` vào giả lập **BlueStacks / LDPlayer** (hỗ trợ cài đè trực tiếp lên bản cũ không mất dữ liệu).
3. **3 Chế độ hoạt động & Giao diện Desktop-Style 3 Tab (`v2.6`)**:
   - **🌐 Chơi Ngay Trong App (Chess.com / Lichess — Khuyên dùng)**: Mở bàn cờ Web trực tiếp bên trong **duckchess** (bảo mật 100% HTTPS, hỗ trợ đăng nhập Google OAuth qua Chrome Custom Tabs không bị nhảy sang app Chess.com ngoài, tích hợp nút **📷 Chụp ảnh bàn cờ sạch** và **🎥 Quay video bàn cờ sạch MP4** không dính bất kỳ giao diện tool nào).
   - **▶ Bật Khung Nổi Ngoài App**: Dùng đè lên trình duyệt hoặc ứng dụng cờ ngoài (mở khóa hoàn toàn cảm ứng xuyên thấu trên Android 12–15+).
   - **📡 Chế Độ Livestream Ẩn Tool (Android 14+)**: Chế độ Single-App MediaProjection trên Android 14+ giúp phát trực tiếp chỉ riêng cửa sổ cờ mà không lộ khung nổi/mũi tên gợi ý trên luồng stream.
   - **🖼 Tab Chơi Từ Ảnh & 📚 Tab Học Chiến Thuật**: Quét thế cờ từ ảnh chụp màn hình để đấu tiếp với AI hoặc luyện kho bài tập chiến thuật + âm thanh cờ trực tiếp trong app.
4. **Mẹo để nhận diện mượt 100%**: Ưu tiên để **bàn cờ & quân cờ mặc định** và đóng gọn bảng cài đặt `⚙` để không che bàn cờ.

---

## Điểm mới & Tính năng nổi bật (`v2.6`)

| Nhóm tính năng | Chi tiết |
| :--- | :--- |
| **1. Nâng Cấp Động Cơ Stockfish 19 NNUE (`~3450 ELO`) & 3 Tốc Độ Đi Cờ** | • Tích hợp **Stockfish 19 NNUE (`nn-61e7af4bb97d`)** chạy độc lập trong sandbox 0-mạng tốc độ cao.<br>• 3 chế độ tốc độ trực quan: **⚡ Nhanh** (Siêu chớp / Bullet), **Bình thường** (Cờ chớp / Blitz), **Chậm** (Tính sâu chuẩn Đại kiện tướng / Cờ tiêu chuẩn) cùng thanh kéo **Mức ELO (`800 → 3200 · Tối đa`)**. |
| **2. Giao Diện Desktop-Style 3 Tab (`Trực tiếp` · `Chơi từ ảnh` · `Học`)** | • Thiết kế lại đồng bộ chuẩn giao diện PC Dark-Moss hiện đại.<br>• Thêm tab **Chơi từ ảnh** (nhận diện thế cờ từ ảnh & đánh tiếp với máy) và tab **Học** (luyện đố chiến thuật phân theo chủ đề kèm âm thanh nước đi). |
| **3. Chụp Ảnh Sạch · Quay Video Sạch · Livestream Ẩn Tool (`Android 14+`)** | • **📷 Chụp ảnh sạch (Miễn phí)**: Lưu ảnh PNG bàn cờ sắc nét vào thư viện mà không dính khung nổi hay mũi tên.<br>• **🎥 Quay video sạch (`VIP Video`)**: Xuất video MP4 100% chỉ gồm bàn cờ đang chơi.<br>• **📡 Chế độ Livestream Ẩn Tool (`VIP Livestream`, Android 14+)**: Ẩn hoàn toàn cửa sổ/khung nổi khỏi trình phát trực tiếp một ứng dụng trên Android 14+. |
| **4. Gia Cố Bảo Mật Toàn Diện (`v2.6` Audited)** | • Đăng nhập Google OAuth an toàn qua Custom Tabs (chống văng sang app Chess.com cài ngoài), khóa cứng `HTTPS` + `network_security_config.xml`, cô lập Stockfish 19 NNUE bằng CSP `default-src 'none'`, chống sửa giờ thiết bị bằng monotonic lease, mã hóa R8 + chữ ký **APK Signature `v2 + v3`**. |
| **5. Thanh Nổi Gọn Nhẹ & 45+ Khai Cuộc (`⚙`)** | • Hiển thị **Mũi tên gợi ý** (`!!` Thiên tài, `★` Tốt nhất, `✓` Khá, Premove) và thanh **Adaptive Eval Bar**.<br>• Tích hợp **45+ Khai cuộc Trắng / Đen** (**Alien Gambit**, **London System**, **Queen's Gambit**, **Sicilian Najdorf/Dragon**, **Stafford**...). |

---

## Tự build từ mã nguồn

Yêu cầu: **JDK 17–21** và **Android SDK (`compileSdk 35`)**.

```bash
# Chạy toàn bộ bộ kiểm thử JUnit (Vision, Stockfish, Tactics, Snapshot Play, Ghost Media, VIP Lease & Security Hardening)
./gradlew testDebugUnitTest

# Đóng gói APK Release Universal (~3.0 MB R8, ký v2+v3, tương thích mọi dòng máy Android 7.0 – 15+)
./gradlew assembleRelease
```
