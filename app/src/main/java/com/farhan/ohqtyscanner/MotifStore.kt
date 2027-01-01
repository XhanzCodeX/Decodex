package com.farhan.ohqtyscanner

import android.content.Context
import android.graphics.Bitmap
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.imageembedder.ImageEmbedder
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
    // v10: pengecilan foto bertahap (anti-aliasing), scan dicoba di 4 rotasi, dan hash
    // dari server tidak dipakai lagi (selalu dihitung ulang dari foto).
    private const val ALGO_VERSION = 13 // v13: terang disamakan dulu + pola serat (LBP). v12: potongan persegi. v11: image embedding (MediaPipe MobileNetV3)
    private const val KEY_ALGO_VERSION = "hash_algo_version"
    private const val ASSET_DIR = "motifs"
    private const val ASSET_MANIFEST = "motifs/motifs.json"
    // ── Konfigurasi server Supabase (project milik pemilik app) ──────────
    internal const val SUPABASE_URL = "https://znenlxwxpzvqlbkwffji.supabase.co"
    internal const val SUPABASE_KEY = "sb_publishable_jSOq7NOeLHLqFKKpulRhpA_wQ7Wmogf"
    private const val BUCKET = "motif-photos"

    private val lock = Any() // jaga baca-ubah-simpan database dari thread berbeda

    private val syncLock = Any()
    private val http = OkHttpClient.Builder()
        .addInterceptor(DbAuth)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun prefs(ctx: Context) = run { DbAuth.init(ctx); ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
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

    // Id motif yang dihapus di HP ini, supaya sinkron tidak memunculkannya lagi
    // kalau penghapusan di server gagal.
    private const val KEY_DELETED = "deleted_ids"
    private fun deletedIds(ctx: Context): Set<String> =
        prefs(ctx).getStringSet(KEY_DELETED, emptySet()).orEmpty()

    // Id yang pernah ada di server. Kalau kemudian hilang dari server, berarti dihapus
    // dari HP lain, jadi ikut dihapus di sini. Motif yang belum pernah terupload aman.
    private const val KEY_SYNCED = "synced_ids"
    private fun syncedIds(ctx: Context): Set<String> =
        prefs(ctx).getStringSet(KEY_SYNCED, emptySet()).orEmpty()
    private fun markSynced(ctx: Context, ids: Collection<String>) = synchronized(lock) {
        prefs(ctx).edit().putStringSet(KEY_SYNCED, syncedIds(ctx) + ids).apply()
    }

    private fun removeDeletedElsewhere(ctx: Context, knownBefore: Set<String>, serverIds: Set<String>) =
        synchronized(lock) {
            val all = loadAll(ctx)
            val gone = all.filter { it.id in knownBefore && it.id !in serverIds }
            if (gone.isNotEmpty()) {
                gone.forEach { try { File(it.photoFile).delete() } catch (_: Exception) {} }
                saveAll(ctx, all - gone.toSet())
            }
        }

    // Id yang namanya sudah diganti di HP ini tapi belum berhasil diganti di server.
    private const val KEY_RENAME_PENDING = "rename_pending_ids"
    private fun renamePending(ctx: Context): Set<String> =
        prefs(ctx).getStringSet(KEY_RENAME_PENDING, emptySet()).orEmpty()

    /** Ganti kode motif untuk semua foto yang memakai kode lama, di HP ini dan di server. */
    fun renameMotif(ctx: Context, oldName: String, newName: String): Unit = synchronized(syncLock) {
        val changed = synchronized(lock) {
            val all = loadAll(ctx)
            val ids = all.filter { it.name.trim().equals(oldName.trim(), ignoreCase = true) }.map { it.id }.toSet()
            saveAll(ctx, all.map { if (it.id in ids) it.copy(name = newName) else it })
            ids
        }
        val failed = mutableSetOf<String>()
        var error: String? = null
        for (id in changed) {
            try {
                val body = JSONObject().put("name", newName).toString()
                    .toRequestBody("application/json".toMediaType())
                val request = Request.Builder()
                    .url("$SUPABASE_URL/rest/v1/motifs?id=eq.$id")
                    .addHeader("apikey", SUPABASE_KEY)
                    .addHeader("Prefer", "return=representation")
                    .patch(body)
                    .build()
                val updated = http.newCall(request).execute().use {
                    it.requireSuccessful("Ganti kode motif")
                    JSONArray(it.body?.string() ?: "[]").length() > 0
                }
                if (!updated && id in syncedIds(ctx)) {
                    failed.add(id)
                    error = "Kode di server belum berubah. Cek izin update (RLS) Supabase."
                }
            } catch (e: Exception) {
                failed.add(id)
                error = e.message
            }
        }
        val refused = failed.filter { it in syncedIds(ctx) }.toSet()
        if (refused.isNotEmpty()) {
            synchronized(lock) {
                saveAll(ctx, loadAll(ctx).map { if (it.id in refused) it.copy(name = oldName) else it })
            }
            error = if (DbAuth.email.isEmpty()) "Kode tidak diganti. Login Database dulu."
                else "Kode tidak diganti: ${error ?: "server menolak."}"
        }
        prefs(ctx).edit().putStringSet(KEY_RENAME_PENDING, renamePending(ctx) - changed + (failed - refused)).apply()
        setLastSyncError(ctx, error)
    }

    /** Terapkan kode yang diganti dari HP lain. */
    private fun applyServerNames(ctx: Context, names: Map<String, String>) = synchronized(lock) {
        val pending = renamePending(ctx)
        val all = loadAll(ctx)
        val updated = all.map {
            val name = names[it.id]
            if (!name.isNullOrBlank() && it.id !in pending) it.copy(name = name) else it
        }
        if (updated != all) saveAll(ctx, updated)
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
        FileOutputStream(file).use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 93, out) }
        val (multiHash, multiSig) = embed(ctx, bitmap) to ""
        val entry = MotifEntry(
            id = id, name = name.trim().ifBlank { "Tanpa Nama" },
            hash = multiHash, colorSig = multiSig,
            photoFile = file.absolutePath, addedAt = System.currentTimeMillis()
        )
        synchronized(lock) { saveAll(ctx, loadAll(ctx) + entry) }
        try {
            uploadToServer(entry, file)
            markSynced(ctx, listOf(entry.id))
            setLastSyncError(ctx, null)
        } catch (e: Exception) {
            // Tersimpan lokal tetap aman, tapi TIDAK ada di server — kalau HP ini
            // di-uninstall/reset tanpa backup lokal, motif ini akan hilang permanen.
            setLastSyncError(
                ctx,
                if (DbAuth.email.isEmpty()) "Belum login. Login Database dulu, lalu tekan Upload Semua ke Server."
                else "Upload gagal: ${e.message ?: "tidak diketahui"}"
            )
        }
        return entry
    }

    fun deleteMotif(ctx: Context, id: String): Unit = synchronized(syncLock) {
        if (loadAll(ctx).none { it.id == id }) return@synchronized
        val onServer = id in syncedIds(ctx)
        var removed = false
        var failure: String? = null
        try {
            removed = deleteFromServer(id)
        } catch (e: Exception) {
            failure = e.message ?: "tidak diketahui"
        }
        // Motif yang ada di server hanya dihapus di HP kalau server benar-benar menghapusnya.
        if (onServer && !removed) {
            setLastSyncError(
                ctx,
                if (DbAuth.email.isEmpty()) "Motif tidak dihapus. Login Database dulu."
                else "Motif tidak dihapus. Server menolak atau tidak terhubung" + (failure?.let { ": $it" } ?: ".")
            )
            return@synchronized
        }
        synchronized(lock) {
            val all = loadAll(ctx)
            val target = all.find { it.id == id }
            if (target != null) {
                try { File(target.photoFile).delete() } catch (_: Exception) {}
                saveAll(ctx, all - target)
                prefs(ctx).edit().putStringSet(KEY_DELETED, deletedIds(ctx) + id).apply()
            }
        }
        setLastSyncError(ctx, failure?.let { "Hapus di server gagal: $it" })
    }

    /**
     * Tarik motif terbaru dari server dan gabungkan ke database lokal (motif
     * yang ditambah dari HP lain jadi ikut muncul). Aman dipanggil berkali-kali
     * (motif yang sudah ada di lokal tidak diduplikasi). Mengembalikan jumlah
     * motif baru yang berhasil ditarik, supaya bisa ditampilkan ke pengguna —
     * dan mencatat error lewat lastSyncError() kalau gagal (bukan diam-diam).
     */
    fun syncFromServer(ctx: Context): Int = synchronized(syncLock) { doSync(ctx) }

    private fun doSync(ctx: Context): Int {
        // Diambil sebelum minta daftar: motif yang baru diupload saat menunggu tidak ikut terhapus.
        val knownBefore = syncedIds(ctx)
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
                val serverIds = (0 until arr.length()).map { arr.getJSONObject(it).getString("id") }.toSet()
                // Daftar kosong / terpotong (batas 1000 baris) jangan dipakai untuk menghapus.
                if (arr.length() in 1..999) removeDeletedElsewhere(ctx, knownBefore, serverIds)
                markSynced(ctx, serverIds)
                applyServerNames(ctx, (0 until arr.length()).associate {
                    val row = arr.getJSONObject(it)
                    row.getString("id") to row.optString("name")
                })
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.getString("id")
                    // Hapus yang dulu gagal di server dicoba lagi, supaya motif tidak muncul lagi di HP lain.
                    if (id in deletedIds(ctx)) { try { deleteFromServer(id) } catch (_: Exception) {}; continue }
                    if (id in existingIds) continue
                    val photoUrl = o.getString("photo_url")
                    val localFile = File(photosDir(ctx), "$id.jpg")
                    try {
                        localFile.delete() // sisa unduhan lama yang terputus jangan dipakai
                        val imgReq = Request.Builder().url(photoUrl).build()
                        http.newCall(imgReq).execute().use { imgResp ->
                            if (!imgResp.isSuccessful) return@use
                            imgResp.body?.byteStream()?.use { input ->
                                FileOutputStream(localFile).use { out -> input.copyTo(out) }
                            }
                        }
                        if (!localFile.exists() || localFile.length() == 0L) continue
                        val bmp = android.graphics.BitmapFactory.decodeFile(localFile.absolutePath)
                        // Selalu hitung dari foto: hash di server bisa buatan algoritma versi lama.
                        if (bmp == null) { localFile.delete(); continue }
                        val (localHash, localSig) = embed(ctx, bmp) to ""
                        all.add(
                            MotifEntry(
                                id = id, name = o.getString("name"),
                                hash = localHash,
                                colorSig = localSig,
                                photoFile = localFile.absolutePath,
                                addedAt = o.optLong("added_at", System.currentTimeMillis())
                            )
                        )
                        existingIds.add(id)
                        added++
                    } catch (_: Exception) { localFile.delete() /* satu motif gagal, lanjut yang lain */ }
                }
                if (added > 0) synchronized(lock) {
                    val current = loadAll(ctx)
                    val ids = current.map { it.id }.toSet() + deletedIds(ctx)
                    saveAll(ctx, current + all.takeLast(added).filter { it.id !in ids })
                }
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

    private fun uploadToServer(entry: MotifEntry, photoFile: File, uploadedOk: ((String) -> Unit)? = null) {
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
        uploadedOk?.invoke(entry.id)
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
        syncFromServer(ctx) // buang dulu yang sudah dihapus dari HP lain, supaya tidak hidup lagi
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
                uploadToServer(entry, file) { id ->
                    prefs(ctx).edit().putStringSet(KEY_RENAME_PENDING, renamePending(ctx) - id).apply()
                }
                markSynced(ctx, listOf(entry.id))
                success++
            } catch (e: Exception) {
                lastError = "${entry.name}: ${e.message ?: "tidak diketahui"}"
            }
        }
        setLastSyncError(ctx, if (success == all.size) null else lastError)
        return PushResult(total = all.size, success = success, lastError = lastError)
    }

    /** true kalau ada baris yang benar-benar terhapus (RLS bisa menolak diam-diam). */
    private fun deleteFromServer(id: String): Boolean {
        val delRow = Request.Builder()
            .url("$SUPABASE_URL/rest/v1/motifs?id=eq.$id")
            .addHeader("apikey", SUPABASE_KEY)
            .addHeader("Prefer", "return=representation")
            .delete()
            .build()
        val removed = http.newCall(delRow).execute().use {
            it.requireSuccessful("Hapus data motif")
            JSONArray(it.body?.string() ?: "[]").length() > 0
        }
        val delFile = Request.Builder()
            .url("$SUPABASE_URL/storage/v1/object/$BUCKET/$id.jpg")
            .addHeader("apikey", SUPABASE_KEY)
            .delete()
            .build()
        if (removed) http.newCall(delFile).execute().use { it.requireSuccessful("Hapus foto") }
        return removed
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
                FileOutputStream(photoFile).use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 93, out) }
                val (seedHash, seedSig) = embed(ctx, bmp) to ""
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
        var failed = false
        try {
            val all = loadAll(ctx)
            val migrated = all.map { entry ->
                try {
                    val bmp = android.graphics.BitmapFactory.decodeFile(entry.photoFile) ?: return@map entry
                    entry.copy(hash = embed(ctx, bmp), colorSig = "")
                } catch (_: Exception) {
                    failed = true
                    entry // foto tidak kebaca (mis. belum sempat ke-sync) — biarkan apa adanya
                }
            }
            // Gabungkan per id: motif yang ditambah/dihapus selama proses ini tidak tertimpa.
            val updated = migrated.associateBy { it.id }
            synchronized(lock) { saveAll(ctx, loadAll(ctx).map { updated[it.id] ?: it }) }
        } catch (_: Exception) {
            // Gagal total (mis. database kosong/corrupt) — aman, akan dicoba lagi sesi berikutnya.
        } finally {
            // Kalau ada yang gagal (mis. model belum ada), coba lagi saat app dibuka berikutnya.
            if (!failed) sp.edit().putInt(KEY_ALGO_VERSION, ALGO_VERSION).apply()
        }
    }

    /** Cari motif paling mirip, berdasar kemiripan image embedding. */
    /** Satu cara "melihat" foto scan: potongan tengah dengan ukuran tertentu. */
    private const val SOLID_BELOW = 1.0
    private const val PATTERN_ABOVE = 2.2

    private class ScanView(
        val vectors: List<FloatArray>, val color: DoubleArray, val rawColor: DoubleArray,
        val texture: Double, val grain: FloatArray
    )

    /**
     * Samakan terang: semua kanal dikali angka yang sama (perbandingan warna tetap),
     * sampai bagian paling terang mendekati 230. Foto gelap jadi sebanding dengan foto terang.
     */
    private fun normalizeLight(src: Bitmap): Bitmap {
        val scale = minOf(1f, 800f / maxOf(src.width, src.height))
        val base = if (scale < 1f) smoothDownscale(
            src, (src.width * scale).toInt().coerceAtLeast(1), (src.height * scale).toInt().coerceAtLeast(1)
        ) else src
        val w = base.width
        val h = base.height
        val px = IntArray(w * h)
        base.getPixels(px, 0, w, 0, 0, w, h)
        val hist = IntArray(256)
        for (p in px) hist[(((p shr 16) and 0xFF) * 3 + ((p shr 8) and 0xFF) * 6 + (p and 0xFF)) / 10]++
        var seen = 0
        var top = 255
        while (top > 0) {
            seen += hist[top]
            if (seen >= px.size / 20) break
            top--
        }
        val gain = (230f / top.coerceAtLeast(1)).coerceIn(0.75f, 4f)
        for (i in px.indices) {
            val p = px[i]
            val r = (((p shr 16) and 0xFF) * gain).toInt().coerceAtMost(255)
            val g = (((p shr 8) and 0xFF) * gain).toInt().coerceAtMost(255)
            val b = ((p and 0xFF) * gain).toInt().coerceAtMost(255)
            px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private const val N = 128
    private val PARTS = intArrayOf(10, 10, 6, 12) // LBP halus, LBP kasar, kerapatan serat, arah serat

    private fun blur(src: FloatArray, sigma: Float): FloatArray {
        val r = (sigma * 4f + 0.5f).toInt()
        val k = FloatArray(2 * r + 1) { kotlin.math.exp(-((it - r) * (it - r)) / (2f * sigma * sigma)) }
        val sum = k.sum()
        fun edge(i: Int) = if (i < 0) -i - 1 else if (i >= N) 2 * N - 1 - i else i
        val tmp = FloatArray(N * N)
        val out = FloatArray(N * N)
        for (y in 0 until N) for (x in 0 until N) {
            var v = 0f
            for (j in -r..r) v += src[y * N + edge(x + j)] * k[j + r]
            tmp[y * N + x] = v / sum
        }
        for (y in 0 until N) for (x in 0 until N) {
            var v = 0f
            for (j in -r..r) v += tmp[edge(y + j) * N + x] * k[j + r]
            out[y * N + x] = v / sum
        }
        return out
    }

    /** Metode Tan-Triggs: gelap diangkat, bayangan dan noise dibuang, kontras disamakan. */
    private fun evenLight(gray: FloatArray): FloatArray {
        val g = FloatArray(N * N) { Math.pow(gray[it] / 255.0, 0.4).toFloat() }
        val fine = blur(g, 1f)
        val wide = blur(g, 4f)
        val d = FloatArray(N * N) { fine[it] - wide[it] }
        fun normalize(limit: Float) {
            var s = 0.0
            for (v in d) s += Math.pow(minOf(limit, kotlin.math.abs(v)).toDouble(), 0.2)
            val div = Math.pow(s / d.size, 5.0).toFloat() + 1e-9f
            for (i in d.indices) d[i] /= div
        }
        normalize(Float.MAX_VALUE)
        normalize(10f)
        for (i in d.indices) d[i] = 10f * kotlin.math.tanh(d[i] / 10f)
        return d
    }

    private fun lbp(img: FloatArray, radius: Int, threshold: Float, out: FloatArray, start: Int) {
        val r = radius
        val around = intArrayOf(-r * N - r, -r * N, -r * N + r, r, r * N + r, r * N, r * N - r, -r)
        for (y in r until N - r) for (x in r until N - r) {
            val i = y * N + x
            var bits = 0
            for (k in 0 until 8) if (img[i + around[k]] > img[i] + threshold) bits = bits or (1 shl k)
            val turned = ((bits shr 1) or (bits shl 7)) and 0xFF
            val code = if (Integer.bitCount(bits xor turned) <= 2) Integer.bitCount(bits) else 9
            out[start + code] += 1f
        }
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        var j = 0
        for (i in 1 until N) {
            var bit = N shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j or bit
            if (i < j) {
                re[i] = re[j].also { re[j] = re[i] }
                im[i] = im[j].also { im[j] = im[i] }
            }
        }
        var len = 2
        while (len <= N) {
            val step = -2.0 * Math.PI / len
            for (s in 0 until N step len) for (k in 0 until len / 2) {
                val c = kotlin.math.cos(step * k)
                val sn = kotlin.math.sin(step * k)
                val a = s + k
                val b = a + len / 2
                val xr = re[b] * c - im[b] * sn
                val xi = re[b] * sn + im[b] * c
                re[b] = re[a] - xr; im[b] = im[a] - xi
                re[a] += xr; im[a] += xi
            }
            len *= 2
        }
    }

    /** Spektrum frekuensi: seberapa rapat seratnya (6 pita) dan ke mana arahnya (12 sudut). */
    private fun spectrum(img: FloatArray, out: FloatArray, start: Int) {
        val mean = img.average()
        val re = Array(N) { y -> DoubleArray(N) { x -> img[y * N + x] - mean } }
        val im = Array(N) { DoubleArray(N) }
        for (y in 0 until N) fft(re[y], im[y])
        val cr = DoubleArray(N)
        val ci = DoubleArray(N)
        val edges = intArrayOf(2, 5, 9, 15, 24, 40, 64)
        for (x in 0 until N) {
            for (y in 0 until N) { cr[y] = re[y][x]; ci[y] = im[y][x] }
            fft(cr, ci)
            val fx = if (x < N / 2) x else x - N
            for (y in 0 until N) {
                val fy = if (y < N / 2) y else y - N
                val power = (cr[y] * cr[y] + ci[y] * ci[y]).toFloat()
                val radius = kotlin.math.hypot(fx.toDouble(), fy.toDouble())
                for (band in 0 until 6) if (radius >= edges[band] && radius < edges[band + 1]) out[start + band] += power
                if (radius >= 2 && radius < 48) {
                    var angle = kotlin.math.atan2(fy.toDouble(), fx.toDouble()) % Math.PI
                    if (angle < 0) angle += Math.PI
                    out[start + 6 + (angle / Math.PI * 12).toInt() % 12] += power
                }
            }
        }
    }

    /** Ciri serat motif yang tahan gelap, bayangan, dan putaran. */
    private fun grain(bitmap: Bitmap): FloatArray {
        val side = (minOf(bitmap.width, bitmap.height) * 0.7f).toInt().coerceAtLeast(1)
        val center = Bitmap.createBitmap(bitmap, (bitmap.width - side) / 2, (bitmap.height - side) / 2, side, side)
        val px = IntArray(N * N)
        smoothDownscale(center, N, N).getPixels(px, 0, N, 0, 0, N, N)
        val gray = FloatArray(N * N) {
            val p = px[it]
            (((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF)) / 3f
        }
        val even = evenLight(gray)
        // Rata-rata 2x2 meredam sisa bintik kamera sebelum pola dibaca.
        val soft = FloatArray(N * N) {
            val x = it % N
            val y = it / N
            val left = maxOf(x - 1, 0)
            val up = maxOf(y - 1, 0)
            (even[it] + even[y * N + left] + even[up * N + x] + even[up * N + left]) / 4f
        }
        val out = FloatArray(PARTS.sum())
        lbp(soft, 1, 0.15f, out, 0)
        lbp(soft, 3, 0.3f, out, 10)
        spectrum(even, out, 20)
        var start = 0
        for (size in PARTS) {
            var total = 0f
            for (i in start until start + size) total += out[i]
            if (total > 0f) for (i in start until start + size) out[i] /= total
            start += size
        }
        // Arah serat diputar ke arah terkuat, supaya foto miring 90 derajat tetap sama.
        val angles = out.copyOfRange(26, 38)
        var peak = 0
        for (i in angles.indices) if (angles[i] > angles[peak]) peak = i
        for (i in 0 until 12) out[26 + i] = angles[(i + peak) % 12]
        return out
    }

    /** Selisih dua ciri serat (rata-rata chi-square per bagian), 0 = sama, 1 = beda total. */
    private fun grainDistance(a: FloatArray, b: FloatArray): Float {
        var start = 0
        var sum = 0f
        for (size in PARTS) {
            for (i in start until start + size) {
                val s = a[i] + b[i]
                if (s > 0f) sum += (a[i] - b[i]) * (a[i] - b[i]) / s / 2f
            }
            start += size
        }
        return sum / PARTS.size
    }

    /** Untuk ukur warna & tekstur cukup versi kecil, supaya hemat memori saat database besar. */
    private fun decodeSmall(path: String): Bitmap? {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(path, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 800) sample *= 2
        return android.graphics.BitmapFactory.decodeFile(
            path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        )
    }

    fun findMatches(ctx: Context, bitmap: Bitmap, topN: Int = 3): List<Pair<MotifEntry, Int>> {
        // Foto sudah dipotong pengguna ke area motif; dicoba di 4 arah.
        val fixed = normalizeLight(bitmap)
        val views = listOf(
            ScanView(
                listOf(0, 90, 180, 270).flatMap { parse(embed(ctx, rotate(bitmap, it))) },
                meanLab(fixed),
                meanLab(bitmap),
                texture(fixed),
                grain(fixed)
            )
        )
        return loadAll(ctx)
            .map { m ->
                val refs = parse(m.hash)
                val photo = decodeSmall(m.photoFile)
                val refFixed = photo?.let { normalizeLight(it) }
                val refColor = refFixed?.let { meanLab(it) }
                val refRawColor = photo?.let { meanLab(it) }
                val refTexture = refFixed?.let { texture(it) } ?: 0.0
                val refGrain = refFixed?.let { grain(it) }
                val gap = views.minOf { v ->
                    val best = v.vectors.maxOfOrNull { q -> refs.maxOfOrNull { cosine(q, it) } ?: 0f } ?: 0f
                    val patternGap = 1f - best.coerceIn(0f, 1f)
                    if (refColor == null) return@minOf patternGap
                    val bothSolid = v.texture < SOLID_BELOW && refTexture < SOLID_BELOW
                    // Potongan "polos lawan bermotif" hanya kalau bedanya jelas. Satu batas
                    // saja membuat foto yang sama bisa jatuh di dua sisi dan kehilangan 20%.
                    val mismatch = minOf(v.texture, refTexture) < SOLID_BELOW &&
                        maxOf(v.texture, refTexture) > PATTERN_ABOVE
                    // Warna polos dibandingkan apa adanya: terang-gelapnya bagian dari warnanya.
                    val color = if (bothSolid) colorDistance(v.rawColor, refRawColor!!, true)
                        else colorDistance(v.color, refColor, false)
                    val grainGap = refGrain?.let { grainDistance(v.grain, it) } ?: 0f
                    // Warna polos: nilai dari warnanya saja. Selain itu pola dulu, warna
                    // mengurangi skor di atas toleransi 3 (pengaruh lampu).
                    if (bothSolid) color * 0.04f
                    else patternGap + grainGap * 0.45f + (color - 5f).coerceAtLeast(0f) * 0.02f +
                        (if (mismatch) 0.2f else 0f)
                }
                m to (gap.coerceAtMost(1f) * 1000).toInt()
            }
            .sortedBy { it.second }
            // Satu motif boleh punya banyak foto: tampilkan yang paling mirip saja per nama.
            .distinctBy { it.first.name.trim().lowercase() }
            .take(topN)
    }

    /** Warna rata-rata bagian tengah foto dalam CIELAB. */
    private fun meanLab(bitmap: Bitmap): DoubleArray {
        val side = (minOf(bitmap.width, bitmap.height) * 0.7f).toInt().coerceAtLeast(1)
        val center = Bitmap.createBitmap(bitmap, (bitmap.width - side) / 2, (bitmap.height - side) / 2, side, side)
        val lab = DoubleArray(3)
        androidx.core.graphics.ColorUtils.colorToLAB(smoothDownscale(center, 1, 1).getPixel(0, 0), lab)
        return lab
    }

    /** Selisih warna Lab. Untuk motif berpola, terang-gelap dibobot 0,7 (tergantung lampu). */
    private fun colorDistance(a: DoubleArray, b: DoubleArray, bothSolid: Boolean): Float {
        val dl = (a[0] - b[0]) * if (bothSolid) 1.0 else 0.3
        val da = a[1] - b[1]
        val db = a[2] - b[2]
        return kotlin.math.sqrt(dl * dl + da * da + db * db).toFloat()
    }

    /**
     * Tingkat tekstur: mendekati 0 = polos (piksel bersebelahan hampir sama). Dipakai beda antar tetangga (bukan sebaran
     * seluruh foto) supaya bayangan/gradasi lampu tidak membuat warna polos dianggap bermotif.
     * Terukur: serat kayu 2,7-3,3; polos mendekati 0.
     */
    private fun texture(bitmap: Bitmap): Double {
        val side = (minOf(bitmap.width, bitmap.height) * 0.7f).toInt().coerceAtLeast(1)
        val center = Bitmap.createBitmap(bitmap, (bitmap.width - side) / 2, (bitmap.height - side) / 2, side, side)
        val small = smoothDownscale(center, 64, 64)
        val pixels = IntArray(64 * 64)
        small.getPixels(pixels, 0, 64, 0, 0, 64, 64)
        val gray = pixels.map { (((it shr 16) and 0xFF) + ((it shr 8) and 0xFF) + (it and 0xFF)) / 3.0 }
        var diff = 0.0
        for (y in 0 until 63) for (x in 0 until 63) {
            val i = y * 64 + x
            diff += kotlin.math.abs(gray[i] - gray[i + 1]) + kotlin.math.abs(gray[i] - gray[i + 64])
        }
        return diff / (63 * 63 * 2)
    }

    private fun rotate(bitmap: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return bitmap
        val matrix = android.graphics.Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    /**
     * Perkecil bertahap (maksimal setengah per langkah). Sekali lompat dari ratusan
     * piksel ke ukuran kecil cuma mengambil sedikit sampel, sehingga detail hilang acak.
     */
    internal fun smoothDownscale(src: Bitmap, w: Int, h: Int): Bitmap {
        var current = src
        while (current.width / 2 >= w && current.height / 2 >= h) {
            current = Bitmap.createScaledBitmap(current, current.width / 2, current.height / 2, true)
        }
        return Bitmap.createScaledBitmap(current, w, h, true)
    }

    /** Jarak 0..1000 (lihat findMatches) menjadi persen kemiripan. */
    fun similarityPercent(distance: Int): Int = ((1000 - distance) / 10).coerceIn(0, 100)

    private var embedder: ImageEmbedder? = null

    private fun embedder(ctx: Context): ImageEmbedder = embedder ?: try {
        ImageEmbedder.createFromOptions(
            ctx.applicationContext,
            ImageEmbedder.ImageEmbedderOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("mobilenet_v3_large.tflite").build())
                .setL2Normalize(true)
                .build()
        ).also { embedder = it }
    } catch (e: LinkageError) {
        // Library native gagal dimuat jangan sampai mematikan service (fitur lain ikut mati).
        throw IllegalStateException("Model motif tidak bisa dimuat", e)
    }

    /**
     * Sampel memanjang dipecah jadi beberapa persegi (kiri, tengah, kanan) supaya
     * seratnya tidak gepeng saat masuk model. Disimpan sebagai "a,b,c|d,e,f".
     */
    @Synchronized
    private fun embed(ctx: Context, bitmap: Bitmap): String {
        val fixed = normalizeLight(bitmap)
        val w = fixed.width
        val h = fixed.height
        val side = minOf(w, h)
        val tiles = if (maxOf(w, h) < side * 1.3f) {
            val c = (side * 0.7f).toInt().coerceAtLeast(1)
            listOf(fixed, Bitmap.createBitmap(fixed, (w - c) / 2, (h - c) / 2, c, c))
        } else {
            listOf(0f, 0.5f, 1f).map { p ->
                Bitmap.createBitmap(fixed, ((w - side) * p).toInt(), ((h - side) * p).toInt(), side, side)
            }
        }
        return tiles.joinToString("|") { bmp ->
            val argb = bmp.copy(Bitmap.Config.ARGB_8888, false)
            embedder(ctx).embed(BitmapImageBuilder(argb).build())
                .embeddingResult().embeddings()[0].floatEmbedding().joinToString(",")
        }
    }

    private fun parse(value: String): List<FloatArray> = value.split("|").mapNotNull { part ->
        val nums = part.split(",").mapNotNull { it.toFloatOrNull() }
        if (nums.size < 2) null else nums.toFloatArray()
    }

    /** Vektor sudah dinormalisasi, jadi cosine = dot product. Format lama (panjang beda) = 0. */
    private fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var sum = 0f
        for (i in a.indices) sum += a[i] * b[i]
        return sum
    }
}
