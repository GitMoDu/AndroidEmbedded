package com.dogecoding.android_embedded.inertia.components.replay

data class ReplayConfig(
    val heartbeatIntervalMs: Long = 1000L,
    val batchDrainIntervalMs: Long = 250L,
    val maxBatchSize: Int = 100,
    val channelCapacity: Int = 512
)
