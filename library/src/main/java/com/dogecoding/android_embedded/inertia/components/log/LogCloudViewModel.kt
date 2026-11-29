package com.dogecoding.android_embedded.inertia.components.log

import android.app.Application
import android.util.Log
import androidx.lifecycle.viewModelScope
import com.dogecoding.android_components.cloud.CloudStorageViewModel
import com.dogecoding.android_components.cloud.preferences.CloudPreferences
import com.dogecoding.android_embedded.R
import com.dogecoding.android_embedded.inertia.components.log.database.LogDatabase
import com.dogecoding.android_embedded.inertia.components.log.database.LogDbRecord
import com.dogecoding.android_embedded.inertia.components.replay.database.ReplayDatabase
import com.dogecoding.android_embedded.inertia.components.replay.export.ReplayExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.StringBuilder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.collections.iterator

class LogCloudViewModel(application: Application) : CloudStorageViewModel(application) {

    private val logDao = LogDatabase.getDatabase(application).logDao()
    private val replayDao = ReplayDatabase.getDatabase(application).replayDao()
    private val replayExporter = ReplayExporter(application)

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private val _syncCount = MutableStateFlow(0)
    val syncCount: StateFlow<Int> = _syncCount.asStateFlow()

    private val _syncFinishedEvent = MutableSharedFlow<Boolean>()
    val syncFinishedEvent: SharedFlow<Boolean> = _syncFinishedEvent.asSharedFlow()

    companion object {
        const val LOG_SUB_PATH = "Log"
        const val REPLAYS_SUB_PATH = "Replays"
        const val RECORDINGS_SUB_PATH = "Recordings"
    }

    override fun getRootName(): String {
        return getApplication<Application>().getString(R.string.app_name)
    }

    override fun getSubPath(): String = LOG_SUB_PATH

    override fun getSubPaths(): List<String> = listOf(LOG_SUB_PATH, REPLAYS_SUB_PATH)

    fun getLogsFolderPath(): String = "${getRootName()}/$LOG_SUB_PATH"
    fun getReplaysFolderPath(): String = "${getRootName()}/$REPLAYS_SUB_PATH"
    fun getRecordingsFolderPath(): String = getReplaysFolderPath()

    fun syncAll() = syncLogs()

