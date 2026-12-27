package com.farhan.ohqtyscanner

import android.content.Context
import android.content.SharedPreferences
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

/** Login Supabase. Token disimpan terenkripsi; password tidak disimpan sama sekali. */
object DbAuth : Interceptor {
    private var prefs: SharedPreferences? = null
    private val client = OkHttpClient()

    fun init(ctx: Context) {
        if (prefs == null) prefs = ctx.applicationContext.getSharedPreferences("db_auth", Context.MODE_PRIVATE)
    }

    val email: String get() = prefs?.getString("email", "").orEmpty()

    fun logout() {
        prefs?.edit()?.clear()?.apply()
    }

    /** Panggil di thread latar. Hasil null = berhasil, selain itu pesan kesalahan. */
    fun login(mail: String, password: String): String? = try {
        val code = request("password", JSONObject().put("email", mail).put("password", password))
        if (code == 200) {
            prefs?.edit()?.putString("email", mail)?.apply()
            null
        } else if (code == 400) "Email atau password salah." else "Login gagal ($code)."
    } catch (_: Exception) {
        "Tidak bisa terhubung. Cek internet."
    }

    private fun request(grant: String, body: JSONObject): Int {
        val req = Request.Builder()
            .url("${MotifStore.SUPABASE_URL}/auth/v1/token?grant_type=$grant")
            .addHeader("apikey", MotifStore.SUPABASE_KEY)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(req).execute().use { res ->
            if (res.isSuccessful) {
                val json = JSONObject(res.body?.string().orEmpty())
                val p = prefs ?: return res.code
                SecureStore.put(p, "access", json.getString("access_token"))
                SecureStore.put(p, "refresh", json.getString("refresh_token"))
                p.edit().putLong("until", System.currentTimeMillis() + json.optLong("expires_in", 3600) * 1000).apply()
            }
            return res.code
        }
    }

    @Synchronized
    private fun token(): String? {
        val p = prefs ?: return null
        val refresh = SecureStore.get(p, "refresh")
        if (refresh.isEmpty()) return null
        if (System.currentTimeMillis() > p.getLong("until", 0L) - 60_000) {
            val code = try { request("refresh_token", JSONObject().put("refresh_token", refresh)) } catch (_: Exception) { 0 }
            if (code == 400 || code == 401) { logout(); return null } // sesi dicabut
            if (code != 200) return null
        }
        return SecureStore.get(p, "access").ifEmpty { null }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        // Membaca data tetap tanpa login; hanya tambah/ubah/hapus yang memakai akun.
        val access = if (original.method == "GET") null else token()
        return chain.proceed(
            if (access == null) original
            else original.newBuilder().header("Authorization", "Bearer $access").build()
        )
    }
}
