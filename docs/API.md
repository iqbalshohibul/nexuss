# Dokumentasi API Embedded & Companion Backend (`backend/`)

Semua endpoint `/api/v1/*` mendukung header autentikasi (otomatis di-generate dan dienkripsi Android Keystore saat mode Embedded):
```
Authorization: Bearer <AUTH_TOKEN>
```

## Environment Variables
- `PORT` — Port loopback server (default: `8765`).
- `NEXUS_BIND_ADDR` — Alamat bind (default: `127.0.0.1:<PORT>`).
- `DB_PATH` (fallback `NEXUS_SESSION_DB`) — Path database SQLite sesi WhatsApp (embedded: `<filesDir>/nexus_wa.db`).
- `TEMP_DIR` — Direktori sementara media (embedded: `<cacheDir>/nexus_media_tmp`).
- `AUTH_TOKEN` (fallback `NEXUS_API_TOKEN`) — Bearer token autentikasi API.
- `FFMPEG_PATH` — Path opsional binary `ffmpeg` eksternal (tidak ada asumsi Termux).
- `GOMEMLIMIT` / `GOGC` / `GOMAXPROCS` — Penyetelan otomatis batas memori & CPU Go runtime sesuai RAM perangkat (default: `GOMEMLIMIT=256MiB`, `GOGC=60`).

## REST & WebSocket Endpoints
- `GET /health` — Status server, koneksi WhatsApp, `jid`, `selfJid` (non-AD), ketersediaan FFmpeg, dan ringkasan `config`.
- `POST /api/v1/pair` — Body `{ "phone": "6281234567890" }`. Menghubungkan socket dan memanggil `whatsmeow.PairPhone`.
- `POST /api/v1/reconnect` — Menyambung ulang session SQLite yang sudah ada.
- `POST /api/v1/disconnect` — Memutus koneksi socket secara aman.
- `POST /api/v1/send/text` — Body `{ "chatJid": "...|self", "text": "...", "quotedId": "..." }`.
- `POST /api/v1/send/sticker` — Body `{ "chatJid": "...|self", "webpBase64": "...", "isAnimated": false, "quotedId": "...", "audioBase64": "...", "audioMimeType": "audio/ogg; codecs=opus", "audioSeconds": 5, "emoji": "🔊" }`. Mengupload WebP (serta audio Ogg/Opus opsional sebagai Sound Sticker native WhatsApp field `134/1/26`) ke CDN WhatsApp dan mengirim ke chat tujuan.
- `POST /api/v1/send/media` — Body `{ "chatJid": "...|self", "mimeType": "image/jpeg|video/mp4|audio/ogg|...", "base64": "...", "caption": "...", "fileName": "...", "quotedId": "...", "isPtt": true }`.
- `POST /api/v1/react` — Body `{ "chatJid": "...", "senderJid": "...", "messageId": "...", "emoji": "⏳|✅|❌", "typing": true }`. Mengirim reaksi status proses di bawah perintah WA dan indikator *typing*.
- `GET /api/v1/media/{id}` — Mengambil file media sementara dari cache backend (`wa_cache` + indeks SQLite persisten `nexus_ad_cache.db`, retensi 24 jam / 1500 pesan / soft cap 160 MB) untuk pemrosesan `.sticker`, `.toimg`, dan pemulihan anti-delete jangka panjang.
- `POST /api/v1/group/action` — Body `{ "action": "kick|add|promote|demote|open|close|setname|setdesc", "groupJid": "...", "targets": [], "value": "" }`.
- `GET /api/v1/config` — Membaca konfigurasi bot aktif pada backend Go.
- `POST /api/v1/config` — Sinkronisasi penuh konfigurasi:
  - `botEnabled`, `prefix`, `allowSelfChatCommands`
  - `antiDeleteEnabled`, `antiDeletePrivate`, `antiDeleteGroup`, `antiDeleteSaveMedia`, `antiDeleteTargetJid`
  - `viewOnceEnabled`, `autoPeekViewOnce`, `viewOnceNotify`, `viewOnceSaveMedia`, `viewOnceMaxSizeMb`, `viewOnceTargetJid`
  - `stickerEnabled`, `autoSticker`, `downloaderEnabled`, `groupEnabled`, `aiEnabled`
  - `stickerMaxDurationSec`, `stickerTargetKb`, `stickerMaxKb`, `stickerMaxFps`, `stickerWebpQuality`, `stickerIncludeAudioOpus`
- `POST /api/v1/downloader/fetch` — Placeholder status `501` jujur untuk provider eksternal berizin (unduhan URL langsung berjalan native di Android).
- `WS /api/v1/events` — Stream JSON real-time event (`pair_success`, `connected`, `disconnected`, `pairing`, `message`, `revoke`, `view_once`) lengkap dengan `sourceLabel` (`Status WA (Story)` / `Grup (<Nama>)` / `Chat Pribadi`), `isStatus`, `originalTimestamp`, `mediaId`, `mimeType`, `quotedMediaId`, `quotedMessageType`, `alreadyForwarded`, dan `selfJid`.
