# Raka Hub

Aplikasi Android keluarga: pelindung jarak mata anak (EyeGuardMini) dan walkie-talkie keluarga (PTT).

- **Unduh:** https://iqbalpas45.github.io/RAKA-HUB/
- **APK terbaru:** https://github.com/iqbalpas45/RAKA-HUB/releases/latest/download/RakaHub.apk

## Isi repo

| Folder | Isi |
|---|---|
| `app/` | Kode Android (Kotlin) |
| `ptt-server/` | Server relay PTT (Node.js) dengan kode undangan keluarga |
| `docs/` | Landing page & halaman undangan (GitHub Pages) |
| `branding/` | Logo aplikasi (`logo.png`), diubah otomatis jadi ikon launcher |
| `tools/` | Skrip build (penyusun proyek, pembuat ikon) |

Setiap perubahan di `app/`, `branding/` atau `tools/` otomatis di-build oleh GitHub Actions menjadi APK release di halaman Releases.

## Lisensi

[MIT](LICENSE)
