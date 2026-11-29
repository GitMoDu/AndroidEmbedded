package com.dogecoding.android_components.cloud.storage

import java.io.InputStream
import java.io.OutputStream

interface CloudStorageProvider {
    suspend fun listFiles(folderPath: String): List<CloudFile>
    suspend fun readFile(filePath: String, outputStream: OutputStream)
    suspend fun writeFile(
        filePath: String,
        inputStream: InputStream,
        mimeType: String = "application/octet-stream"
    )

    suspend fun deleteFile(filePath: String)
    suspend fun createFolder(folderPath: String)
    suspend fun getStorageUsage(folderPath: String? = null): CloudStorageUsage
}

data class CloudFile(
    val name: String,
    val id: String,
    val isFolder: Boolean,
    val mimeType: String,
    val size: Long? = null,
    val modifiedTime: Long? = null
)

data class CloudFolderUsage(
    val name: String,
    val usedBytes: Long = 0L,
    val fileCount: Int = 0
) {
    fun formatShort(): String {
        val sizeStr = CloudStorageUsage.formatBytes(usedBytes)
        return "$name: $sizeStr ($fileCount)"
    }

    fun formatFull(): String {
        val sizeStr = CloudStorageUsage.formatBytes(usedBytes)
        val filesStr = if (fileCount == 1) "1 file" else "$fileCount files"
        return "$name: $sizeStr ($filesStr)"
    }
}

data class CloudStorageUsage(
    val usedBytes: Long = 0L,
    val fileCount: Int = 0,
    val totalAccountUsedBytes: Long? = null,
    val totalAccountLimitBytes: Long? = null,
    val folderBreakdown: List<CloudFolderUsage> = emptyList()
) {
    fun formatFolderUsage(): String {
        if (folderBreakdown.isNotEmpty()) {
            return folderBreakdown.joinToString(" • ") { it.formatShort() }
        }
        val sizeStr = formatBytes(usedBytes)
        val filesStr = if (fileCount == 1) "1 file" else "$fileCount files"
        return "$sizeStr ($filesStr)"
    }

    fun formatSummary(): String {
        val folderStr = formatFolderUsage()
        val prefix = if (folderBreakdown.isEmpty()) "Storage: " else ""
        return if (totalAccountUsedBytes != null && totalAccountLimitBytes != null && totalAccountLimitBytes > 0) {
            val accountStr =
                "${formatBytes(totalAccountUsedBytes)} / ${formatBytes(totalAccountLimitBytes)}"
            "$prefix$folderStr • Drive: $accountStr"
        } else if (totalAccountUsedBytes != null) {
            val accountStr = formatBytes(totalAccountUsedBytes)
            "$prefix$folderStr • Drive: $accountStr"
        } else {
            "$prefix$folderStr"
        }
    }

    fun getFolder(name: String): CloudFolderUsage? {
        return folderBreakdown.find { it.name.equals(name, ignoreCase = true) }
    }

    fun formatDriveQuota(): String {
        return if (totalAccountUsedBytes != null && totalAccountLimitBytes != null && totalAccountLimitBytes > 0) {
            "Drive: ${formatBytes(totalAccountUsedBytes)} / ${formatBytes(totalAccountLimitBytes)}"
        } else if (totalAccountUsedBytes != null) {
            "Drive: ${formatBytes(totalAccountUsedBytes)}"
        } else {
            "Drive: Available"
        }
    }

    fun formatReplaysUsage(): String {
        val folder = getFolder("Replays") ?: getFolder("Recordings")
        return folder?.formatFull() ?: "Replays: 0 B (0 files)"
    }

    fun formatRecordingsUsage(): String = formatReplaysUsage()

    fun formatLogsUsage(): String {
        val folder = getFolder("Logs") ?: getFolder("Log")
        return folder?.formatFull() ?: "Logs: 0 B (0 files)"
    }

    companion object {
        fun formatBytes(bytes: Long): String {
            if (bytes <= 0) return "0 B"
            if (bytes < 1024) return "$bytes B"
            val exp = (Math.log(bytes.toDouble()) / Math.log(1024.0)).toInt().coerceIn(1, 4)
            val units = arrayOf("B", "KB", "MB", "GB", "TB")
            val value = bytes / Math.pow(1024.0, exp.toDouble())
            return String.format(java.util.Locale.US, "%.1f %s", value, units[exp])
        }
    }
}
