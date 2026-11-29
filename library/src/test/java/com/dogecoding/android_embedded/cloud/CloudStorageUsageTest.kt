package com.dogecoding.android_embedded.cloud

import com.dogecoding.android_components.cloud.storage.CloudFolderUsage
import com.dogecoding.android_components.cloud.storage.CloudStorageUsage
import org.junit.Assert.assertEquals
import org.junit.Test

class CloudStorageUsageTest {

    @Test
    fun singleFolderFormatSummary() {
        val usage = CloudStorageUsage(
            usedBytes = 1048576L,
            fileCount = 5,
            totalAccountUsedBytes = 10737418240L,
            totalAccountLimitBytes = 107374182400L
        )
        val summary = usage.formatSummary()
        assertEquals("Storage: 1.0 MB (5 files) • Drive: 10.0 GB / 100.0 GB", summary)
    }

    @Test
    fun multiFolderBreakdownFormatSummary() {
        val logs = CloudFolderUsage("Logs", 2097152L, 10)
        val replays = CloudFolderUsage("Replays", 5242880L, 3)
        val usage = CloudStorageUsage(
            usedBytes = 7340032L,
            fileCount = 13,
            totalAccountUsedBytes = 10737418240L,
            totalAccountLimitBytes = 107374182400L,
            folderBreakdown = listOf(logs, replays)
        )
        val summary = usage.formatSummary()
        assertEquals("Logs: 2.0 MB (10) • Replays: 5.0 MB (3) • Drive: 10.0 GB / 100.0 GB", summary)
    }

    @Test
    fun multiFolderBreakdownWithoutAccountLimit() {
        val logs = CloudFolderUsage("Logs", 1024L * 1024L, 2)
        val replays = CloudFolderUsage("Replays", 0L, 0)
        val usage = CloudStorageUsage(
            usedBytes = 1024L * 1024L,
            fileCount = 2,
            folderBreakdown = listOf(logs, replays)
        )
        val summary = usage.formatSummary()
        assertEquals("Logs: 1.0 MB (2) • Replays: 0 B (0)", summary)
    }

    @Test
    fun lineItemHelpersFormatting() {
        val logs = CloudFolderUsage("Logs", 2097152L, 10)
        val replays = CloudFolderUsage("Replays", 5242880L, 3)
        val usage = CloudStorageUsage(
            usedBytes = 7340032L,
            fileCount = 13,
            totalAccountUsedBytes = 10737418240L,
            totalAccountLimitBytes = 107374182400L,
            folderBreakdown = listOf(logs, replays)
        )
        assertEquals("Drive: 10.0 GB / 100.0 GB", usage.formatDriveQuota())
        assertEquals("Replays: 5.0 MB (3 files)", usage.formatReplaysUsage())
        assertEquals("Logs: 2.0 MB (10 files)", usage.formatLogsUsage())
    }

    @Test
    fun lineItemHelpersDefaultEmpty() {
        val usage = CloudStorageUsage()
        assertEquals("Drive: Available", usage.formatDriveQuota())
        assertEquals("Replays: 0 B (0 files)", usage.formatReplaysUsage())
        assertEquals("Logs: 0 B (0 files)", usage.formatLogsUsage())
    }
}
