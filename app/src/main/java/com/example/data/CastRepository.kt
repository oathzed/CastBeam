package com.example.data

import com.example.data.local.CastHistoryDao
import com.example.data.local.CastHistoryEntity
import com.example.vlc.UrlProbeResult
import kotlinx.coroutines.flow.Flow

class CastRepository(private val dao: CastHistoryDao) {
    val allEntries: Flow<List<CastHistoryEntity>> = dao.observeAll()
    val recentEntries: Flow<List<CastHistoryEntity>> = dao.observeRecent()

    suspend fun recordStream(
        probe: UrlProbeResult,
        rendererName: String?,
        savedOverride: Boolean? = null
    ) {
        val existing = dao.getByUrl(probe.resolvedUrl) ?: dao.getByUrl(probe.originalUrl)
        val entity = CastHistoryEntity(
            id = existing?.id ?: 0L,
            url = probe.resolvedUrl.ifBlank { probe.originalUrl },
            title = probe.title.ifBlank { existing?.title ?: "Video Stream" },
            extension = probe.extension.ifBlank { existing?.extension.orEmpty() },
            contentType = probe.contentType ?: existing?.contentType,
            contentLengthBytes = probe.contentLengthBytes ?: existing?.contentLengthBytes,
            needsTranscode = probe.needsTranscode,
            isSaved = savedOverride ?: existing?.isSaved ?: false,
            lastRendererName = rendererName ?: existing?.lastRendererName,
            lastPositionMs = existing?.lastPositionMs ?: 0L,
            durationMs = existing?.durationMs ?: 0L,
            lastPlayedAtMs = System.currentTimeMillis()
        )
        dao.upsert(entity)
    }

    suspend fun toggleSaved(entry: CastHistoryEntity) {
        dao.setSaved(entry.id, !entry.isSaved)
    }

    suspend fun toggleSavedForUrl(probe: UrlProbeResult): Boolean {
        val existing = dao.getByUrl(probe.resolvedUrl) ?: dao.getByUrl(probe.originalUrl)
        return if (existing != null) {
            val newSaved = !existing.isSaved
            dao.setSaved(existing.id, newSaved)
            newSaved
        } else {
            recordStream(probe, rendererName = null, savedOverride = true)
            true
        }
    }

    suspend fun updateProgress(url: String, positionMs: Long, durationMs: Long) {
        if (url.isBlank()) return
        dao.updateProgressByUrl(
            url = url,
            positionMs = positionMs.coerceAtLeast(0L),
            durationMs = durationMs.coerceAtLeast(0L)
        )
    }

    suspend fun deleteEntry(id: Long) {
        dao.deleteById(id)
    }

    suspend fun clearUnsavedHistory() {
        dao.clearUnsavedHistory()
    }
}
