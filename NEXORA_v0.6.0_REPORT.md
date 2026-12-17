# Nexora v0.6.0 — Development Report
# Laporan Pengembangan Nexora v0.6.0

> **Language / Bahasa:** Indonesian and English.  
> Dokumen ini disajikan dalam Bahasa Indonesia dan English.

---

# 🇮🇩 Bahasa Indonesia

## 1. Ringkasan

Nexora v0.6.0 mencakup Phase 1 (Video) dan Phase 2 (Gyroscope EIS). Implementasi sudah diperiksa melalui kompilasi Kotlin dan pengujian JVM, tetapi APK belum berhasil dibangun dan aplikasi belum diuji pada perangkat fisik.

## 2. Status Build dan Pengujian

**Status APK: BELUM DIBANGUN.**

Script `./build-nexora.sh` membutuhkan akses ke repositori Android milik Google yang tidak tersedia dari lingkungan pengembangan saat pemeriksaan dilakukan.

Pemeriksaan yang telah dilakukan:
- Semua file Kotlin lolos pemeriksaan kompilasi menggunakan Kotlin 2.0.21 dan Android API 35.
- Compose dan AndroidX menggunakan stub minimal selama pemeriksaan. Karena itu, masih ada kemungkinan masalah kompatibilitas API Compose pada build Android sebenarnya.
- Tes JVM untuk aturan failover (16 tes), serta mode video dan matematika stabilisasi (17 tes), dinyatakan lulus.
- Pengujian langsung pada perangkat Android belum dilakukan.

## 3. File yang Ditambahkan dan Diubah

**File baru:**
- `VideoModel.kt`
- `VideoSupport.kt`
- `VideoRecorder.kt`
- `CameraControls.kt`
- `GyroStabilizer.kt`
- `StabilizerMath.kt`
- `VideoUi.kt`

**File yang diubah:**
- `NexoraCameraPreview.kt`
- `NexoraApp.kt`
- `DiagnosticsScreen.kt`
- `CameraHealthStore.kt`
- `AndroidManifest.xml`
- `app/build.gradle.kts` (versi)

**Dependency baru:** Tidak ada.  
**Izin baru:** `HIGH_SAMPLING_RATE_SENSORS`.

## 4. Fitur yang Sudah Diimplementasikan

Fitur-fitur berikut telah diimplementasikan, tetapi tetap memerlukan pengujian pada perangkat fisik:

### Perekaman Video
- Pipeline perekaman menggunakan MediaCodec dan MediaMuxer.
- Dukungan codec H.264 dan H.265 serta audio AAC.
- Pengaturan bitrate manual dan level mikrofon.
- Kombinasi resolusi dan FPS difilter berdasarkan kemampuan kamera dan encoder.
- Pengaturan `CONTROL_AE_TARGET_FPS_RANGE` dikirim ke sesi kamera.
- Dukungan sesi high-speed untuk 90, 120, dan 240 FPS jika perangkat mendukungnya.
- FPS aktual dan frame drop dihitung menggunakan timestamp.
- File hasil rekaman dibaca ulang setelah proses perekaman.

### Kontrol Kamera Manual
- ISO.
- Shutter speed.
- Fokus manual.
- Preset white balance.
- Exposure compensation (EV).
- AE lock.
- Digital zoom.

### Gyroscope EIS
- Integrasi orientasi menggunakan quaternion.
- Sinkronisasi timestamp sensor.
- Smoothing dengan lookahead.
- Koreksi rolling shutter.
- Image warping menggunakan OpenGL ES.
- Crop margin 5–20%.

### Mode Stabilisasi
- AUTO
- OFF
- OIS
- EIS kamera
- GYRO

Pilihan mode yang ditampilkan bergantung pada dukungan lensa/perangkat.

## 5. Belum Diimplementasikan

- **HYBRID OIS + Gyro:** Penggabungan OIS dengan gyro memerlukan data pergeseran lensa yang jarang tersedia. Tanpa data tersebut, koreksi dapat diterapkan dua kali.
- **Fusi accelerometer:** Belum digunakan. Stabilisasi saat ini mengandalkan rotasi relatif dari gyroscope.
- Video HDR.
- Focus tracking dan tap-to-focus.
- White balance Kelvin.
- Perpindahan lensa yang halus.
- Pengaturan sample rate di luar opsi yang sudah tersedia.
- Gyro EIS untuk kamera depan.
- Gyro EIS pada mode 90 FPS ke atas yang menggunakan high-speed session.
- Preview langsung dengan hasil stabilisasi; preview saat ini masih menampilkan gambar asli.
- Phase 3–8.

## 6. Prosedur Pengujian pada Perangkat

