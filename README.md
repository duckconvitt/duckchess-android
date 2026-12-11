<div align="center">

<img src="app/src/main/res/drawable-nodpi/duckchess_logo.png" alt="duckchess logo" width="96" />

# duckchess — Android Live Analyzer (`v2.2`)

**Trợ lý phân tích cờ vua trực tiếp theo thời gian thực trên mọi máy Android & giả lập (BlueStacks / LDPlayer)**

![Platform](https://img.shields.io/badge/Platform-Android%207.0--15%2B-3DDC84?style=flat-square&logo=android&logoColor=white)
![Language](https://img.shields.io/badge/Kotlin-1.9%2B-7F52FF?style=flat-square&logo=kotlin&logoColor=white)
![Engine](https://img.shields.io/badge/Engine-Stockfish%20WASM%20Universal-black?style=flat-square)
![Release](https://img.shields.io/badge/Version-v2.2-D9FF61?style=flat-square)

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

## Tính năng nổi bật (`v2.2`)

| Nhóm tính năng | Chi tiết |
| :--- | :--- |
| **1. Web Cờ Trực Tiếp Trong App (`v2.2`)** | • Mở nhanh **Chess.com**, **Lichess** hoặc link web cờ bất kỳ ngay trong `duckchess` (lưu sẵn phiên đăng nhập), vượt 100% rào cản màn hình đen `FLAG_SECURE` trên Android 14/15.<br>• Chế độ Khung nổi tự động phát hiện khung hình đen và mặc định chọn chia sẻ **Toàn bộ màn hình** trên Android 14+. |
| **2. 100% Tự động (Zero-Setup)** | • Tự động định vị bàn cờ 8×8 trên màn hình dọc (Portrait) và tự nhận chiều quân **Trắng / Đen**.<br>• Tự nhận ván mới và tự bám lại vị trí bàn cờ khi cuộn trang mà không làm mất mũi tên gợi ý. |
| **3. Multi-Theme Vision & Đồng bộ giữa ván** | • Tích hợp sẵn ngân hàng nhận diện đa giao diện bàn cờ (**Chess.com, Lichess, Checkmate!...**) kèm khả năng tự học giao diện mới.<br>• Hỗ trợ vào giữa ván cờ và bấm **`↻`** đồng bộ ngay lập tức mà không cần đánh lại từ nước 1. |
| **4. Chống nhiễu Premove & Kéo/Giữ quân** | • Bộ theo dõi trạng thái cờ hợp lệ `GameStateTracker` phân biệt chính xác trạng thái đang nhấc/kéo quân hoặc đặt sẵn **Premove**, tự bắt kịp chuỗi `1–4 plies` liên hoàn. |
| **5. Thanh nổi gọn nhẹ & Khai cuộc trực tiếp (`⚙`)** | • Hiển thị trực tiếp **Mũi tên gợi ý** (`!!` Thiên tài, `★` Tốt nhất, `✓` Khá, Premove) và thanh **Adaptive Eval Bar** đè chuẩn xác lên bàn cờ.<br>• Bấm **`⚙`** ngay trên thanh nổi để kéo **Realtime ELO** (`1320 → Tối đa`) và chọn nhanh **45+ Khai cuộc Trắng / Đen**.<br>• **Alien Gambit (`⚠ Alien Gambit — Bắt Buộc Thí Mã`)**: Chỉ dẫn chuẩn 1 mũi tên duy nhất theo trọn bộ giáo án Witty_Alien & GothamChess kết hợp engine ép thí Mã động (`Ng5 → Nxf7!!` / `Ne6!!` / `Rxe6!!`).<br>• Bấm **`−`** để thu gọn hoàn toàn về biểu tượng huy hiệu **logo `duckchess` nổi** (kéo thả tự do, chạm nhẹ để mở lại). |

---

## Tự build từ mã nguồn

Yêu cầu: **JDK 17–21** và **Android SDK (`compileSdk 35`)**.

```bash
# Chạy toàn bộ 21 bộ kiểm thử JUnit (Vision, Premove, Mid-game Sync & Alien Gambit)
./gradlew testDebugUnitTest

# Đóng gói APK Release Universal (~3.5 MB, tương thích mọi dòng máy Android 7.0 – 15+)
./gradlew assembleRelease
```
