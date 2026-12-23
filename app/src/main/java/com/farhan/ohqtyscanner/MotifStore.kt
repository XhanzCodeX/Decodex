package com.farhan.ohqtyscanner

import android.content.Context
import android.graphics.Bitmap
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Database motif: tersimpan LOKAL di HP (tetap bisa dipakai offline/tanpa internet
 * untuk pencocokan), DAN disinkronkan ke server Supabase supaya motif yang
 * ditambah di satu HP otomatis muncul juga di HP lain yang pakai app ini.
 *
 * Pencocokan motif memakai 2 sinyal digabung (bukan cuma 1) biar lebih tahan
 * beda sudut/pencahayaan — tetap murni matematika, tanpa panggil AI apa pun:
 *  1) dHash (pola terang-gelap / tekstur gambar)
 *  2) Histogram warna (sebaran warna/corak)
 */
data class MotifEntry(
    val id: String,
    val name: String,
    val hash: String,
    val colorSig: String,
    val photoFile: String,
    val addedAt: Long
)

object MotifStore {
    private const val PREFS = "motif_store"
    private const val KEY_INDEX = "index_json"
    private const val KEY_SEEDED = "seeded_v1"
    // Versi algoritma pencocokan. Naikkan angka ini setiap kali dHash/colorSignature
    // diubah — saat versi di HP beda dari ini, SEMUA entri di database lokal otomatis
    // di-hitung ulang dari foto aslinya (lihat migrateHashesIfNeeded), supaya motif lama
    // & baru tetap bisa dibandingkan secara adil dengan rumus yang sama persis.
    // v4: ditambah koreksi white balance (gray-world) sebelum dHash/colorSignature
    // dihitung, supaya 2 foto motif yang sama tapi beda warna lampu (kuning/putih/dsb)
    // tidak lagi dianggap beda motif — lihat whiteBalanceCorrect().
    // v5: ditambah auto-contrast + angkat shadow berbasis persentil SEBELUM foto
    // diperkecil ke grid, supaya foto KURANG CAHAYA (detail kepepet di area gelap)
    // dan foto yang ada titik SILAU/pantulan cahaya tetap bisa kebaca teksturnya —
    // lihat autoContrastAndLiftShadows().
    // v6: BUG FIX UTAMA akurasi (penyebab 2 foto objek yang SAMA PERSIS cuma kebaca
    // "59% mirip"): sebelumnya hash cuma dihitung dari SATU level crop (FOCUS_FRACTION
    // tetap 0.70). Kalau foto kedua diambil dari jarak/zoom yang sedikit beda dari foto
    // pertama (sangat umum — orang jarang motret persis sama jarak 2x), maka bagian yang
    // "ketangkep" di grid 12x12 ikut bergeser semua, dan dHash+histogram jadi dianggap
    // beda padahal objeknya identik. Sekarang tiap motif disimpan dalam BEBERAPA skala
    // crop sekaligus (lihat FOCUS_FRACTIONS), dan saat membandingkan 2 motif, dicoba
    // SEMUA kombinasi skala query vs skala database lalu diambil yang PALING MIRIP
    // (lihat combinedDistance) — jadi beda jarak/zoom foto tidak lagi menjatuhkan skor.
    // v7: BUG FIX kedua soal akurasi — khusus motif bertekstur garis berulang (mis.
    // serat/urat kayu): v6 cuma menanggulangi beda JARAK/ZOOM foto, tapi kalau foto
    // kedua diambil dengan posisi kamera sedikit GESER ke kiri/kanan/atas/bawah dari
    // foto pertama (sama umumnya kayak beda jarak), garis-garis yang berulang itu
    // "ketukar posisi" di grid 12x12 walau motifnya identik — sebab dHash membaca
    // pola terang-gelap per sel grid, dan geseran sedikit saja sudah memindahkan sel
    // mana yang kebagian garis gelap/terang. Sekarang selain beberapa SKALA (lihat
    // FOCUS_FRACTIONS), dicoba juga beberapa GESERAN crop (lihat SHIFT_FRACTIONS) —
    // gabungan keduanya ada di SIGNATURE_VARIANTS, dan combinedDistance tetap mengambil
    // kombinasi PALING MIRIP dari semuanya.
    // v8: EKSPERIMEN GAGAL, SUDAH DIBATALKAN DI v9 — dicatat di sini biar gak diulang.
    // Sempat ganti combinedDistance dari "ambil 1 kombinasi PALING KECIL dari 196
    // pasangan skala/geseran" jadi "rata-rata 5 kombinasi terkecil", dengan maksud nahan
    // kecocokan-kebetulan motif yang SALAH. Ternyata KEBABLASAN ke arah sebaliknya: dari
    // 196 pasangan itu, MAYORITAS membandingkan crop yang beda framing sama sekali (mis.
    // query di-crop 45% vs database di-crop 95% — area fotonya memang beda, wajar
    // jaraknya besar), dan cuma SEDIKIT pasangan yang betulan "nyambung" di skala/geseran
    // yang pas. Pas diambil rata-rata, motif yang BENAR-BENAR SAMA (foto serat kayu
    // identik, kasus paling umum) ikut keturunan skornya gara-gara numpang pasangan yang
    // "deket tapi belum pas" itu — dari harusnya ~95% jadi anjlok ke ~70% (di bawah
    // ambang 80% buat dianggap "Motif Ditemukan", lihat showMotifMatchResultWithPhotos).
    // KESIMPULAN: minimum tunggal itu MEMANG BENAR buat kasus kecocokan asli (selalu ADA
    // satu pasangan skala/geseran yang align persis kalau motifnya betulan sama), jadi
    // v9 balikin ke minimum. Kalaupun suatu saat mau nahan kecocokan-kebetulan lagi,
    // jangan pakai rata-rata broad kayak ini — butuh pendekatan yang cuma menghukum
    // kombinasi TERISOLASI (gak ada pasangan lain di sekitarnya yang ikut rendah), bukan
    // menghukum semua kandidat rata.
    // v10: ditambah ROTASI (0/90/180/270 derajat) ke tiap kombinasi skala/geseran yang
    // sudah ada — sebelumnya dHash cuma tahan beda JARAK (skala, v6) dan beda POSISI
    // (geser, v7), tapi kalau foto kedua diambil dengan HP/objek berputar (mis. serat
    // kayu jadi kebaca HORIZONTAL padahal di database VERTIKAL — sangat umum kalau motret
    // sambil pegang benda di tangan), gradien dHash horizontal/vertikal sama sekali tidak
    // align walau motifnya identik, dan combinedDistance jadi membandingkan 2 orientasi
    // berbeda lalu menyimpulkan motifnya beda jauh (lihat kasus "4% MIRIP" padahal motifnya
    // sama). Sekarang bitmap dirotasi ke 4 orientasi dulu (lihat rotateBitmap), tiap
    // orientasi dicoba dengan semua skala/geseran yang sudah ada, dan combinedDistance
    // tetap mengambil kombinasi PALING MIRIP dari semuanya (sekarang termasuk lintas
    // rotasi) — jadi foto yang framing-nya miring/diputar dari foto database tetap ketemu.
    private const val ALGO_VERSION = 10
    private const val KEY_ALGO_VERSION = "hash_algo_version"
    // dHash gabungan: gradien horizontal + vertikal dari grid 16x16 (240 bit + 240 bit).
    // Grid lebih rapat dari sebelumnya (12x12 → v8) supaya detail tekstur halus (mis.
    // serat kayu, anyaman rapat) lebih kebeda antar motif yang mirip tapi beda. Bagian
    // ini TIDAK ikut dibatalkan — grid lebih rapat tidak bikin kecocokan asli turun
    // (beda dengan rata-rata di atas), cuma menambah detail yang kebaca.
    private const val HASH_GRID = 16
    private const val HASH_BITS = (HASH_GRID - 1) * HASH_GRID * 2 // = 480
    private const val ASSET_DIR = "motifs"
    private const val ASSET_MANIFEST = "motifs/motifs.json"
    private const val HUE_BUCKETS = 16
    // Setelah di-crop jadi persegi, ambil cuma bagian TENGAH ini (fraksi dari sisi
    // persegi) buat dianalisis. Tujuannya: foto yang sama difoto 2x biasanya beda di
    // tangan/background di pinggir frame, bukan di objeknya sendiri — kalau pinggiran
    // itu ikut dianalisis, bedanya bisa mendominasi hash padahal objeknya identik.
    // v6: BUKAN cuma satu fraksi tetap lagi — dicoba BEBERAPA skala (dari yang mepet
    // banget 0.45 sampai hampir seluruh frame 0.95) supaya foto yang diambil agak jauh
    // atau agak dekat dari foto pembanding tetap bisa ketemu skala yang "pas" saat
    // dicocokkan (lihat multiScaleSignature + combinedDistance).
    private val FOCUS_FRACTIONS = floatArrayOf(0.45f, 0.55f, 0.65f, 0.75f, 0.85f, 0.95f)
    // v7: geseran crop (fraksi dari sisa ruang/margin di luar area fokus), dicoba di
    // SATU skala tengah (0.65) supaya jumlah kombinasi tidak meledak — cukup buat
    // menangkap kasus foto yang posisinya geser dikit, tanpa bikin hitungan jadi berat.
    private val SHIFT_FRACTIONS = floatArrayOf(-0.6f, -0.3f, 0.3f, 0.6f)
    private const val SHIFT_SCALE = 0.65f
    // v10: 4 rotasi yang dicoba per foto (lihat rotateBitmap). 0° = orientasi asli foto,
    // sisanya menangkap kasus HP/objek diputar relatif terhadap foto database.
    private val ROTATIONS = intArrayOf(0, 90, 180, 270)
    // Semua (fraksi-skala, geser-x, geser-y) yang dicoba saat menghitung hash satu foto:
    // 6 skala tanpa geser + geser kiri/kanan + geser atas/bawah di skala tengah = 14 varian.
    private val SIGNATURE_VARIANTS: List<Triple<Float, Float, Float>> = buildList {
        FOCUS_FRACTIONS.forEach { f -> add(Triple(f, 0f, 0f)) }
        SHIFT_FRACTIONS.forEach { dx -> add(Triple(SHIFT_SCALE, dx, 0f)) }
        SHIFT_FRACTIONS.forEach { dy -> add(Triple(SHIFT_SCALE, 0f, dy)) }
    }
    private const val SCALE_SEP = "|"

