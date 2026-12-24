package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface CastHistoryDao {
    @Query("SELECT * FROM cast_history ORDER BY isSaved DESC, lastPlayedAtMs DESC")
    fun observeAll(): Flow<List<CastHistoryEntity>>

    @Query("SELECT * FROM cast_history ORDER BY lastPlayedAtMs DESC LIMIT 6")
    fun observeRecent(): Flow<List<CastHistoryEntity>>

    @Query("SELECT * FROM cast_history WHERE url = :url LIMIT 1")
    suspend fun getByUrl(url: String): CastHistoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: CastHistoryEntity): Long

    @Query("UPDATE cast_history SET isSaved = :saved WHERE id = :id")
    suspend fun setSaved(id: Long, saved: Boolean)

    @Query("UPDATE cast_history SET isSaved = :saved WHERE url = :url")
    suspend fun setSavedByUrl(url: String, saved: Boolean)

    @Query(
        """
        UPDATE cast_history
        SET lastPositionMs = :positionMs,
            durationMs = CASE WHEN :durationMs > 0 THEN :durationMs ELSE durationMs END
        WHERE url = :url
        """
    )
    suspend fun updateProgressByUrl(url: String, positionMs: Long, durationMs: Long)

    @Query("DELETE FROM cast_history WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM cast_history WHERE isSaved = 0")
    suspend fun clearUnsavedHistory()
}
