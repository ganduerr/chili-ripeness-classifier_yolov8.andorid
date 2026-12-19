# Project Rules: Android Kotlin & LiteRT (TFLite) Object Detection

## 1. Identitas & Struktur Proyek
- **Bahasa Pemrograman:** Kotlin (100% Kotlin, hindari menghasilkan file Java baru kecuali diminta).
- **Namespace / Package Utama:** `skripsi` (JANGAN pernah mengubah `namespace`, `applicationId`, atau struktur direktori paket utama tanpa izin eksplisit).
- **Build System:** Gradle (Kotlin DSL `.kts` / Groovy sesuai file eksisting).
- **Minimum & Target SDK:** Pertahankan `minSdk`, `targetSdk`, dan `compileSdk` yang sudah tertulis di `app/build.gradle(.kts)`.

## 2. Aturan Ketat File Konfigurasi Gradle (CRITICAL)
- **DILARANG** mengubah versi Android Gradle Plugin (AGP), versi Kotlin, atau `gradle-wrapper.properties`.
- **DILARANG** menambah, menghapus, atau meng-upgrade versi dependensi di `build.gradle(.kts)` atau `libs.versions.toml` kecuali diminta secara spesifik oleh pengguna.
- Jika memang perlu menambah dependensi baru, gunakan versi yang stabil dan kompatibel dengan SDK yang terpasang, serta beri tahu pengguna di akhir respons bahwa **Gradle Sync** diperlukan.
- **JANGAN** menjalankan perintah `./gradlew build` atau `./gradlew assembleDebug` di terminal secara otomatis kecuali diminta, karena proses build dan deploy dikerjakan melalui Android Studio.

## 3. Aturan Kode Kotlin & Arsitektur
- **Minimal Diff (Perubahan Terfokus):** Edit HANYA bagian kode yang relevan dengan permintaan. Jangan melakukan *refactoring* massal pada file yang tidak berkaitan atau menghapus komentar/fungsi yang sudah ada.
- **Null Safety:** Gunakan prinsip *null-safety* Kotlin yang aman (`?.`, `?:`). Hindari penggunaan operator `!!` (*not-null assertion*) yang berisiko menyebabkan `NullPointerException` saat runtime.
- **ViewBinding / UI:** Pertahankan metode pengikatan UI yang sudah dipakai proyek (ViewBinding atau Jetpack Compose). Jangan mencampuradukkan keduanya dalam satu layar tanpa alasan jelas.

## 4. Aturan Khusus Pipeline Kamera & TFLite / LiteRT
- **Performa Real-Time (Zero-Allocation di Loop Frame):**
  - Pada fungsi pemrosesan kamera (*CameraX Analyzer*) dan inferensi TFLite, **DILARANG** membuat objek baru secara berulang di dalam loop per-frame atau per-piksel (seperti `ByteBuffer.allocateDirect`, `IntArray`, atau `Bitmap` baru di setiap frame). Gunakan kembali (*reuse*) buffer dan array yang sudah dialokasikan di tingkat kelas (*class-level*).
  - Hindari penggunaan `bitmap.getPixel(x, y)` di dalam nested loop; gunakan `bitmap.getPixels(...)` secara bulk.
- **Konfigurasi Interpreter:**
  - Untuk model kuantisasi **INT8 (`quantize=8` atau `w8a16`)**, gunakan CPU Multi-Thread (`setNumThreads(4)`) dan `setUseXNNPACK(true)`. **JANGAN** memasang `GpuDelegate` pada model INT8.
  - Untuk model **FP16 / FP32**, gunakan `GpuDelegate` hanya jika didukung perangkat (`CompatibilityList`), dengan fallback ke CPU 4 threads + XNNPACK.
  - Selalu tutup resource (`interpreter.close()`, `gpuDelegate?.close()`) pada lifecycle `onDestroy()` atau metode pembersihan kelas.
- **Tensor Input/Output:** Pertahankan bentuk tensor input `[1, 640, 640, 3]` (atau ukuran `imgsz` model aktif) dan struktur parsing output deteksi multi-objek sesuai kelas yang terdaftar (`Cacat`, `Matang`, `Mentah`, `Setengah Matang`).

## 5. Aturan Fitur Aplikasi Eksisting
- Jangan menghapus atau memutus alur navigasi ke fitur yang sudah ada (seperti kamera deteksi real-time, galeri, riwayat deteksi, dan export laporan PDF).
- Setiap perubahan kode harus disertai ringkasan singkat: file mana saja yang diubah dan apakah perlu menekan **Sync Gradle** di Android Studio atau bisa langsung **Run**.