# Panduan Troubleshooting

- **Backend belum dapat dijangkau:** Pastikan proses `nexus-backend` berjalan di port `8765`. Untuk VPS remote, gunakan HTTPS (HTTP cleartext hanya diizinkan ke `127.0.0.1`, `localhost`, dan `10.0.2.2`).
- **Pairing code kedaluwarsa:** Tekan **Disconnect**, tunggu 3 detik, lalu tekan **Connect & Minta Pairing Code** lagi untuk kode baru.
- **Status AI gagal / API key belum diatur:** Buka menu **AI Assistant** > masukkan Gemini API Key atau API Key OpenAI-compatible. Kunci disimpan terenkripsi di Android Keystore.
- **Video terlalu besar (> 1 MB):** Kurangi slider **Potong Durasi Video Maksimal** di menu **Sticker Engine** (misalnya 5–6 detik). Adaptive FPS Controller akan otomatis menurunkan FPS -> resolusi -> kualitas secara bertahap.
- **Tindakan grup ditolak:** Pastikan bot dan pengirim command sama-sama berstatus **Admin Grup**.
