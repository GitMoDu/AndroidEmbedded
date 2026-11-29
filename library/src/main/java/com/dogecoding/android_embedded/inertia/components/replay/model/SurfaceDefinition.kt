package com.dogecoding.android_embedded.inertia.components.replay.model

data class SurfaceDefinition(
    val surfaceId: Int,
    val name: String,
    val blockCount: Int,
    val description: String = ""
) {
    val payloadSize: Int
        get() = blockCount * 8
}
