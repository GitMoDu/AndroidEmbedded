package com.dogecoding.android_embedded.inertia.components.replay.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ReplayDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSession(session: ReplaySessionEntity)

    @Update
    suspend fun updateSession(session: ReplaySessionEntity)

    @Query("SELECT * FROM replay_sessions ORDER BY startUtcMillis DESC")
    fun getAllSessions(): Flow<List<ReplaySessionEntity>>

    @Query("SELECT * FROM replay_sessions WHERE sessionId = :sessionId LIMIT 1")
    suspend fun getSession(sessionId: String): ReplaySessionEntity?

    @Query("SELECT * FROM replay_sessions WHERE isCompleted = 0")
    suspend fun getUnclosedSessions(): List<ReplaySessionEntity>

    @Query("SELECT * FROM replay_sessions WHERE isSynced = 0 AND isCompleted = 1")
    suspend fun getUnsyncedCompletedSessions(): List<ReplaySessionEntity>

    @Query("UPDATE replay_sessions SET isSynced = 1 WHERE sessionId = :sessionId")
    suspend fun markSessionSynced(sessionId: String)

    @Query("DELETE FROM replay_sessions WHERE sessionId = :sessionId")
    suspend fun deleteSession(sessionId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFrame(frame: ReplayFrameEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFrames(frames: List<ReplayFrameEntity>)

    @Query("SELECT * FROM replay_frames WHERE sessionId = :sessionId ORDER BY offsetMs ASC")
    suspend fun getFramesForSession(sessionId: String): List<ReplayFrameEntity>

    @Query("SELECT MAX(offsetMs) FROM replay_frames WHERE sessionId = :sessionId")
    suspend fun getMaxOffsetForSession(sessionId: String): Long?

    @Query("SELECT COUNT(*) FROM replay_frames WHERE sessionId = :sessionId")
    suspend fun getFrameCountForSession(sessionId: String): Int

    @Query("DELETE FROM replay_frames WHERE sessionId = :sessionId")
    suspend fun deleteFramesForSession(sessionId: String)
}