    fun syncLogs() {
        if (_isSyncing.value) return

        viewModelScope.launch {
            val provider = activeProvider.value
            if (provider == null) {
                Log.w("LogCloudViewModel", "Sync aborted: No active cloud provider.")
                return@launch
            }

            _isSyncing.value = true
            var allSuccess = true

            try {
                // 1. Wait for CloudPath to be resolved
                val rootPath = cloudPath.value ?: withTimeoutOrNull(5000) {
                    cloudPath.first { !it.isNullOrEmpty() }
                }

                if (rootPath.isNullOrEmpty()) {
                    Log.w("LogCloudViewModel", "Sync aborted: Cloud root path could not be resolved.")
                    allSuccess = false
                    return@launch
                }

                // 2. Recover any dead unclosed replay sessions from prior unexpected terminations
                withContext(Dispatchers.IO) {
                    try {
                        val unclosed = replayDao.getUnclosedSessions()
                        val nowUtc = System.currentTimeMillis()
                        for (session in unclosed) {
                            val maxOffset = replayDao.getMaxOffsetForSession(session.sessionId) ?: session.durationMs
                            val count = replayDao.getFrameCountForSession(session.sessionId)
                            val lastActiveUtc = session.startUtcMillis + maxOffset

                            // Do NOT touch a session that is currently live and recording frames
                            if (nowUtc - lastActiveUtc < 4000L) {
                                continue
                            }

                            if (maxOffset < 1500L || count < 15) {
                                Log.i("LogCloudViewModel", "Discarding dead negligible session ${session.sessionId} (duration=${maxOffset}ms, frames=$count)")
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
                            Log.i("LogCloudViewModel", "Recovered unclosed replay session ${session.sessionId}")
                        }
                    } catch (e: Exception) {
                        Log.w("LogCloudViewModel", "Error recovering unclosed replay sessions: ${e.message}")
                    }
                }

                // 3. Query unsynced logs and replay sessions
                val unsynced = withContext(Dispatchers.IO) {
                    logDao.getUnsyncedLogs()
                }
                val unsyncedReplays = withContext(Dispatchers.IO) {
                    replayDao.getUnsyncedCompletedSessions()
                }

                if (unsynced.isEmpty() && unsyncedReplays.isEmpty()) {
                    Log.d("LogCloudViewModel", "No unsynced logs or replays found.")
                    _syncCount.value = 0
                    allSuccess = true
                    return@launch
                }

                _syncCount.value = unsynced.size + unsyncedReplays.size
                Log.d("LogCloudViewModel", "Starting sync of ${unsynced.size} logs and ${unsyncedReplays.size} replays")

                // --- Sync Logs ---
                if (unsynced.isNotEmpty()) {
                    val logFolderPath = getLogsFolderPath()
                    try {
                        provider.createFolder(logFolderPath)
                    } catch (e: Exception) {
                        Log.w("LogCloudViewModel", "Ensure folder failed for $logFolderPath: ${e.message}")
                    }

                    val existingFiles = try {
                        provider.listFiles(logFolderPath)
                    } catch (e: Exception) {
                        handleCloudError(e, "listing files in $logFolderPath")
                        allSuccess = false
                        emptyList()
                    }

                    if (existingFiles.isNotEmpty() || allSuccess) {
                        val sessions = unsynced.groupBy { it.bootId }
                        val dateFormatter = SimpleDateFormat("yyyy-MM-dd", Locale.US)

                        for ((bootId, sessionLogs) in sessions) {
                            if (!_isSyncing.value) {
                                allSuccess = false
                                break
                            }

                            val sortedLogs = sessionLogs.sortedBy { it.recordId }
                            val batches = mutableListOf<List<LogDbRecord>>()

                            if (sortedLogs.isNotEmpty()) {
                                var currentBatch = mutableListOf<LogDbRecord>()
                                currentBatch.add(sortedLogs[0])

                                for (i in 1 until sortedLogs.size) {
                                    val prev = sortedLogs[i - 1]
                                    val curr = sortedLogs[i]

                                    if (curr.recordId == prev.recordId + 1) {
                                        currentBatch.add(curr)
                                    } else {
                                        batches.add(currentBatch)
                                        currentBatch = mutableListOf(curr)
                                    }
                                }
                                batches.add(currentBatch)
                            }

                            for (logs in batches) {
                                val firstLog = logs.minByOrNull { it.getInferredUtc() } ?: logs.first()
                                val dateStr = dateFormatter.format(Date(firstLog.getInferredUtc()))
                                val fileName = "${dateStr}_boot_$bootId.csv"
                                val filePath = "$logFolderPath/$fileName"

                                try {
                                    val existingFile = existingFiles.find { it.name == fileName }
                                    val contentToWrite: String

                                    if (existingFile != null) {
                                        val outputStream = ByteArrayOutputStream()
                                        provider.readFile(filePath, outputStream)
                                        val existingContent = outputStream.toString(Charsets.UTF_8.name())
                                        val newRows = buildCsv(logs, includeHeader = false)
                                        contentToWrite =
                                            if (existingContent.endsWith("\n") || existingContent.isEmpty()) {
                                                existingContent + newRows
                                            } else {
                                                existingContent + "\n" + newRows
                                            }
                                    } else {
                                        contentToWrite = buildCsv(logs, includeHeader = true)
                                    }

                                    val inputStream =
                                        ByteArrayInputStream(contentToWrite.toByteArray(Charsets.UTF_8))
                                    provider.writeFile(filePath, inputStream, "text/csv")

                                    withContext(Dispatchers.IO) {
                                        logs.forEach { logDao.markAsSynced(it.id) }
                                    }

                                    _syncCount.value = (_syncCount.value - logs.size).coerceAtLeast(0)
                                } catch (e: Exception) {
                                    handleCloudError(
                                        e,
                                        "syncing boot $bootId batch starting at ${logs.firstOrNull()?.recordId}"
                                    )
                                    allSuccess = false
                                    break
                                }
                            }
                            if (!allSuccess) break
                        }
                    }
                }

                // --- Sync Replays ---
                if (unsyncedReplays.isNotEmpty() && allSuccess) {
                    val replaysFolderPath = getReplaysFolderPath()
                    try {
                        provider.createFolder(replaysFolderPath)
                    } catch (e: Exception) {
                        Log.w("LogCloudViewModel", "Ensure folder failed for $replaysFolderPath: ${e.message}")
                    }

                    // Ensure versioned visualizer folder (visualizers/v1/index.html) and latest.html are uploaded once
                    val visualizersBase = "$replaysFolderPath/visualizers"
                    val v1Folder = "$visualizersBase/v1"
                    try {
                        provider.createFolder(visualizersBase)
                        provider.createFolder(v1Folder)

                        // Always refresh v1/index.html and latest.html so updates to the visualizer template are immediately deployed
                        val visHtml = replayExporter.getVisualizerHtml("XGV2 Replay Visualizer (v1)")
                        val visStream = ByteArrayInputStream(visHtml.toByteArray(Charsets.UTF_8))
                        provider.writeFile("$v1Folder/index.html", visStream, "text/html")
                        Log.i("LogCloudViewModel", "Uploaded visualizer v1/index.html to $v1Folder")

                        val latestHtml = replayExporter.getVisualizerHtml("XGV2 Replay Visualizer (Latest)")
                        val latestStream = ByteArrayInputStream(latestHtml.toByteArray(Charsets.UTF_8))
                        provider.writeFile("$visualizersBase/latest.html", latestStream, "text/html")
                        Log.i("LogCloudViewModel", "Uploaded visualizer latest.html to $visualizersBase")
                    } catch (e: Exception) {
                        Log.w("LogCloudViewModel", "Ensuring visualizer failed: ${e.message}")
                    }

                    val existingReplayFiles = try {
                        provider.listFiles(replaysFolderPath)
                    } catch (e: Exception) {
                        handleCloudError(e, "listing files in $replaysFolderPath")
                        allSuccess = false
                        emptyList()
                    }

                    for (session in unsyncedReplays) {
                        if (!_isSyncing.value) {
                            allSuccess = false
                            break
                        }

                        val fileName = "${session.sessionId}.replay.json"
                        val filePath = "$replaysFolderPath/$fileName"

                        try {
                            val existingFile = existingReplayFiles.find { it.name == fileName }
                            if (existingFile == null) {
                                val json = replayExporter.exportJson(session.sessionId)
                                if (json != null) {
                                    val inputStream = ByteArrayInputStream(json.toByteArray(Charsets.UTF_8))
                                    provider.writeFile(filePath, inputStream, "application/json")
                                    Log.i("LogCloudViewModel", "Successfully uploaded replay session: $fileName")
                                } else {
                                    Log.w("LogCloudViewModel", "Failed to export JSON for session: ${session.sessionId}")
                                }
                            } else {
                                Log.d("LogCloudViewModel", "Replay file $fileName already exists in cloud, marking synced.")
                            }

                            withContext(Dispatchers.IO) {
                                replayDao.markSessionSynced(session.sessionId)
                            }

                            _syncCount.value = (_syncCount.value - 1).coerceAtLeast(0)
                        } catch (e: Exception) {
                            handleCloudError(e, "syncing replay session ${session.sessionId}")
                            allSuccess = false
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("LogCloudViewModel", "Critical sync error: ${e.message}")
                allSuccess = false
            } finally {
                _isSyncing.value = false
                _syncCount.value = 0
                _syncFinishedEvent.emit(allSuccess)
                if (allSuccess) {
                    refreshStorageUsage()
                }
            }
        }
    }

    private fun buildCsv(logs: List<LogDbRecord>, includeHeader: Boolean): String {
        val sb = StringBuilder()
        if (includeHeader) {
            sb.append("id,recordId,bootId,utcTime,uptimeMillis,tag,instance,type,code,value\n")
        }
        val dateFormatter = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)
        for (log in logs) {
            val dateStr = dateFormatter.format(Date(log.getInferredUtc()))
            sb.append("${log.id},${log.recordId},${log.bootId},$dateStr,${log.uptimeMillis},${log.tag},${log.instance},${log.type},${log.code},${log.value}\n")
        }
        return sb.toString()
    }
}
