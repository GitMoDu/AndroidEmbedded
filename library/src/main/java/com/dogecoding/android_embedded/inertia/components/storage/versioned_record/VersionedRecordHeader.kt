package com.dogecoding.android_embedded.inertia.components.storage.versioned_record

/**
 * Mirrors `Inertia::Components::Storage::VersionedRecord::HeaderStruct`
 * (`uint32_t Checksum; uint16_t Version; uint16_t Size;`).
 */
data class VersionedRecordHeader(
    val checksum: UInt,
    val version: Int,
    val payloadSize: Int,
) {
    companion object {
        const val BYTE_SIZE = 8
    }
}
