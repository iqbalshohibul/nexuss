# NEXUS Baileys Backend (Node.js)

Implementasi backend eksternal **NEXUS WhatsApp Bot** menggunakan **Node.js (>= 22.5)** dan **`@whiskeysockets/baileys`** standar, dengan kontrak HTTP + WebSocket yang sama persis seperti backend Go (`backend/internal/api/server.go`).

Backend ini menggunakan identitas perangkat browser companion standar (`Safari macOS`, `Chrome Ubuntu`, atau `Desktop Windows`) serta `node:sqlite` bawaan Node.js 22 tanpa memerlukan kompilasi native addon.

## Fitur Utama

- **Kompatibel penuh dengan mode External Backend aplikasi Android NEXUS** (`/health`, `/api/v1/pair`, `/api/v1/reconnect`, `/api/v1/disconnect`, `/api/v1/logout`, `/api/v1/send/*`, `/api/v1/react`, `/api/v1/group/action`, `/api/v1/config`, `/api/v1/events` WebSocket).
- **Peek & Media Cache**: `/api/v1/peek/status`, `/api/v1/peek/messages`, `/api/v1/media/{id}`, `/api/v1/viewonce/media/{id}`, `/api/v1/viewonce/latest` dengan validasi path aman (`safeCachePath`) dan batas ukuran cache otomatis.
- **Anti-Edit Multi-Revisi**: Menyimpan riwayat perubahan pesan secara atomik (`message_revisions` dengan deduplikasi) beserta endpoint `/api/v1/peek/revisions/{messageId}` dan `/api/v1/edits/recent`.
- **Anti-Delete**: Mencatat pesan terhapus dan mengirim notifikasi ke target sesuai konfigurasi.
- **Watcher Quoted Media Pasif**: Menyimpan media yang dikutip saat tersedia di server WhatsApp (melewati DM ke diri sendiri agar balasan pemilik tetap berjalan di chat/grup).
- **Laporan ViewOnce Jujur**: Jika server WhatsApp mengirim stub `view_once_unavailable`, backend mencatat dan memberi tahu secara jujur bahwa media tidak tersedia untuk perangkat tertaut ini.
- **Resolusi LID → PN** otomatis dari metadata kunci pesan dan daftar kontak.

## Arsitektur: Kenapa Backend Go Tetap Ada?

- **Mode Embedded Single-APK** (`libnexusbackend.so` di dalam APK Android) tetap memakai backend Go (`backend/`) karena runtime Node.js/Baileys tidak dapat dikompilasi menjadi shared library CGO yang ringan.
- **Mode External Backend** (Termux / VPS / PC / Docker) dapat memakai `/backend-baileys/` ini langsung dan dihubungkan dari pengaturan **External Backend** di aplikasi Android NEXUS.

## Cara Menjalankan

### 1. Lokal / Termux / VPS

Pastikan Node.js >= 22.5 terpasang (`node -v`).

```bash
cd backend-baileys
cp .env.example .env
# Edit AUTH_TOKEN di .env dengan string acak yang kuat
npm install
AUTH_TOKEN="token-acak-anda" NEXUS_BIND_ADDR="0.0.0.0:8765" npm start
```

### 2. Docker

```bash
cd backend-baileys
docker build -t nexus-baileys .
docker run -d --name nexus-baileys \
  -p 8765:8765 \
  -e AUTH_TOKEN="token-acak-anda" \
  -v nexus_data:/data \
  nexus-baileys
```

### 3. Hubungkan dari Aplikasi Android NEXUS

1. Buka aplikasi **NEXUS** di Android.
2. Pilih mode **External Backend**.
3. Masukkan URL backend (misal `http://127.0.0.1:8765` untuk Termux di HP yang sama, atau `http://<IP-VPS>:8765`).
4. Masukkan `AUTH_TOKEN` yang sama, lalu lanjutkan pairing nomor telepon.

## Pengujian

```bash
npm run check
npm test
```
