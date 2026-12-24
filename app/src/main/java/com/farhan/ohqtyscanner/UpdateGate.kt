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
    fun refresh(ctx: Context, done: () -> Unit = {}) {
        val app = ctx.applicationContext
        Thread {
            try {
                val request = Request.Builder().url("$STATUS_URL?t=${System.currentTimeMillis()}").build()
                http.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        val json = JSONObject(response.body?.string().orEmpty())
                        prefs(app).edit()
                            .putBoolean("maintenance", json.optBoolean("maintenance", false))
                            .putLong("latest", json.optLong("versi_terbaru", 0))
                            .putString("link", json.optString("link").ifBlank { DEFAULT_LINK })
                            .putString("pesan", json.optString("pesan").ifBlank { null })
                            .apply()
                    }
                }
            } catch (_: Exception) {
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
