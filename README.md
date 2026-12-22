# Scanner AI 
Aplikasi berbasis scanner yang memudahkan penggunanya untuk scan QTY (menghitung secara instan) 

## Catatan perbaikan

**Database motif hilang tiap install APK baru — SUDAH DIPERBAIKI.**
Penyebabnya: tiap kali CI (GitHub Actions) build APK, APK ditandatangani pakai
debug keystore ACAK yang beda-beda tiap kali build (karena belum ada
`keystore/debug.keystore` yang tetap). Android menganggap APK bersertifikat
beda sebagai aplikasi lain, jadi install APK baru WAJIB uninstall dulu —
dan uninstall otomatis menghapus semua data lokal (database motif, riwayat
scan, dll). Sekarang `keystore/debug.keystore` sudah di-commit ke repo dan
dipakai sebagai signing key tetap (lihat `app/build.gradle.kts`), jadi APK
baru dikenali sebagai UPDATE, bukan aplikasi baru — data lokal aman.
⚠️ Jangan hapus/ganti file `keystore/debug.keystore` kecuali memang mau semua
pengguna lama terpaksa uninstall ulang.

**Scan Motif sekarang menampilkan foto hasil scan BERDAMPINGAN dengan foto
motif di database yang paling mirip** (bukan cuma teks nama + persentase),
supaya kecocokannya bisa langsung dicek secara visual.

**Akurasi pencocokan motif ditingkatkan:**
- Foto di-crop jadi persegi dulu sebelum dianalisis (biar foto potret/landscape
  tidak membuat corak jadi "molor" ke salah satu sisi).
- dHash sekarang menggabungkan gradien horizontal DAN vertikal (sebelumnya
  cuma horizontal), jadi lebih tahan terhadap pola yang bedanya di arah baris.
- Histogram warna dibobot saturasi (warna pekat lebih berpengaruh daripada
  warna pudar/silau) dan bucket-nya diperhalus (16, dari 12).
- Database lama otomatis dihitung ulang (`MotifStore.migrateHashesIfNeeded`)
  begitu algoritma baru ini aktif, jadi motif yang sudah ada tetap bisa
  dibandingkan secara adil dengan rumus yang sama.