    // ── Konfigurasi server Supabase (project milik pemilik app) ──────────
    private const val SUPABASE_URL = "https://znenlxwxpzvqlbkwffji.supabase.co"
    private const val SUPABASE_KEY = "sb_publishable_jSOq7NOeLHLqFKKpulRhpA_wQ7Wmogf"
    private const val BUCKET = "motif-photos"

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun photosDir(ctx: Context) = File(ctx.filesDir, "motifs").apply { mkdirs() }

    fun loadAll(ctx: Context): List<MotifEntry> {
        val raw = prefs(ctx).getString(KEY_INDEX, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                MotifEntry(
                    id = o.getString("id"),
                    name = o.getString("name"),
                    hash = o.getString("hash"),
                    colorSig = o.optString("colorSig", ""),
                    photoFile = o.getString("photoFile"),
                    addedAt = o.optLong("addedAt", 0L)
                )
            }
        } catch (_: Exception) { emptyList() }
    }

    private fun saveAll(ctx: Context, list: List<MotifEntry>) {
        val arr = JSONArray()
        list.forEach { m ->
            arr.put(
                JSONObject()
                    .put("id", m.id).put("name", m.name).put("hash", m.hash)
                    .put("colorSig", m.colorSig)
                    .put("photoFile", m.photoFile).put("addedAt", m.addedAt)
            )
        }
        prefs(ctx).edit().putString(KEY_INDEX, arr.toString()).apply()
    }

    private const val KEY_LAST_SYNC_ERROR = "last_sync_error"

    /** Pesan error sinkron terakhir (upload/download/delete), buat ditampilkan ke pengguna. Null = baik-baik saja. */
    fun lastSyncError(ctx: Context): String? = prefs(ctx).getString(KEY_LAST_SYNC_ERROR, null)
    private fun setLastSyncError(ctx: Context, msg: String?) {
        prefs(ctx).edit().apply { if (msg == null) remove(KEY_LAST_SYNC_ERROR) else putString(KEY_LAST_SYNC_ERROR, msg) }.apply()
    }

    /**
     * Tambah motif baru: simpan lokal DULU (biar langsung bisa dipakai walau
     * offline), lalu coba sinkron ke server. BUKAN best-effort diam-diam lagi —
     * kalau upload ke Supabase gagal (mis. ditolak policy RLS), errornya dicatat
     * lewat lastSyncError() supaya kelihatan di UI, bukan ditelan begitu saja
     * (sebelumnya: upload yang ditolak server tetap dianggap "sukses" karena cuma
     * exception jaringan yang ditangkap, bukan status HTTP gagal — makanya motif
     * yang kelihatannya sudah "tersinkron" ternyata sebenarnya TIDAK PERNAH sampai
     * ke server, dan hilang permanen begitu HP di-uninstall/reset).
     */
    fun addMotif(ctx: Context, name: String, bitmap: Bitmap): MotifEntry {
        val id = UUID.randomUUID().toString()
        val file = File(photosDir(ctx), "$id.jpg")
        FileOutputStream(file).use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out) }
        val (multiHash, multiSig) = multiScaleSignature(bitmap)
        val entry = MotifEntry(
            id = id, name = name.trim().ifBlank { "Tanpa Nama" },
            hash = multiHash, colorSig = multiSig,
            photoFile = file.absolutePath, addedAt = System.currentTimeMillis()
        )
        val all = loadAll(ctx).toMutableList()
        all.add(entry)
        saveAll(ctx, all)
        try {
            uploadToServer(entry, file)
            setLastSyncError(ctx, null)
        } catch (e: Exception) {
            // Tersimpan lokal tetap aman, tapi TIDAK ada di server — kalau HP ini
            // di-uninstall/reset tanpa backup lokal, motif ini akan hilang permanen.
            setLastSyncError(ctx, "Upload gagal: ${e.message ?: "tidak diketahui"}")
        }
        return entry
    }

    fun deleteMotif(ctx: Context, id: String) {
        val all = loadAll(ctx).toMutableList()
        val target = all.find { it.id == id } ?: return
        try { File(target.photoFile).delete() } catch (_: Exception) {}
        all.remove(target)
        saveAll(ctx, all)
        try { deleteFromServer(id); setLastSyncError(ctx, null) } catch (e: Exception) {
            setLastSyncError(ctx, "Hapus di server gagal: ${e.message ?: "tidak diketahui"}")
        }
    }

    /**
     * Tarik motif terbaru dari server dan gabungkan ke database lokal (motif
     * yang ditambah dari HP lain jadi ikut muncul). Aman dipanggil berkali-kali
     * (motif yang sudah ada di lokal tidak diduplikasi). Mengembalikan jumlah
     * motif baru yang berhasil ditarik, supaya bisa ditampilkan ke pengguna —
     * dan mencatat error lewat lastSyncError() kalau gagal (bukan diam-diam).
     */
    fun syncFromServer(ctx: Context): Int {
        try {
            val req = Request.Builder()
                .url("$SUPABASE_URL/rest/v1/motifs?select=*")
                .addHeader("apikey", SUPABASE_KEY)
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errBody = resp.body?.string().orEmpty().take(200)
                    setLastSyncError(ctx, "Tarik data gagal: HTTP ${resp.code} $errBody")
                    return 0
                }
                val body = resp.body?.string() ?: return 0
                val arr = JSONArray(body)
                val existingIds = loadAll(ctx).map { it.id }.toMutableSet()
                val all = loadAll(ctx).toMutableList()
                var added = 0
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.getString("id")
                    if (id in existingIds) continue
                    val photoUrl = o.getString("photo_url")
                    val localFile = File(photosDir(ctx), "$id.jpg")
                    try {
                        val imgReq = Request.Builder().url(photoUrl).build()
                        http.newCall(imgReq).execute().use { imgResp ->
                            if (!imgResp.isSuccessful) return@use
                            imgResp.body?.byteStream()?.use { input ->
                                FileOutputStream(localFile).use { out -> input.copyTo(out) }
                            }
                        }
                        if (!localFile.exists() || localFile.length() == 0L) continue
                        val bmp = android.graphics.BitmapFactory.decodeFile(localFile.absolutePath)
                        val fallbackSig = if (bmp != null) multiScaleSignature(bmp).second else ""
                        all.add(
                            MotifEntry(
                                id = id, name = o.getString("name"),
                                hash = o.getString("hash"),
                                colorSig = o.optString("color_sig", fallbackSig),
                                photoFile = localFile.absolutePath,
                                addedAt = o.optLong("added_at", System.currentTimeMillis())
                            )
                        )
                        existingIds.add(id)
                        added++
                    } catch (_: Exception) { /* satu motif gagal, lanjut yang lain */ }
                }
                if (added > 0) saveAll(ctx, all)
                setLastSyncError(ctx, null)
                return added
            }
        } catch (e: Exception) {
            // Tidak ada internet / server down — database lokal tetap jalan, tapi dicatat.
            setLastSyncError(ctx, "Tidak bisa konek ke server: ${e.message ?: "tidak diketahui"}")
            return 0
        }
    }

    /** Lempar exception kalau response BUKAN 2xx — supaya penolakan server (mis. RLS Supabase) tidak dikira sukses. */
    private fun okhttp3.Response.requireSuccessful(what: String) {
        if (!isSuccessful) {
            val b = body?.string().orEmpty().take(300)
            throw java.io.IOException("$what ditolak server: HTTP $code $b")
        }
    }

    private fun uploadToServer(entry: MotifEntry, photoFile: File) {
        val bytes = photoFile.readBytes()
        // 1) Upload foto ke Storage. "x-upsert: true" — kalau foto dengan nama ini
        // sudah ada di server (mis. hasil upload ulang motif yang dulu gagal), TIMPA
        // saja, jangan dianggap error "sudah ada".
        val uploadReq = Request.Builder()
            .url("$SUPABASE_URL/storage/v1/object/$BUCKET/${entry.id}.jpg")
            .addHeader("apikey", SUPABASE_KEY)
            .addHeader("x-upsert", "true")
            .post(bytes.toRequestBody("image/jpeg".toMediaType()))
            .build()
        http.newCall(uploadReq).execute().use { it.requireSuccessful("Upload foto") }

        val photoUrl = "$SUPABASE_URL/storage/v1/object/public/$BUCKET/${entry.id}.jpg"

        // 2) Simpan baris datanya ke tabel motifs. "resolution=merge-duplicates" — kalau
        // id ini sudah ada baris di tabel (sama alasan seperti di atas), UPDATE baris itu
        // saja (upsert), bukan gagal karena duplicate key.
        val json = JSONObject()
            .put("id", entry.id).put("name", entry.name).put("hash", entry.hash)
            .put("color_sig", entry.colorSig)
            .put("photo_url", photoUrl).put("added_at", entry.addedAt)
        val insertReq = Request.Builder()
            .url("$SUPABASE_URL/rest/v1/motifs")
            .addHeader("apikey", SUPABASE_KEY)
            .addHeader("Content-Type", "application/json")
            .addHeader("Prefer", "resolution=merge-duplicates,return=minimal")
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(insertReq).execute().use { it.requireSuccessful("Simpan data motif") }
    }

    data class PushResult(val total: Int, val success: Int, val lastError: String?)

    /**
     * Upload ULANG semua motif yang ada di database LOKAL ke server — buat motif
     * yang ditambah SEBELUM server dibetulkan (mis. waktu RLS Supabase masih menolak),
     * yang ketika itu kelihatan "tersimpan" tapi sebenarnya tidak pernah sampai ke
     * server. Aman dipanggil berkali-kali: motif yang sudah ada di server akan
     * di-upsert (ditimpa dengan data sama), bukan dobel atau error.
     */
    fun pushAllLocalToServer(ctx: Context): PushResult {
        val all = loadAll(ctx)
        var success = 0
        var lastError: String? = null
        for (entry in all) {
            try {
                val file = File(entry.photoFile)
                if (!file.exists()) {
                    lastError = "${entry.name}: file foto tidak ada di HP (mungkin dari HP lain, belum ke-download)"
                    continue
                }
                uploadToServer(entry, file)
                success++
            } catch (e: Exception) {
                lastError = "${entry.name}: ${e.message ?: "tidak diketahui"}"
            }
        }
        setLastSyncError(ctx, if (success == all.size) null else lastError)
        return PushResult(total = all.size, success = success, lastError = lastError)
    }

    private fun deleteFromServer(id: String) {
        val delRow = Request.Builder()
            .url("$SUPABASE_URL/rest/v1/motifs?id=eq.$id")
            .addHeader("apikey", SUPABASE_KEY)
            .delete()
            .build()
        http.newCall(delRow).execute().use { it.requireSuccessful("Hapus data motif") }
        val delFile = Request.Builder()
            .url("$SUPABASE_URL/storage/v1/object/$BUCKET/$id.jpg")
            .addHeader("apikey", SUPABASE_KEY)
            .delete()
            .build()
        http.newCall(delFile).execute().use { it.requireSuccessful("Hapus foto") }
    }

    /**
     * Impor motif bawaan dari assets/motifs/ (sekali saja per instalasi).
     * Taruh foto di app/src/main/assets/motifs/, daftarkan di motifs.json:
     * [ { "file": "parang.jpg", "name": "Batik Parang" }, ... ]
     */
    fun seedFromAssetsIfNeeded(ctx: Context) {
        val sp = prefs(ctx)
        if (sp.getBoolean(KEY_SEEDED, false)) return
        try {
            val manifestText = ctx.assets.open(ASSET_MANIFEST).bufferedReader().use { it.readText() }
            val arr = JSONArray(manifestText)
            val existingIds = loadAll(ctx).map { it.id }.toMutableSet()
            val all = loadAll(ctx).toMutableList()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val file = o.getString("file")
                val name = o.optString("name", file.substringBeforeLast('.'))
                val id = "seed_${file.substringBeforeLast('.')}"
                if (id in existingIds) continue
                val bmp = ctx.assets.open("$ASSET_DIR/$file").use { stream ->
                    android.graphics.BitmapFactory.decodeStream(stream)
                } ?: continue
                val photoFile = File(photosDir(ctx), "$id.jpg")
                FileOutputStream(photoFile).use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 85, out) }
                val (seedHash, seedSig) = multiScaleSignature(bmp)
                all.add(
                    MotifEntry(
                        id = id, name = name, hash = seedHash, colorSig = seedSig,
                        photoFile = photoFile.absolutePath, addedAt = System.currentTimeMillis()
                    )
                )
                existingIds.add(id)
            }
            saveAll(ctx, all)
        } catch (_: Exception) {
            // Manifest/asset belum ada — normal, nanti otomatis jalan begitu ditambahkan.
        } finally {
            sp.edit().putBoolean(KEY_SEEDED, true).apply()
        }
    }

    /**
     * Hitung ulang hash+colorSig SEMUA motif di database lokal dari foto aslinya
     * (masih tersimpan di filesDir/motifs), kalau algoritma pencocokan baru saja
     * berubah (ALGO_VERSION naik). Dipanggil sekali tiap kali versi algoritma
     * berbeda dari yang tersimpan — aman dipanggil berkali-kali (no-op kalau versi
     * sudah sama). Tanpa ini, motif lama (hash format lama) tidak akan pernah cocok
     * dengan hitungan baru walau gambarnya identik.
     */
    fun migrateHashesIfNeeded(ctx: Context) {
        val sp = prefs(ctx)
        if (sp.getInt(KEY_ALGO_VERSION, 0) == ALGO_VERSION) return
        try {
            val all = loadAll(ctx)
            val migrated = all.map { entry ->
                try {
                    val bmp = android.graphics.BitmapFactory.decodeFile(entry.photoFile) ?: return@map entry
                    val (mh, ms) = multiScaleSignature(bmp)
                    entry.copy(hash = mh, colorSig = ms)
                } catch (_: Exception) {
                    entry // foto tidak kebaca (mis. belum sempat ke-sync) — biarkan apa adanya
                }
            }
            saveAll(ctx, migrated)
        } catch (_: Exception) {
            // Gagal total (mis. database kosong/corrupt) — aman, akan dicoba lagi sesi berikutnya.
        } finally {
            sp.edit().putInt(KEY_ALGO_VERSION, ALGO_VERSION).apply()
        }
    }

    /** Cari motif paling mirip, berdasar gabungan dHash + histogram warna (multi-skala). */
    fun findMatches(ctx: Context, bitmap: Bitmap, topN: Int = 3): List<Pair<MotifEntry, Int>> {
        val (queryHash, querySig) = multiScaleSignature(bitmap)
        return loadAll(ctx)
            .map { it to combinedDistance(queryHash, querySig, it.hash, it.colorSig) }
            .sortedBy { it.second }
            .take(topN)
    }

    /** % kemiripan dari skor gabungan (0 = identik, 100 = beda total). */
    fun similarityPercent(distance: Int): Int =
        (((HASH_BITS - distance).toFloat() / HASH_BITS) * 100f).toInt().coerceIn(0, 100)

    /**
     * Hitung dHash + colorSignature di SEMUA skala pada FOCUS_FRACTIONS sekaligus, lalu
     * gabungkan jadi satu string per sinyal (dipisah "|") buat disimpan di MotifEntry.
     * Ini yang dibandingkan combinedDistance() dengan cara coba semua kombinasi skala.
     */
    private fun multiScaleSignature(bitmap: Bitmap): Pair<String, String> {
        // v10: rotasi dihitung SEKALI per orientasi (bukan per varian skala/geser) lalu
        // dipakai ulang — merotasi bitmap penuh itu lumayan berat (copy semua piksel),
        // jadi daripada 4 rotasi × 14 varian = 56x rotate, cukup 4x rotate lalu tiap
        // rotasi dipakai buat 14 variannya masing-masing (tetap 56 hash/sig, tapi rotate
        // cuma 4x).
        val rotated = ROTATIONS.associateWith { deg -> rotateBitmap(bitmap, deg) }
        val hashes = ROTATIONS.flatMap { deg ->
            val src = rotated.getValue(deg)
            SIGNATURE_VARIANTS.map { (f, dx, dy) -> dHash(src, f, dx, dy) }
        }
        val sigs = ROTATIONS.flatMap { deg ->
            val src = rotated.getValue(deg)
            SIGNATURE_VARIANTS.map { (f, dx, dy) -> colorSignature(src, f, dx, dy) }
        }
        return hashes.joinToString(SCALE_SEP) to sigs.joinToString(SCALE_SEP)
    }

    /**
     * Rotasi bitmap penuh sebanyak `degrees` (0/90/180/270) SEBELUM di-crop/dianalisis —
     * lihat ROTATIONS & catatan v10 di ALGO_VERSION. 0° dikembalikan apa adanya (tanpa
     * copy) supaya kasus paling umum (foto tidak miring) tidak kena overhead rotasi.
     */
    private fun rotateBitmap(bitmap: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return bitmap
        return try {
            val matrix = android.graphics.Matrix().apply { postRotate(degrees.toFloat()) }
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (_: Exception) {
            bitmap
        }
    }

    /**
     * Potong bitmap jadi persegi tepat di tengah (ambil sisi terpendek), LALU perkecil
     * lagi ke `fraction` dari persegi itu supaya yang dianalisis cuma bagian tengah
     * foto (objeknya), bukan ikut tangan/background di pinggir frame yang biasanya beda
     * tiap kali foto diambil ulang walau objeknya sama persis. `fraction` sekarang jadi
     * parameter (bukan konstanta tetap) supaya bisa dicoba di beberapa skala — lihat
     * FOCUS_FRACTIONS & multiScaleSignature().
     */
    private fun centerCropSquare(bitmap: Bitmap, fraction: Float, dxFraction: Float = 0f, dyFraction: Float = 0f): Bitmap {
        val size = minOf(bitmap.width, bitmap.height)
        if (size <= 0) return bitmap
        val x0 = (bitmap.width - size) / 2
        val y0 = (bitmap.height - size) / 2
        val focusSize = (size * fraction).toInt().coerceAtLeast(1)
        val margin = size - focusSize
        // dxFraction/dyFraction = seberapa jauh digeser dari posisi TENGAH, sebagai
        // fraksi dari sisa ruang (margin) di luar area fokus — 0 = tengah (default lama),
        // ±1 = mentok ke salah satu sisi. Dipakai buat coba beberapa posisi crop (lihat
        // SHIFT_FRACTIONS) supaya foto yang framingnya geser dikit tetap bisa ketemu.
        val fx = (x0 + margin / 2f + dxFraction * (margin / 2f)).toInt().coerceIn(x0, x0 + margin)
        val fy = (y0 + margin / 2f + dyFraction * (margin / 2f)).toInt().coerceIn(y0, y0 + margin)
        return try { Bitmap.createBitmap(bitmap, fx, fy, focusSize, focusSize) } catch (_: Exception) { bitmap }
    }

    /**
     * BUG FIX (akurasi turun kalau 2 foto motif yang SAMA diambil di pencahayaan BEDA):
     * sebelum ini, dHash & colorSignature langsung dihitung dari piksel mentah — padahal
     * lampu kuning/neon/matahari sore bikin SEMUA warna di foto ketarik ke satu arah
     * (oranye/biru dsb), jadi 2 foto objek identik bisa punya corak warna (hue) yang
     * kelihatan beda jauh cuma gara-gara warna lampu, bukan gara-gara motifnya beda.
     * Koreksi gray-world ini menormalkan rata-rata R/G/B foto supaya mendekati abu-abu
     * netral dulu (asumsi: rata-rata warna di satu foto "seharusnya" netral, jadi kalau
     * rata-ratanya condong oranye, itu kemungkinan besar warna lampu, bukan warna objek),
     * sehingga sisa warnanya lebih mencerminkan motif aslinya, bukan warna cahaya ruangan.
     * Faktor koreksi di-CLAMP + cuma diterapkan SEPARUH (bukan penuh) supaya motif yang
     * warnanya memang dominan satu warna (mis. batik merah pekat) tidak ikut "dipudarkan"
     * jadi abu-abu oleh asumsi gray-world ini — cuma warna lampu yang dikurangi, bukan
     * warna asli objeknya.
     */
    private fun whiteBalanceCorrect(bitmap: Bitmap): Bitmap {
        val w = bitmap.width; val h = bitmap.height
        if (w <= 0 || h <= 0) return bitmap
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        var sumR = 0L; var sumG = 0L; var sumB = 0L
        for (p in pixels) {
            sumR += (p shr 16) and 0xFF
            sumG += (p shr 8) and 0xFF
            sumB += p and 0xFF
        }
        val n = pixels.size.toFloat()
        val avgR = sumR / n; val avgG = sumG / n; val avgB = sumB / n
        val gray = (avgR + avgG + avgB) / 3f
        if (gray < 4f) return bitmap // foto nyaris hitam total — hindari faktor koreksi yang liar
        fun factor(avgC: Float): Float {
            val pure = (gray / avgC.coerceAtLeast(1f)).coerceIn(0.6f, 1.6f)
            return 1f + (pure - 1f) * 0.5f // cuma koreksi separuh jalan, bukan penuh
        }
        val fR = factor(avgR); val fG = factor(avgG); val fB = factor(avgB)
        for (i in pixels.indices) {
            val p = pixels[i]
            val a = (p shr 24) and 0xFF
            val r = (((p shr 16) and 0xFF) * fR).toInt().coerceIn(0, 255)
            val g = (((p shr 8) and 0xFF) * fG).toInt().coerceIn(0, 255)
            val b = ((p and 0xFF) * fB).toInt().coerceIn(0, 255)
            pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    /**
     * BUG FIX (motif susah kebaca/kurang akurat kalau foto KURANG CAHAYA atau ada
     * HALANGAN seperti silau/pantulan cahaya di sebagian foto): foto gelap biasanya
     * punya detail tekstur yang SEBENARNYA ADA tapi "kepepet" di rentang gelap (mis.
     * cuma kepake nilai 10–40 dari skala 0–255), jadi tekstur asli hampir gak kebaca.
     * Titik silau/pantulan cahaya pula bikin segelintir piksel jadi putih total (255)
     * dan bisa menggeser perhitungan kalau ikut dianggap bagian normal dari foto.
     *
     * Fungsi ini (jalan SEBELUM foto diperkecil ke grid dHash/colorSignature, bukan
     * sesudah, karena supaya efeknya ikut terbawa saat piksel dirata-ratakan sewaktu
     * diperkecil):
     *  1) Cari titik hitam & putih "efektif" pakai PERSENTIL (2%–98%) dari histogram
     *     kecerahan — bukan nilai gelap/terang paling ekstrem (biar 1-2 titik silau
     *     atau noise sensor gak ikut menentukan, cuma mayoritas piksel yang dipakai).
     *  2) Regangkan (stretch) rentang itu ke 0–255 penuh, supaya tekstur yang tadinya
     *     kepepet di area gelap jadi kebaca jelas.
     *  3) Tambah gamma ringan (<1) buat angkat area bayangan sedikit lebih jauh lagi,
     *     tanpa bikin foto yang udah cukup terang jadi pucat/over-bright.
     */
    private fun autoContrastAndLiftShadows(bitmap: Bitmap): Bitmap {
        val w = bitmap.width; val h = bitmap.height
        if (w <= 0 || h <= 0) return bitmap
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val n = pixels.size
        if (n == 0) return bitmap
        val hist = IntArray(256)
        for (p in pixels) {
            val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
            hist[(r + g + b) / 3]++
        }
        val p2 = (n * 0.02f).toInt().coerceAtLeast(1)
        var cum = 0; var lo = 0
        for (v in 0..255) { cum += hist[v]; if (cum >= p2) { lo = v; break } }
        cum = 0; var hi = 255
        for (v in 255 downTo 0) { cum += hist[v]; if (cum >= p2) { hi = v; break } }
        if (hi <= lo) return bitmap // foto nyaris rata/flat total — hindari stretch liar/pembagian 0
        val range = (hi - lo).toFloat()
        val gamma = 0.85 // <1 = angkat shadow sedikit
        val lut = IntArray(256)
        for (v in 0..255) {
            val stretched = ((v - lo) / range).coerceIn(0f, 1f)
            val lifted = Math.pow(stretched.toDouble(), gamma).toFloat()
            lut[v] = (lifted * 255f).toInt().coerceIn(0, 255)
        }
        for (i in pixels.indices) {
            val p = pixels[i]
            val a = (p shr 24) and 0xFF
            val r = lut[(p shr 16) and 0xFF]
            val g = lut[(p shr 8) and 0xFF]
            val b = lut[p and 0xFF]
            pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    // ── Sinyal 1: dHash (difference hash) — tekstur/pola terang-gelap ──
    // Gradien HORIZONTAL + VERTIKAL digabung (bukan cuma horizontal) supaya pola yang
    // bedanya di arah vertikal (garis/baris motif) juga ikut kebaca, bukan cuma beda kolom.
    private fun dHash(bitmap: Bitmap, fraction: Float, dxFraction: Float = 0f, dyFraction: Float = 0f): String {
        val n = HASH_GRID
        val square = autoContrastAndLiftShadows(centerCropSquare(bitmap, fraction, dxFraction, dyFraction))
        val resized = whiteBalanceCorrect(Bitmap.createScaledBitmap(square, n, n, true))
        val gray = Array(n) { IntArray(n) }
        for (y in 0 until n) for (x in 0 until n) {
            val p = resized.getPixel(x, y)
            val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
            gray[y][x] = (r + g + b) / 3
        }
        val bits = StringBuilder(HASH_BITS)
        // Horizontal: tiap baris, bandingkan kolom berdampingan.
        for (y in 0 until n) for (x in 0 until n - 1) {
            bits.append(if (gray[y][x] > gray[y][x + 1]) '1' else '0')
        }
        // Vertikal: tiap kolom, bandingkan baris berdampingan.
        for (x in 0 until n) for (y in 0 until n - 1) {
            bits.append(if (gray[y][x] > gray[y + 1][x]) '1' else '0')
        }
        return bits.toString()
    }

    /**
     * Jarak Hamming, diskalakan proporsional ke HASH_BITS saat ini kalau panjang hash
     * beda (mis. entri lama sebelum migrasi selesai) — supaya skala persentase tetap
     * adil, bukan selalu "beda total" hanya gara-gara panjang string tidak sama.
     */
    private fun hammingDistance(a: String, b: String): Int {
        val len = minOf(a.length, b.length)
        if (len == 0) return HASH_BITS
        var d = 0
        for (i in 0 until len) if (a[i] != b[i]) d++
        return if (len == HASH_BITS) d else ((d.toFloat() / len) * HASH_BITS).toInt()
    }

    // ── Sinyal 2: histogram warna (hue, dibobot saturasi) — tahan beda kecerahan/sudut ──
    private fun colorSignature(bitmap: Bitmap, fraction: Float, dxFraction: Float = 0f, dyFraction: Float = 0f): String {
        val w = 32; val h = 32
        val square = autoContrastAndLiftShadows(centerCropSquare(bitmap, fraction, dxFraction, dyFraction))
        val resized = whiteBalanceCorrect(Bitmap.createScaledBitmap(square, w, h, true))
        val buckets = FloatArray(HUE_BUCKETS)
        var total = 0f
        val hsv = FloatArray(3)
        for (y in 0 until h) for (x in 0 until w) {
            val p = resized.getPixel(x, y)
            android.graphics.Color.colorToHSV(p, hsv)
            if (hsv[1] < 0.12f) continue // abaikan piksel abu-abu/putih/hitam (gak berwarna)
            val bucket = ((hsv[0] / 360f) * HUE_BUCKETS).toInt().coerceIn(0, HUE_BUCKETS - 1)
            // Dibobot saturasi: piksel warna pekat lebih berpengaruh daripada yang pudar/kusam,
            // jadi corak warna utama motif lebih menonjol dibanding noise pencahayaan.
            buckets[bucket] += hsv[1]
            total += hsv[1]
        }
        if (total > 0f) for (i in buckets.indices) buckets[i] = buckets[i] / total
        return buckets.joinToString(",") { "%.4f".format(it) }
    }

    /** Jarak histogram (0 = sama persis, 1 = beda total), diskalakan ke 0..HASH_BITS. */
    private fun histogramDistanceScaled(a: String, b: String): Int {
        if (a.isEmpty() || b.isEmpty()) return HASH_BITS
        val av = a.split(",").mapNotNull { it.toFloatOrNull() }
        val bv = b.split(",").mapNotNull { it.toFloatOrNull() }
        if (av.isEmpty() || bv.isEmpty()) return HASH_BITS
        // Format lama (jumlah bucket beda, mis. sebelum migrasi selesai): bandingkan
        // sebanyak bucket yang sama-sama ada saja, daripada langsung dianggap beda total.
        val n = minOf(av.size, bv.size)
        var diff = 0f
        for (i in 0 until n) diff += kotlin.math.abs(av[i] - bv[i])
        val normalized = (diff / 2f).coerceIn(0f, 1f) // total variation distance, maks 1.0
        return (normalized * HASH_BITS).toInt()
    }

    /**
     * Gabungan dua sinyal: 70% tekstur (dHash) + 30% warna (histogram), per PASANGAN skala.
     * Warna dikurangi bobotnya (sebelumnya 40%) karena lebih gampang terganggu
     * oleh warna tangan/background di sekitar objek yang beda tiap foto diambil,
     * sedangkan tekstur (dHash) lebih stabil untuk objek yang benar-benar sama.
     */
    private fun combinedDistanceAt(hashA: String, sigA: String, hashB: String, sigB: String): Int {
        val dH = hammingDistance(hashA, hashB)
        val dC = histogramDistanceScaled(sigA, sigB)
        return ((dH * 0.7f) + (dC * 0.3f)).toInt()
    }

    /**
     * hashA/sigA/hashB/sigB adalah string MULTI-SKALA (digabung "|", lihat
     * multiScaleSignature). Query difoto belum tentu dari jarak/zoom yang persis sama
     * dengan foto yang tersimpan di database, jadi di sini dicoba SEMUA kombinasi
     * skala query (i) vs skala database (j), dan diambil kombinasi yang jaraknya
     * PALING KECIL (paling mirip) — itulah skor akhir yang dipakai.
     *
     * v9: kembali ke minimum tunggal (lihat catatan "v8: EKSPERIMEN GAGAL" di atas
     * ALGO_VERSION) — rata-rata beberapa kombinasi terkecil yang dicoba di v8 malah
     * menurunkan skor motif yang BENAR-BENAR SAMA (terutama tekstur berulang seperti
     * serat kayu), karena sebagian besar dari 196 pasangan memang membandingkan area
     * crop yang beda framing, bukan kecocokan yang gagal. Minimum tunggal lebih tepat:
     * kalau motifnya betulan sama, PASTI ada satu pasangan skala/geseran yang align
     * nyaris sempurna, dan itulah yang harusnya dipakai sebagai skor.
     *
     * Tetap kompatibel dengan entri lama format 1-skala (sebelum migrasi selesai):
     * split("|") pada string tanpa "|" cuma menghasilkan list berisi 1 elemen, jadi
     * otomatis diperlakukan sebagai "1 skala saja" tanpa perlu kode khusus.
     */
    private fun combinedDistance(hashA: String, sigA: String, hashB: String, sigB: String): Int {
        val hashesA = hashA.split(SCALE_SEP)
        val sigsA = sigA.split(SCALE_SEP)
        val hashesB = hashB.split(SCALE_SEP)
        val sigsB = sigB.split(SCALE_SEP)
        var best = Int.MAX_VALUE
        for (i in hashesA.indices) {
            val hA = hashesA[i]
            val sA = sigsA.getOrElse(i) { "" }
            for (j in hashesB.indices) {
                val hB = hashesB[j]
                val sB = sigsB.getOrElse(j) { "" }
                val d = combinedDistanceAt(hA, sA, hB, sB)
                if (d < best) best = d
            }
        }
        return if (best == Int.MAX_VALUE) HASH_BITS else best
    }
}
