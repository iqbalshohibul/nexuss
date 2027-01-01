# Panduan Pairing Nomor Telepon (+62)

1. Jalankan backend Go `whatsmeow`:
   - **Termux (di HP yang sama):** jalankan `sh backend/scripts/install_termux.sh`, lalu `NEXUS_BIND_ADDR=127.0.0.1:8765 ./nexus-backend`.
   - **Docker / VPS:** jalankan `docker build -t nexus-backend ./backend` dan pasang reverse proxy HTTPS + `NEXUS_API_TOKEN`.
2. Buka aplikasi **NEXUS Bot** > tab **Koneksi WA**.
3. Masukkan nomor WhatsApp dengan kode negara (contoh `+6281234567890` atau `081234567890`).
4. Isi URL backend (`http://127.0.0.1:8765` untuk Termux lokal atau `https://...` untuk VPS).
5. Tekan **Connect & Minta Pairing Code**.
6. Buka WhatsApp di HP > **Setelan** > **Perangkat Tertaut** > **Tautkan dengan nomor telepon saja**.
7. Masukkan 8 karakter kode pairing yang tampil di aplikasi.
8. Tunggu status berubah menjadi **CONNECTED**. Sesi tersimpan di SQLite backend sehingga restart berikutnya otomatis reconnect tanpa pairing ulang.
