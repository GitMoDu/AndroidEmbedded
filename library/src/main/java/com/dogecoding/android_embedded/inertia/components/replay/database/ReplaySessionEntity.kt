package com.dogecoding.android_embedded.inertia.components.replay.database

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "replay_sessions")
data class ReplaySessionEntity(
    @PrimaryKey val sessionId: String,
    val bootId: Long,
    val startUtcMillis: Long,
    val endUtcMillis: Long,
    val durationMs: Long,
    val startLocalIso: String,
    val timezoneId: String,
    val timezoneOffsetMinutes: Int,
    val surfaceDefinitionsJson: String,
    val frameCount: Int = 0,
    val surfaceCount: Int = 0,
    val logCount: Int = 0,
    val isCompleted: Boolean = false,
    val isSynced: Boolean = false
)
