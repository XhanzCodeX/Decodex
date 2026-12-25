package com.farhan.ohqtyscanner

import okhttp3.Interceptor
import okhttp3.Response

/** Server AI kadang penuh (429/500/503): coba lagi, lalu untuk Gemini pindah ke model cadangan. */
object AiRetry : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        var response = chain.proceed(request)
        var attempt = 0
        while (response.code in listOf(429, 500, 502, 503) && attempt < 3) {
            attempt++
            response.close()
            try { Thread.sleep(1200L * attempt) } catch (_: InterruptedException) {}
            val url = request.url.toString()
            if (attempt >= 2 && url.contains("generativelanguage.googleapis.com")) {
                val backup = url.replace(Regex("/models/[^/:]+:"), "/models/gemini-3.5-flash-lite:")
                request = request.newBuilder().url(backup).build()
            }
            response = chain.proceed(request)
        }
        return response
    }
}
