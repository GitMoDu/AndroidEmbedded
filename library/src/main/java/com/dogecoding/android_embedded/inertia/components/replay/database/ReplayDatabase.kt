package com.dogecoding.android_embedded.inertia.components.replay.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [ReplaySessionEntity::class, ReplayFrameEntity::class],
    version = 1,
    exportSchema = false
)
abstract class ReplayDatabase : RoomDatabase() {
    abstract fun replayDao(): ReplayDao

    companion object {
        private const val DATABASE_NAME = "inertia_replay_database"

        @Volatile
        private var INSTANCE: ReplayDatabase? = null

        fun getDatabase(context: Context): ReplayDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: try {
                    val db = buildDatabase(context)
                    db.openHelper.writableDatabase
                    db
                } catch (e: Exception) {
                    context.deleteDatabase(DATABASE_NAME)
                    buildDatabase(context)
                }.also {
                    INSTANCE = it
                }
            }
        }

        private fun buildDatabase(context: Context): ReplayDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                ReplayDatabase::class.java,
                DATABASE_NAME
            )
                .fallbackToDestructiveMigration(dropAllTables = true)
                .build()
        }
    }
}
