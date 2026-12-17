# Nexora v0.6.0 - Phase 1 (Video) dan Phase 2 (Gyro EIS)

## Hasil build
APK BELUM dibangun. `./build-nexora.sh` butuh repositori Android Google yang tidak bisa diakses dari lingkungan pengembangan.

Yang sudah diperiksa di sini:
- Semua file Kotlin lolos kompilasi (Kotlin 2.0.21, android.jar API 35). Compose dan AndroidX diganti tiruan minimal, jadi error API Compose masih mungkin muncul di build asli.
- Tes JVM: aturan failover (16) serta mode video dan matematika stabilisasi (17) lulus.
- Belum ada pengujian di HP.

## File
Baru: VideoModel.kt, VideoSupport.kt, VideoRecorder.kt, CameraControls.kt, GyroStabilizer.kt, StabilizerMath.kt, VideoUi.kt
Diubah: NexoraCameraPreview.kt, NexoraApp.kt, DiagnosticsScreen.kt, CameraHealthStore.kt, AndroidManifest.xml, app/build.gradle.kts (versi)
Dependency baru: tidak ada. Izin baru: HIGH_SAMPLING_RATE_SENSORS.

## Selesai (perlu diuji di HP)
- Rekaman MediaCodec + MediaMuxer, H.264/H.265, AAC, bitrate manual, level mikrofon.
- Kombinasi resolusi/FPS difilter dari kamera DAN encoder; CONTROL_AE_TARGET_FPS_RANGE dikirim; sesi high speed untuk 90/120/240.
- FPS dan frame drop diukur dari timestamp; file dibaca ulang setelah direkam.
- ISO, shutter, fokus, preset white balance, EV, kunci AE, zoom digital.
- Gyro EIS: integrasi quaternion, sinkron timestamp, smoothing dengan lookahead, koreksi rolling shutter, warp OpenGL ES, crop 5-20%.
- Mode stabilisasi: AUTO, OFF, OIS, EIS kamera, GYRO. Yang tampil hanya yang didukung lensa.

## Belum dikerjakan
- HYBRID: menggabungkan OIS dengan gyro butuh data pergeseran lensa (jarang tersedia); tanpa itu koreksinya dobel.
- Fusi accelerometer: tidak dipakai, stabilisasi hanya butuh rotasi relatif dari gyroscope.
- Video HDR, focus tracking, tap-to-focus, white balance Kelvin, perpindahan lensa halus, pengaturan sample rate di luar yang sudah ada.
- Gyro EIS untuk kamera depan, dan untuk mode 90 FPS ke atas yang memakai sesi high speed.
- Preview hasil stabilisasi (preview menampilkan gambar asli).
- Phase 3-8.

## Cara menguji
1. Diagnostics > Uji Semua Lensa.
2. Rekam 20 detik 1080p60, cek baris "Hasil" (FPS terukur, drop).
3. Gyro EIS: rekam gerakan yang sama sambil berjalan, sekali OFF dan sekali GYRO. Uji juga menoleh pelan kiri-kanan dan atas-bawah.
4. Diagnostics > Salin Laporan, kirim hasilnya.

Tanda arah sumbu salah: video GYRO lebih goyang daripada OFF, atau bergerak seperti jeli.
