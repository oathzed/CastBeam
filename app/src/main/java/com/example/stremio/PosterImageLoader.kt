package com.example.stremio

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

object PosterImageLoader {

    private val cache = object : LruCache<String, Bitmap>(16 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    suspend fun load(url: String?, targetWidthPx: Int = 220): Bitmap? {
        if (url.isNullOrBlank()) return null
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return null
        cache.get(url)?.let { return it }

        return withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder().url(url).build()
                StremioClient.httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching null
                    val bytes = resp.body?.bytes() ?: return@runCatching null
                    if (bytes.isEmpty() || bytes.size > 4 * 1024 * 1024) return@runCatching null

                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= targetWidthPx) {
                        sample *= 2
                    }
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    if (bmp != null) {
                        cache.put(url, bmp)
                    }
                    bmp
                }
            }.getOrNull()
        }
    }
}
