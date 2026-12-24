package com.example.browser

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class BrowserHistoryEntry(
    val url: String,
    val title: String,
    val visitedAtMs: Long = System.currentTimeMillis()
) {
    val displayHost: String
        get() = runCatching {
            val host = Uri.parse(url).host.orEmpty().lowercase(Locale.US)
            host.removePrefix("www.")
        }.getOrDefault("").ifBlank { url }

    val displayTitle: String
        get() = title.trim().ifBlank { displayHost }
}

object BrowserHistoryStore {

    private const val MAX_HISTORY_ENTRIES = 120

    fun recordVisit(
        existing: List<BrowserHistoryEntry>,
        url: String,
        title: String,
        visitedAtMs: Long = System.currentTimeMillis()
    ): List<BrowserHistoryEntry> {
        val cleanUrl = url.trim()
        if (!BrowserBookmarkStore.isValidWebUrl(cleanUrl)) return existing
        val key = BrowserBookmarkStore.normalizedKey(cleanUrl)
        val cleanTitle = title.trim()

        val previous = existing.firstOrNull {
            BrowserBookmarkStore.normalizedKey(it.url) == key
        }
        val resolvedTitle = when {
            cleanTitle.isNotBlank() -> cleanTitle
            previous != null && previous.title.isNotBlank() -> previous.title
            else -> ""
        }

        // Keep top entry timestamp stable if merely enriching its title right after page load
        val topIsSame = existing.firstOrNull()?.let {
            BrowserBookmarkStore.normalizedKey(it.url) == key
        } == true
        val effectiveTimestamp = if (topIsSame && previous != null && (visitedAtMs - previous.visitedAtMs) < 15_000L) {
            previous.visitedAtMs
        } else {
            visitedAtMs
        }

        val updatedEntry = BrowserHistoryEntry(
            url = cleanUrl,
            title = resolvedTitle,
            visitedAtMs = effectiveTimestamp
        )

        val remaining = existing.filterNot {
            BrowserBookmarkStore.normalizedKey(it.url) == key
        }
        return (listOf(updatedEntry) + remaining).take(MAX_HISTORY_ENTRIES)
    }

    fun encode(entries: List<BrowserHistoryEntry>): String {
        val arr = JSONArray()
        entries.take(MAX_HISTORY_ENTRIES).forEach { entry ->
            arr.put(
                JSONObject()
                    .put("url", entry.url)
                    .put("title", entry.title)
                    .put("visitedAtMs", entry.visitedAtMs)
            )
        }
        return arr.toString()
    }

    fun decode(raw: String?): List<BrowserHistoryEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val result = mutableListOf<BrowserHistoryEntry>()
            val seen = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("url").trim()
                if (!BrowserBookmarkStore.isValidWebUrl(url)) continue
                val key = BrowserBookmarkStore.normalizedKey(url)
                if (!seen.add(key)) continue
                val title = obj.optString("title").trim()
                val visitedAtMs = obj.optLong("visitedAtMs", System.currentTimeMillis())
                result.add(
                    BrowserHistoryEntry(
                        url = url,
                        title = title,
                        visitedAtMs = visitedAtMs
                    )
                )
            }
            result.sortedByDescending { it.visitedAtMs }.take(MAX_HISTORY_ENTRIES)
        }.getOrDefault(emptyList())
    }
}
