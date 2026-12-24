package com.example.browser

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class BrowserBookmark(
    val url: String,
    val title: String,
    val savedAtMs: Long = System.currentTimeMillis()
) {
    val displayHost: String
        get() = runCatching {
            val host = Uri.parse(url).host.orEmpty().lowercase(Locale.US)
            host.removePrefix("www.")
        }.getOrDefault("").ifBlank { url }

    val displayTitle: String
        get() = title.trim().ifBlank { displayHost }
}

object BrowserBookmarkStore {

    fun normalizedKey(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) return ""
        return runCatching {
            val uri = Uri.parse(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
            val host = uri.host?.lowercase(Locale.US).orEmpty()
            val path = uri.path?.trimEnd('/').orEmpty()
            val query = uri.encodedQuery?.let { "?$it" }.orEmpty()
            if (scheme.isNotBlank() && host.isNotBlank()) {
                "$scheme://$host$path$query"
            } else {
                trimmed.trimEnd('/').lowercase(Locale.US)
            }
        }.getOrElse { trimmed.trimEnd('/').lowercase(Locale.US) }
    }

    fun isValidWebUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) return false
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
        return (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
    }

    fun encode(bookmarks: List<BrowserBookmark>): String {
        val arr = JSONArray()
        bookmarks.forEach { bookmark ->
            arr.put(
                JSONObject()
                    .put("url", bookmark.url)
                    .put("title", bookmark.title)
                    .put("savedAtMs", bookmark.savedAtMs)
            )
        }
        return arr.toString()
    }

    fun decode(raw: String?): List<BrowserBookmark> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val result = mutableListOf<BrowserBookmark>()
            val seen = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("url").trim()
                if (!isValidWebUrl(url)) continue
                val key = normalizedKey(url)
                if (!seen.add(key)) continue
                val title = obj.optString("title").trim()
                val savedAtMs = obj.optLong("savedAtMs", System.currentTimeMillis())
                result.add(
                    BrowserBookmark(
                        url = url,
                        title = title,
                        savedAtMs = savedAtMs
                    )
                )
            }
            result
        }.getOrDefault(emptyList())
    }
}
