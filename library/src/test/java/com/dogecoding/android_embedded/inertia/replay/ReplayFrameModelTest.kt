package com.dogecoding.android_embedded.inertia.replay

import com.dogecoding.android_embedded.inertia.components.replay.model.FrameType
import com.dogecoding.android_embedded.inertia.components.replay.model.SurfaceDefinition
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ReplayFrameModelTest {

    @Test
    fun frameTypeMapping() {
        assertEquals(FrameType.SURFACE, FrameType.fromCode(0x01))
        assertEquals(FrameType.LOG_RECORD, FrameType.fromCode(0x02))
        assertEquals(FrameType.EVENT, FrameType.fromCode(0x03))
        assertEquals(FrameType.CUSTOM, FrameType.fromCode(0xFF.toByte()))
        assertEquals(FrameType.CUSTOM, FrameType.fromCode(0x7F.toByte()))
    }

    @Test
    fun surfaceDefinitionCalculatesPayload() {
        val def = SurfaceDefinition(
            surfaceId = 0x42,
            name = "TestSurface",
            blockCount = 3,
            description = "Test description"
        )
        assertEquals(24, def.payloadSize)
        assertEquals(0x42, def.surfaceId)
        assertEquals("TestSurface", def.name)
    }

    @Test
    fun surfaceFramePayloadBinaryFormat() {
        val surfaceId = 0x12345678
        val surfaceData = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08)

        val buffer = ByteBuffer.allocate(4 + surfaceData.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(surfaceId)
            .put(surfaceData)
        val payload = buffer.array()

        val readBuffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val readId = readBuffer.int
        val readData = ByteArray(surfaceData.size)
        readBuffer.get(readData)

        assertEquals(surfaceId, readId)
        org.junit.Assert.assertArrayEquals(surfaceData, readData)
    }

    @Test
    fun logFramePayloadBinaryFormat() {
        val tag = 0x54455354 // 'TEST'
        val instance: Byte = 2
        val type: Byte = 3
        val code: Byte = 4
        val value: Byte = 5
        val uptime: Long = 1234567890123L

        val buffer = ByteBuffer.allocate(4 + 1 + 1 + 1 + 1 + 8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(tag)
            .put(instance)
            .put(type)
            .put(code)
            .put(value)
            .putLong(uptime)
        val payload = buffer.array()

        val readBuffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(tag, readBuffer.int)
        assertEquals(instance, readBuffer.get())
        assertEquals(type, readBuffer.get())
        assertEquals(code, readBuffer.get())
        assertEquals(value, readBuffer.get())
        assertEquals(uptime, readBuffer.long)
    }
}
