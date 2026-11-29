package com.dogecoding.android_embedded.inertia.components.replay.database

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "replay_frames",
    foreignKeys = [
        ForeignKey(
            entity = ReplaySessionEntity::class,
            parentColumns = ["sessionId"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["sessionId", "offsetMs"]),
        Index(value = ["sessionId", "frameType"])
    ]
)
data class ReplayFrameEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: String,
    val offsetMs: Long,
    val frameType: Byte,
    val payload: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as ReplayFrameEntity

        if (id != other.id) return false
        if (sessionId != other.sessionId) return false
        if (offsetMs != other.offsetMs) return false
        if (frameType != other.frameType) return false
        if (!payload.contentEquals(other.payload)) return false

        return true
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + sessionId.hashCode()
        result = 31 * result + offsetMs.hashCode()
        result = 31 * result + frameType.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }
}
