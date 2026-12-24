package com.example.browser

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

data class BrowserTabState(
    val id: String,
    val url: String = "",
    val title: String = "",
    val createdAtMs: Long = System.currentTimeMillis()
) {
    val displayHost: String
        get() = if (url.isBlank()) {
            ""
        } else {
            runCatching {
                Uri.parse(url).host.orEmpty().lowercase(Locale.US).removePrefix("www.")
            }.getOrDefault("").ifBlank { url }
        }

    val displayTitle: String
        get() = when {
            title.trim().isNotBlank() -> title.trim()
            displayHost.isNotBlank() -> displayHost
            else -> "New Tab"
        }
}

object BrowserTabStore {
    const val DEFAULT_TAB_ID = "tab-default-1"
    private const val MAX_TABS = 40

    fun newTabId(): String = UUID.randomUUID().toString()

    fun encode(tabs: List<BrowserTabState>, activeTabId: String?): String {
        val arr = JSONArray()
        tabs.take(MAX_TABS).forEach { tab ->
            arr.put(
                JSONObject()
                    .put("id", tab.id)
                    .put("url", tab.url)
                    .put("title", tab.title)
                    .put("createdAtMs", tab.createdAtMs)
            )
        }
        return JSONObject()
            .put("activeTabId", activeTabId.orEmpty())
            .put("tabs", arr)
            .toString()
    }

    fun decode(raw: String?): Pair<List<BrowserTabState>, String?> {
        if (raw.isNullOrBlank()) return emptyList<BrowserTabState>() to null
        return runCatching {
            val root = JSONObject(raw)
            val activeId = root.optString("activeTabId").trim().takeIf { it.isNotEmpty() }
            val arr = root.optJSONArray("tabs") ?: JSONArray()
            val list = mutableListOf<BrowserTabState>()
            val seenIds = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                if (id.isEmpty() || !seenIds.add(id)) continue
                val rawUrl = obj.optString("url").trim()
                val url = if (rawUrl.isBlank() || BrowserBookmarkStore.isValidWebUrl(rawUrl)) rawUrl else ""
                val title = obj.optString("title").trim()
                val createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis())
                list.add(
                    BrowserTabState(
                        id = id,
                        url = url,
                        title = title,
                        createdAtMs = createdAtMs
                    )
                )
            }
            val resolvedActiveId = activeId?.takeIf { id -> list.any { it.id == id } }
                ?: list.firstOrNull()?.id
            list.take(MAX_TABS) to resolvedActiveId
        }.getOrDefault(emptyList<BrowserTabState>() to null)
    }
}
