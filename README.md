# NEXUS WHATSAPP BOT (Standalone Single-APK)

Arsitektur WhatsApp Bot Multi-Device generasi baru **100% Standalone Single-APK** — pengguna akhir **tidak perlu menjalankan Termux**. Binary backend Go (`whatsmeow` + pure-Go `modernc.org/sqlite`) dibundel langsung di dalam APK sebagai `libnexusbackend.so` dan dijalankan otomatis oleh `BotForegroundService` pada loopback `http://127.0.0.1:8765`.

Mode **External (VPS / Docker / Termux)** tetap tersedia sebagai opsi tambahan di layar **Koneksi WA**.

## Struktur Project
- `app/` — Aplikasi Android NEXUS (13 layar Material 3, EmbeddedBackendManager, Room SQLite, Keystore AES-256-GCM, Sticker Lab native Kotlin/MediaMetadataRetriever + Animated WebP kustom tanpa batas keras 1MB/10s, Firebase AI Logic Gemini tanpa API key).
- `backend/` — Server Go `whatsmeow` yang kompatibel Android `arm64-v8a` (pure-Go `modernc.org/sqlite`, fallback DNS publik untuk sandbox Android tanpa `/etc/resolv.conf`, REST + WebSocket bridge, sinkronisasi config penuh).
- `.github/workflows/build-standalone-apk.yml` — Workflow GitHub Actions utama: cross-compile `backend/` ke `app/src/main/jniLibs/arm64-v8a/libnexusbackend.so`, build APK, verifikasi `.so` masuk APK, dan upload artifact.
- `.github/workflows/build-apk.yml` — Workflow build APK Android (tanpa `android-actions/setup-android@v3` yang gagal pada package `tools`).
- `docs/API.md` — Dokumentasi kontrak API REST & WebSocket.
- `scripts/build_apk.sh` — Script build lokal (otomatis ikut cross-compile Go bila `ANDROID_NDK_HOME` & `go` tersedia).

## Build 1 File APK via GitHub Actions
1. Push repository ini ke GitHub.
2. Buka tab **Actions** → pilih **Build Standalone Single-APK (Embedded Go Backend)**.
3. Tunggu selesai lalu download artifact APK.
4. (Opsional Release Signing) Tambahkan GitHub Secrets: `RELEASE_KEYSTORE_BASE64`, `STORE_PASSWORD`, `KEY_PASSWORD`.

## Keamanan & Kejujuran Sistem
- Tidak ada kode pairing palsu — kode pairing wajib berasal dari `PairPhone()` WhatsApp.
- Token autentikasi loopback `127.0.0.1` dibuat otomatis secara kriptografis dan dienkripsi di **Android Keystore AES-256-GCM**.
- Semua log (termasuk stdout/stderr backend Go di tab Logs → filter `BACKEND`) menyamarkan token dan nomor telepon.
- Menggunakan library WhatsApp Multi-Device tidak resmi memiliki risiko pembatasan akun. Gunakan secara bijak.