1. Buka **Diagnostics → Uji Semua Lensa**.
2. Rekam video selama 20 detik pada 1080p60, lalu periksa bagian **Hasil** untuk melihat FPS terukur dan jumlah frame drop.
3. Untuk menguji Gyro EIS, rekam gerakan yang sama sambil berjalan dalam dua kondisi: **OFF** dan **GYRO**.
4. Uji juga gerakan menoleh perlahan ke kiri-kanan dan atas-bawah.
5. Buka **Diagnostics → Salin Laporan**, lalu simpan atau kirim hasil diagnostik.

**Indikasi masalah sumbu gyro:** Video dengan mode GYRO justru lebih bergoyang daripada OFF, atau terlihat mengalami efek seperti jeli (*jello effect*).

---

# 🇬🇧 English

## 1. Overview

Nexora v0.6.0 covers Phase 1 (Video) and Phase 2 (Gyroscope EIS). The implementation has been checked through Kotlin compilation and JVM tests. However, the APK has not yet been built successfully, and the application has not been tested on a physical device.

## 2. Build and Test Status

**APK STATUS: NOT BUILT YET.**

The `./build-nexora.sh` script requires access to Google's Android repositories, which were unavailable from the development environment at the time of inspection.

Completed checks:
- All Kotlin source files passed compilation checks using Kotlin 2.0.21 and Android API 35.
- Minimal Compose and AndroidX stubs were used during these checks. Therefore, API compatibility issues may still occur in a real Android build.
- JVM tests for failover rules (16 tests), as well as video modes and stabilization mathematics (17 tests), passed.
- No on-device testing has been performed yet.

## 3. Added and Modified Files

**New files:**
- `VideoModel.kt`
- `VideoSupport.kt`
- `VideoRecorder.kt`
- `CameraControls.kt`
- `GyroStabilizer.kt`
- `StabilizerMath.kt`
- `VideoUi.kt`

**Modified files:**
- `NexoraCameraPreview.kt`
- `NexoraApp.kt`
- `DiagnosticsScreen.kt`
- `CameraHealthStore.kt`
- `AndroidManifest.xml`
- `app/build.gradle.kts` (version)

**New dependencies:** None.  
**New permission:** `HIGH_SAMPLING_RATE_SENSORS`.

## 4. Implemented Features

The following features have been implemented but still require testing on physical devices.

### Video Recording
- MediaCodec and MediaMuxer recording pipeline.
- H.264 and H.265 video codecs with AAC audio.
- Manual bitrate and microphone-level settings.
- Resolution and FPS combinations are filtered according to camera and encoder capabilities.
- `CONTROL_AE_TARGET_FPS_RANGE` is submitted to the camera session.
- High-speed sessions for 90, 120, and 240 FPS when supported by the device.
- Actual FPS and frame drops are measured using timestamps.
- Recorded files are read back after recording.

### Manual Camera Controls
- ISO.
- Shutter speed.
- Manual focus.
- White balance presets.
- Exposure compensation (EV).
- AE lock.
- Digital zoom.

### Gyroscope EIS
- Quaternion-based orientation integration.
- Sensor timestamp synchronization.
- Lookahead smoothing.
- Rolling-shutter correction.
- OpenGL ES image warping.
- A 5–20% crop margin.

### Stabilization Modes
- AUTO
- OFF
- OIS
- Camera EIS
- GYRO

Available modes depend on the capabilities reported by the camera lens/device.

## 5. Not Yet Implemented

- **HYBRID OIS + Gyro:** Combining OIS with gyro stabilization requires lens-shift data, which is rarely exposed. Without that data, correction may be applied twice.
- **Accelerometer fusion:** Not currently used. Stabilization currently relies on relative rotation from the gyroscope.
- Video HDR.
- Focus tracking and tap-to-focus.
- Kelvin white balance.
- Seamless lens switching.
- Additional sample-rate controls beyond the currently available options.
- Gyro EIS for the front camera.
- Gyro EIS at 90 FPS and above when using high-speed sessions.
- Live stabilized preview; the current preview still displays the original camera image.
- Phases 3–8.

## 6. On-Device Testing Procedure

1. Open **Diagnostics → Test All Lenses**.
2. Record a 20-second video at 1080p60, then inspect the **Result** section for measured FPS and dropped frames.
3. To test Gyro EIS, record the same walking movement twice: once with **OFF** and once with **GYRO**.
4. Also test slow left-to-right, right-to-left, up, and down head movements.
5. Open **Diagnostics → Copy Report**, then save or share the diagnostic output.

**Possible gyro-axis issue:** If GYRO footage is shakier than OFF footage, or shows a jelly-like distortion (*jello effect*), the gyro-axis mapping or stabilization correction may be incorrect.

---

*Report scope / Cakupan laporan: Nexora v0.6.0 implementation status based on the development checks described above. Features marked as implemented are not a guarantee of device-wide compatibility.*
