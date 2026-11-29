package com.dogecoding.android_embedded.inertia.components.replay

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.dogecoding.android_embedded.inertia.components.log.database.LogDbRecord
import com.dogecoding.android_embedded.inertia.components.replay.database.ReplayDatabase
import com.dogecoding.android_embedded.inertia.components.replay.database.ReplayFrameEntity
import com.dogecoding.android_embedded.inertia.components.replay.database.ReplaySessionEntity
import com.dogecoding.android_embedded.inertia.components.replay.export.ReplayExporter
import com.dogecoding.android_embedded.inertia.components.replay.model.FrameType
import com.dogecoding.android_embedded.inertia.components.replay.model.SurfaceDefinition
import com.dogecoding.android_embedded.inertia.components.surface.Surface
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

sealed class ReplayState {
    data object Idle : ReplayState()
    data class Recording(
        val sessionId: String,
        val bootId: Long,
        val elapsedMs: Long,
        val frameCount: Int
    ) : ReplayState()
    data object Disabled : ReplayState()
    data class Error(val message: String) : ReplayState()
}

class ReplayRecorder(
    context: Context,
    private val scope: CoroutineScope,
    private val config: ReplayConfig = ReplayConfig()
) {
    private val TAG = "ReplayRecorder"
    private val replayDao = ReplayDatabase.getDatabase(context).replayDao()
    private val gson = Gson()

    val exporter: ReplayExporter by lazy {
        ReplayExporter(context)
    }

    fun getAllSessions(): kotlinx.coroutines.flow.Flow<List<ReplaySessionEntity>> = replayDao.getAllSessions()
    fun isRecordingActive(): Boolean = isRecording

    private val _state = MutableStateFlow<ReplayState>(ReplayState.Idle)
    val state: StateFlow<ReplayState> = _state.asStateFlow()

    @Volatile
    private var isRecording = false

    @Volatile
    private var currentSessionId: String? = null

    @Volatile
    private var currentBootId: Long = 0L

    @Volatile
    private var sessionStartElapsedRealtime: Long = 0L

    @Volatile
    private var sessionStartUtc: Long = 0L

    private val frameQueue = Channel<ReplayFrameEntity>(capacity = config.channelCapacity)
    private var batchWorkerJob: Job? = null

    private val totalFrameCounter = AtomicInteger(0)
    private val surfaceFrameCounter = AtomicInteger(0)
    private val logFrameCounter = AtomicInteger(0)

    private val surfaceLastWrittenHash = ConcurrentHashMap<Int, Int>()
    private val surfaceLastWrittenTime = ConcurrentHashMap<Int, Long>()

    init {
        startBatchWorker()
        recoverUnclosedSessions()
    }

    private fun startBatchWorker() {
        batchWorkerJob = scope.launch(Dispatchers.IO) {
            val batch = ArrayList<ReplayFrameEntity>(config.maxBatchSize)
            while (isActive) {
                var item = frameQueue.tryReceive().getOrNull()
                if (item == null && batch.isEmpty()) {
                    delay(config.batchDrainIntervalMs)
                    continue
                }

                while (item != null && batch.size < config.maxBatchSize) {
                    batch.add(item)
                    item = frameQueue.tryReceive().getOrNull()
                }

                if (batch.isNotEmpty()) {
                    try {
                        replayDao.insertFrames(batch)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error inserting replay frame batch: ${e.message}", e)
                    }
                    batch.clear()
                }
            }
        }
    }

    private fun recoverUnclosedSessions() {
        scope.launch(Dispatchers.IO) {
            try {
                val unclosed = replayDao.getUnclosedSessions()
                for (session in unclosed) {
                    val maxOffset = replayDao.getMaxOffsetForSession(session.sessionId) ?: session.durationMs
                    val count = replayDao.getFrameCountForSession(session.sessionId)
                    if (maxOffset < 1500L || count < 15) {
                        Log.i(TAG, "Discarding unclosed negligible session ${session.sessionId} during recovery (duration=${maxOffset}ms, frames=$count)")
                        replayDao.deleteFramesForSession(session.sessionId)
                        replayDao.deleteSession(session.sessionId)
                        continue
                    }
                    val updated = session.copy(
                        endUtcMillis = session.startUtcMillis + maxOffset,
                        durationMs = maxOffset,
                        frameCount = count,
                        isCompleted = true
                    )
                    replayDao.updateSession(updated)
                    Log.i(TAG, "Recovered unclosed replay session ${session.sessionId} with duration ${maxOffset}ms")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error during unclosed replay session recovery: ${e.message}")
            }
        }
    }

    fun startSession(
        bootId: Long,
        surfaceDefinitions: List<SurfaceDefinition>
    ) {
        if (_state.value == ReplayState.Disabled) {
            Log.d(TAG, "Cannot start session: recorder is disabled")
            return
        }
        if (isRecording) {
            stopSession()
        }

        val startUtc = System.currentTimeMillis()
        val startElapsed = SystemClock.elapsedRealtime()

        val timeZone = TimeZone.getDefault()
        val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).apply {
            this.timeZone = timeZone
        }
        val dateFileFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            this.timeZone = timeZone
        }

        val startLocalIso = isoFormat.format(Date(startUtc))
        val sessionId = "${dateFileFormat.format(Date(startUtc))}_boot$bootId"

        currentSessionId = sessionId
        currentBootId = bootId
        sessionStartUtc = startUtc
        sessionStartElapsedRealtime = startElapsed

        totalFrameCounter.set(0)
        surfaceFrameCounter.set(0)
        logFrameCounter.set(0)

        surfaceLastWrittenHash.clear()
        surfaceLastWrittenTime.clear()

        isRecording = true
        _state.value = ReplayState.Recording(sessionId, bootId, 0L, 0)

        val defsJson = gson.toJson(surfaceDefinitions)

        scope.launch(Dispatchers.IO) {
            val session = ReplaySessionEntity(
                sessionId = sessionId,
                bootId = bootId,
                startUtcMillis = startUtc,
                endUtcMillis = startUtc,
                durationMs = 0L,
                startLocalIso = startLocalIso,
                timezoneId = timeZone.id,
                timezoneOffsetMinutes = timeZone.getOffset(startUtc) / (60 * 1000),
                surfaceDefinitionsJson = defsJson,
                frameCount = 0,
                surfaceCount = 0,
                logCount = 0,
                isCompleted = false,
                isSynced = false
            )
            replayDao.insertSession(session)
            Log.i(TAG, "Started replay session: $sessionId (bootId=$bootId)")
        }
    }

    @OptIn(ExperimentalUnsignedTypes::class)
    fun recordSurface(surfaceId: Int, surface: Surface) {
        if (!isRecording) return
        val sessionId = currentSessionId ?: return

        val nowElapsed = SystemClock.elapsedRealtime()
        val offsetMs = (nowElapsed - sessionStartElapsedRealtime).coerceAtLeast(0L)

        val currentHash = surface.getHash()
        val lastHash = surfaceLastWrittenHash[surfaceId]
        val lastTime = surfaceLastWrittenTime[surfaceId] ?: -1L

        val hasChanged = lastHash == null || lastHash != currentHash
        val isExpired = (offsetMs - lastTime) >= config.heartbeatIntervalMs

        if (!hasChanged && !isExpired) {
            return
        }

        surfaceLastWrittenHash[surfaceId] = currentHash
        surfaceLastWrittenTime[surfaceId] = offsetMs

        val rawArray = surface.getAsArray()
        val payload = ByteBuffer.allocate(4 + rawArray.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(surfaceId)
            .apply {
                for (b in rawArray) {
                    put(b.toByte())
                }
            }
            .array()

        val frame = ReplayFrameEntity(
            sessionId = sessionId,
            offsetMs = offsetMs,
            frameType = FrameType.SURFACE.code,
            payload = payload
        )

        val total = totalFrameCounter.incrementAndGet()
        surfaceFrameCounter.incrementAndGet()
        frameQueue.trySend(frame)

        _state.value = ReplayState.Recording(sessionId, currentBootId, offsetMs, total)
    }

    fun recordLog(log: LogDbRecord) {
        if (!isRecording) return
        val sessionId = currentSessionId ?: return

        val nowElapsed = SystemClock.elapsedRealtime()
        val offsetMs = (nowElapsed - sessionStartElapsedRealtime).coerceAtLeast(0L)

        val payload = ByteBuffer.allocate(4 + 1 + 1 + 1 + 1 + 8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(log.tag.toInt())
            .put(log.instance.toByte())
            .put(log.type.toByte())
            .put(log.code.toByte())
            .put(log.value.toByte())
            .putLong(log.uptimeMillis)
            .array()

        val frame = ReplayFrameEntity(
            sessionId = sessionId,
            offsetMs = offsetMs,
            frameType = FrameType.LOG_RECORD.code,
            payload = payload
        )

        val total = totalFrameCounter.incrementAndGet()
        logFrameCounter.incrementAndGet()
        frameQueue.trySend(frame)

        _state.value = ReplayState.Recording(sessionId, currentBootId, offsetMs, total)
    }

    fun recordEvent(eventCode: Byte, message: String) {
        if (!isRecording) return
        val sessionId = currentSessionId ?: return

        val nowElapsed = SystemClock.elapsedRealtime()
        val offsetMs = (nowElapsed - sessionStartElapsedRealtime).coerceAtLeast(0L)

        val msgBytes = message.toByteArray(Charsets.UTF_8)
        val payload = ByteBuffer.allocate(1 + msgBytes.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(eventCode)
            .put(msgBytes)
            .array()

        val frame = ReplayFrameEntity(
            sessionId = sessionId,
            offsetMs = offsetMs,
            frameType = FrameType.EVENT.code,
            payload = payload
        )

        val total = totalFrameCounter.incrementAndGet()
        frameQueue.trySend(frame)

        _state.value = ReplayState.Recording(sessionId, currentBootId, offsetMs, total)
    }

    fun stopSession() {
        if (!isRecording) return
        isRecording = false

        val sessionId = currentSessionId ?: return
        currentSessionId = null
        val nowElapsed = SystemClock.elapsedRealtime()
        val durationMs = (nowElapsed - sessionStartElapsedRealtime).coerceAtLeast(0L)
        val endUtc = sessionStartUtc + durationMs

        val totalFrames = totalFrameCounter.get()
        val surfaceFrames = surfaceFrameCounter.get()
        val logFrames = logFrameCounter.get()

        _state.value = ReplayState.Idle

        scope.launch(Dispatchers.IO) {
            // Drain any pending frames in queue before finalizing/discarding
            val remaining = mutableListOf<ReplayFrameEntity>()
            var item = frameQueue.tryReceive().getOrNull()
            while (item != null) {
                remaining.add(item)
                item = frameQueue.tryReceive().getOrNull()
            }
            if (remaining.isNotEmpty()) {
                try {
                    replayDao.insertFrames(remaining)
                } catch (e: Exception) {
                    Log.e(TAG, "Error inserting final frames: ${e.message}", e)
                }
            }

            val isNegligible = durationMs < 1500L || (durationMs < 3000L && surfaceFrames < 15)
            if (isNegligible) {
                Log.i(TAG, "Discarding negligible/handshake replay session $sessionId (duration=${durationMs}ms, frames=$totalFrames, surfaces=$surfaceFrames)")
                replayDao.deleteFramesForSession(sessionId)
                replayDao.deleteSession(sessionId)
                return@launch
            }
            val existing = replayDao.getSession(sessionId)
            if (existing != null) {
                val finalCount = replayDao.getFrameCountForSession(sessionId)
                val updated = existing.copy(
                    endUtcMillis = endUtc,
                    durationMs = durationMs,
                    frameCount = if (finalCount > 0) finalCount else totalFrames,
                    surfaceCount = surfaceFrames,
                    logCount = logFrames,
                    isCompleted = true
                )
                replayDao.updateSession(updated)
                Log.i(TAG, "Closed replay session $sessionId (duration=${durationMs}ms, frames=${updated.frameCount})")
            }
        }
    }

    fun setDisabled(disabled: Boolean) {
        if (disabled && isRecording) {
            stopSession()
        }
        _state.value = if (disabled) ReplayState.Disabled else ReplayState.Idle
    }
}
