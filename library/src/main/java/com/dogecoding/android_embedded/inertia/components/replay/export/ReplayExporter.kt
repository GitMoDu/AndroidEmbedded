package com.dogecoding.android_embedded.inertia.components.replay.export

import android.content.Context
import android.util.Base64
import android.util.Log
import com.dogecoding.android_embedded.inertia.components.replay.database.ReplayDatabase
import com.dogecoding.android_embedded.inertia.components.replay.database.ReplayFrameEntity
import com.dogecoding.android_embedded.inertia.components.replay.database.ReplaySessionEntity
import com.dogecoding.android_embedded.inertia.components.replay.model.FrameType
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Serializes and exports recorded surface and log sessions to clean JSON and versioned offline HTML visualizers
 * with 3D vehicle orientation and flight HUD representation.
 */
class ReplayExporter(private val context: Context) {

    private val db = ReplayDatabase.getDatabase(context)
    private val dao = db.replayDao()
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
        const val VISUALIZER_VERSION_DIR = "visualizers/v1"
        const val VISUALIZER_VERSION_PATH = "visualizers/v1/index.html"
        const val VISUALIZER_LATEST_PATH = "visualizers/latest.html"
        private const val FALLBACK_MINIMAL_HTML = "<!DOCTYPE html><html><head><title>XGV2 Replay</title></head><body><h1>XGV2 Replay</h1><script id=\"session-data\" type=\"application/json\"></script></body></html>"
    }

    data class ExportedFrame(
        val offsetMs: Long,
        val type: Int,
        val typeName: String,
        val payloadBase64: String
    )

    data class ExportedSession(
        val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
        val visualizer: String = VISUALIZER_VERSION_PATH,
        val session: ReplaySessionEntity,
        val frames: List<ExportedFrame>
    )

    suspend fun getExportData(sessionId: String): ExportedSession? = withContext(Dispatchers.IO) {
        val session = dao.getSession(sessionId) ?: return@withContext null
        val frameEntities: List<ReplayFrameEntity> = dao.getFramesForSession(sessionId)
        val maxOffset = frameEntities.maxOfOrNull { it.offsetMs } ?: session.durationMs
        val actualDuration = maxOf(session.durationMs, maxOffset)
        val actualSession = if (actualDuration != session.durationMs || frameEntities.size != session.frameCount) {
            session.copy(
                durationMs = actualDuration,
                endUtcMillis = session.startUtcMillis + actualDuration,
                frameCount = frameEntities.size
            )
        } else {
            session
        }
        val frames = frameEntities.map { frame ->
            ExportedFrame(
                offsetMs = frame.offsetMs,
                type = frame.frameType.toInt(),
                typeName = FrameType.fromCode(frame.frameType).name,
                payloadBase64 = Base64.encodeToString(frame.payload, Base64.NO_WRAP)
            )
        }
        ExportedSession(
            schemaVersion = CURRENT_SCHEMA_VERSION,
            visualizer = VISUALIZER_VERSION_PATH,
            session = actualSession,
            frames = frames
        )
    }

    suspend fun exportJson(sessionId: String): String? = withContext(Dispatchers.IO) {
        val data = getExportData(sessionId) ?: return@withContext null
        gson.toJson(data)
    }

    suspend fun saveJsonToFile(sessionId: String, outputFile: File): Boolean = withContext(Dispatchers.IO) {
        val json = exportJson(sessionId) ?: return@withContext false
        try {
            FileOutputStream(outputFile).use { it.write(json.toByteArray(Charsets.UTF_8)) }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun getVisualizerHtml(title: String = "XGV2 Replay Visualizer"): String {
        return buildHtmlTemplate(title, embeddedJsonData = null)
    }

    suspend fun exportStandaloneHtml(
        sessionId: String,
        projectTitle: String = "XGV2 Replay"
    ): String? = withContext(Dispatchers.IO) {
        val data = getExportData(sessionId) ?: return@withContext null
        val dataJson = gson.toJson(data)
        buildHtmlTemplate(projectTitle, embeddedJsonData = dataJson)
    }

    suspend fun saveStandaloneHtmlToFile(
        sessionId: String,
        outputFile: File,
        projectTitle: String = "XGV2 Replay"
    ): Boolean = withContext(Dispatchers.IO) {
        val html = exportStandaloneHtml(sessionId, projectTitle) ?: return@withContext false
        try {
            FileOutputStream(outputFile).use { it.write(html.toByteArray(Charsets.UTF_8)) }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    private fun loadTemplateFromAssets(): String {
        return try {
            context.assets.open("visualizer/index.html").bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            Log.w("ReplayExporter", "Failed to load visualizer/index.html from assets: ${e.message}")
            FALLBACK_MINIMAL_HTML
        }
    }

    private fun buildHtmlTemplate(title: String, embeddedJsonData: String?): String {
        val baseHtml = loadTemplateFromAssets()
        val hasEmbedded = !embeddedJsonData.isNullOrBlank()

        var html = if (title.isNotBlank()) {
            baseHtml.replace("<title>XGV2 Replay Visualizer</title>", "<title>$title</title>")
        } else {
            baseHtml
        }

        if (hasEmbedded) {
            val scriptReplacement = "<script id=\"session-data\" type=\"application/json\">\n$embeddedJsonData\n</script>"
            html = html.replace("<script id=\"session-data\" type=\"application/json\"></script>", scriptReplacement)
        }

        return html
    }
}
