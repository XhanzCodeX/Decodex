package com.farhan.ohqtyscanner

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.content.pm.PackageInfoCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Saklar maintenance/update yang dikendalikan lewat file update.json di branch main.
 * Kalau tidak ada internet atau filenya tidak ada, status terakhir yang diketahui dipakai.
 */
object UpdateGate {
    private const val STATUS_URL =
        "https://raw.githubusercontent.com/XhanzCodeX/OHQty-Scanner/main/update.json"
    private const val DEFAULT_LINK = "https://github.com/XhanzCodeX/OHQty-Scanner/releases/latest"

    data class Block(val title: String, val message: String, val canUpdate: Boolean, val link: String)

    // Lewat API GitHub perubahan terbaca jauh lebih cepat daripada raw (cache ±5 menit),
    // tapi dibatasi 60x per jam, jadi hanya dipakai saat tombol Cek Status ditekan.
    private const val API_URL =
        "https://api.github.com/repos/XhanzCodeX/OHQty-Scanner/contents/update.json?ref=main"

    /** Alasan pengecekan terakhir gagal; null kalau berhasil. */
    @Volatile var lastError: String? = null
        private set

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("update_gate", Context.MODE_PRIVATE)

    fun installedVersion(ctx: Context): Long =
        PackageInfoCompat.getLongVersionCode(ctx.packageManager.getPackageInfo(ctx.packageName, 0))

    fun latestVersion(ctx: Context): Long = prefs(ctx).getLong("latest", 0)

    /** null = aplikasi boleh dipakai. */
    fun current(ctx: Context): Block? {
        val p = prefs(ctx)
        val link = p.getString("link", null) ?: DEFAULT_LINK
        val custom = p.getString("pesan", null)
        return when {
            p.getBoolean("maintenance", false) -> Block(
                "Maintenance", custom ?: "Aplikasi sedang dalam perbaikan.\nMohon tunggu sampai selesai.", false, link
            )
            p.getLong("latest", 0) > installedVersion(ctx) -> Block(
                "Maintenance Sudah Selesai", "Silakan update aplikasinya untuk melanjutkan.", true, link
            )
            else -> null
        }
    }

    /** Ambil status terbaru di latar; [done] dipanggil di thread utama. */
    fun refresh(ctx: Context, manual: Boolean = false, done: () -> Unit = {}) {
        val app = ctx.applicationContext
        // Baru saja dapat data segar dari API: jangan ditimpa cache raw yang masih lama.
        if (!manual && System.currentTimeMillis() - prefs(app).getLong("fresh_at", 0) in 0 until 6 * 60_000) {
            Handler(Looper.getMainLooper()).post(done)
            return
        }
        Thread {
            try {
                fun download(url: String, accept: String): Pair<Int, String> {
                    val request = Request.Builder().url(url).header("Accept", accept)
                        .header("Cache-Control", "no-cache").build()
                    return http.newCall(request).execute().use { it.code to it.body?.string().orEmpty() }
                }
                var result = if (manual) download(API_URL, "application/vnd.github.raw+json") else null
                val fromApi = result?.first == 200
                if (result == null || result.first != 200) {
                    result = download("$STATUS_URL?t=${System.currentTimeMillis()}", "*/*")
                }
                val (code, text) = result
                if (code == 404) {
                    // File dihapus / repo tidak publik: jangan biarkan semua HP terkunci selamanya.
                    prefs(app).edit().remove("maintenance").remove("latest").remove("pesan").apply()
                    lastError = "update.json tidak ditemukan di GitHub."
                } else if (code != 200) lastError = "update.json tidak bisa dibaca (kode $code)"
                else {
                        val json = try { JSONObject(text) } catch (_: Exception) {
                            throw IllegalStateException("Isi update.json salah format. Cek tanda kutip dan koma.")
                        }
                        prefs(app).edit()
                            .putBoolean("maintenance", json.optBoolean("maintenance", false))
                            .putLong("latest", json.optLong("versi_terbaru", 0))
                            .putString("link", json.optString("link").ifBlank { DEFAULT_LINK })
                            .putString("pesan", json.optString("pesan").ifBlank { null })
                            .putLong("fresh_at", if (fromApi) System.currentTimeMillis() else 0)
                            .apply()
                        lastError = null
                }
            } catch (e: IllegalStateException) {
                lastError = e.message
            } catch (_: Exception) {
                lastError = "Tidak bisa menghubungi GitHub. Cek internet."
                // Offline atau JSON salah ketik: pertahankan status terakhir.
            }
            Handler(Looper.getMainLooper()).post(done)
        }.start()
    }

    fun openLink(ctx: Context, link: String) {
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            android.widget.Toast.makeText(ctx, link, android.widget.Toast.LENGTH_LONG).show()
        }
    }
}
