package com.example.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "cast_history",
    indices = [Index(value = ["url"], unique = true)]
)
data class CastHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val url: String,
    val title: String,
    val extension: String,
    val contentType: String? = null,
    val contentLengthBytes: Long? = null,
    val needsTranscode: Boolean = false,
    val isSaved: Boolean = false,
    val lastRendererName: String? = null,
    val lastPositionMs: Long = 0L,
    val durationMs: Long = 0L,
    val lastPlayedAtMs: Long = System.currentTimeMillis()
)
