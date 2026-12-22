# Database Motif Bawaan (Offline)

Taruh foto motif di folder ini (`app/src/main/assets/motifs/`), lalu daftarkan
di `motifs.json` dalam folder yang sama. Format `motifs.json`:

```json
[
  { "file": "parang.jpg", "name": "Batik Parang" },
  { "file": "kawung.jpg", "name": "Batik Kawung" },
  { "file": "a1.jpg",     "name": "Kode A1" }
]
```

Aturan:
- `file` harus persis nama file foto yang ada di folder ini (case-sensitive).
- `name` adalah nama/kode yang akan muncul saat hasil Scan Motif cocok.
- Tambah motif baru tinggal tambah foto + satu baris baru di `motifs.json`,
  tidak perlu ubah kode Kotlin.
- Setelah rebuild APK, motif ini otomatis masuk ke database SETIAP HP yang
  install (baru, belum pernah buka app sebelumnya). Pengguna lama yang app-nya
  sudah pernah jalan tidak akan ter-impor ulang otomatis (supaya tidak dobel
  dengan motif yang mereka tambah/hapus sendiri) — kalau perlu dipaksa impor ke
  instalasi lama juga, hapus data aplikasi dulu (Pengaturan HP → Apps →
  SCANER AI → Hapus data), baru buka lagi.
