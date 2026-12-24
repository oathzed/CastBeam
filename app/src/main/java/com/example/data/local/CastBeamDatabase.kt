package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(entities = [CastHistoryEntity::class], version = 1, exportSchema = false)
abstract class CastBeamDatabase : RoomDatabase() {
    abstract fun castHistoryDao(): CastHistoryDao

    companion object {
        @Volatile
        private var INSTANCE: CastBeamDatabase? = null

        fun getInstance(context: Context): CastBeamDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    CastBeamDatabase::class.java,
                    "castbeam.db"
                ).fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
