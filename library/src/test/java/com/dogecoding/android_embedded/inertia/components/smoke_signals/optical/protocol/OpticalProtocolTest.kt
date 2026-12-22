package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol

import com.dogecoding.android_embedded.inertia.components.smoke_signals.ReceiverStatus
import com.dogecoding.android_embedded.inertia.components.smoke_signals.SmokeSignalMedium
import com.dogecoding.android_embedded.inertia.components.smoke_signals.SmokeSignalPacket
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BitOrderMode
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobRegion
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobRole
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobSampler
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.ChannelSample
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.DetectedBitDirection
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.FrameBlobSnapshot
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.LuminanceFrame
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class OpticalProtocolTest {

    // 23-byte opaque sample payload (mirrors HallLamp Layer 2 report shape, treated opaquely by Layer 1)
    private val goldenPayloadBytes: ByteArray = intArrayOf(
        0x02, 0x01,
        0x78, 0x56, 0x34, 0x12,
        0x01, 0x02,
        0x07, 0x00,
        0x04, 0x01,
        0x04, 0x00,
        'H'.code, 'a'.code, 'l'.code, 'l'.code,
        'E'.code,
        0x00, 0xAA, 0x55, 0xFF,
    ).map { it.toByte() }.toByteArray()

    private val goldenFrameBytes: ByteArray = OpticalProtocol.encodeFrameBytes(goldenPayloadBytes)

    @Test
    fun protocolConstants_matchFirmwareModelSpec() {
        assertThat(OpticalProtocol.VERSION).isEqualTo(1)
        assertThat(OpticalProtocol.CHECKSUM_SIZE).isEqualTo(2)
        assertThat(OpticalProtocol.CELLS_PER_GROUP).isEqualTo(5)
        assertThat(OpticalProtocol.CELL_PERIOD_US).isEqualTo(50_000L)
        assertThat(OpticalProtocol.PAYLOAD_HANDOVER_US).isEqualTo(100_000L)
        assertThat(OpticalProtocol.TRAILING_PAUSE_US).isEqualTo(100_000L)
        assertThat(OpticalProtocol.RECEIVER_IDLE_TIMEOUT_US).isEqualTo(500_000L)
        assertThat(DiscoveryProtocol.SYNC_TOGGLE_CELLS).isEqualTo(4)
        assertThat(DiscoveryProtocol.PREFIX_CELLS).isEqualTo(7)
        assertThat(DiscoveryProtocol.PROFILE_CELLS).isEqualTo(5)
        assertThat(DiscoveryProtocol.ENCODED_CELLS).isEqualTo(12)
        assertThat(BlobRole.entries).hasSize(4)
        assertThat(BlobRole.LANES.map { it.label }).containsExactly("L0", "L1", "L2", "L3").inOrder()

        // Golden payload is 23 bytes -> 25 frame bytes (50 nibbles) -> 50 / 4 + 1 = 13 four-lane groups = 65 cells.
        // Nominal 4-lane v1 total = 100 ms handover + 100 ms pause + (12 + 65) * 50 ms = 4,050,000 us (4.05 s).
        assertThat(goldenFrameBytes.size).isEqualTo(25)
        assertThat(FourBFiveB.parallelGroupCount(goldenFrameBytes.size, streamCount = 4)).isEqualTo(13)
        assertThat(FourBFiveB.parallelCellCount(goldenFrameBytes.size, streamCount = 4)).isEqualTo(65)
        val fourLaneTotalUs = DiscoveryProtocol.nominalDurationUs(goldenFrameBytes.size, OpticalProfile.LANES_4)
        assertThat(fourLaneTotalUs).isEqualTo(4_050_000L)
        assertThat(fourLaneTotalUs / 1_000_000.0).isWithin(0.001).of(4.05)

        // Nominal 1-lane v1 total = 100 ms + 100 ms + (12 + (50 + 1) * 5) * 50 ms = 13,550,000 us (13.55 s).
        val monoTotalUs = DiscoveryProtocol.nominalDurationUs(goldenFrameBytes.size, OpticalProfile.LANES_1)
        assertThat(monoTotalUs).isEqualTo(13_550_000L)
        assertThat(monoTotalUs / 1_000_000.0).isWithin(0.001).of(13.55)
    }

    @Test
    fun fletcher16_matchesReferenceAndProtocolVectors() {
        assertThat(OpticalPacketFramer.computeFletcher16(ByteArray(0))).isEqualTo(0x0001)
        assertThat(OpticalPacketFramer.computeFletcher16(0x60)).isEqualTo(0x6161)
        assertThat(OpticalPacketFramer.computeFletcher16(0xFF)).isEqualTo(0x0101)
        assertThat(OpticalPacketFramer.computeFletcher16("abcde".toByteArray(Charsets.US_ASCII)))
            .isEqualTo(0xCDF1)
        assertThat(OpticalPacketFramer.computeFletcher16("123456789".toByteArray(Charsets.US_ASCII)))
            .isEqualTo(0x27DF)
    }

    @Test
    fun encodeFrameBytesAndFramer_roundTripOpaquePayloadsAndRejectInvalidTermination() {
        for (payloadLen in listOf(1, 2, 3, 4, 7, 16, 23, 64)) {
            val payload = ByteArray(payloadLen) { ((it * 37 + 0xA5) and 0xFF).toByte() }
            val frame = OpticalProtocol.encodeFrameBytes(payload)
            assertThat(frame.size).isEqualTo(payload.size + OpticalProtocol.CHECKSUM_SIZE)

            // 1-lane symbol-by-symbol round-trip
            val monoFramer = OpticalPacketFramer()
            for (b in frame) {
                assertThat(monoFramer.onSymbol((b.toInt() ushr 4) and 0x0F))
                    .isInstanceOf(FramerEvent.Receiving::class.java)
                assertThat(monoFramer.onSymbol(b.toInt() and 0x0F))
                    .isInstanceOf(FramerEvent.Receiving::class.java)
            }
            val monoDone = monoFramer.onSymbol(FourBFiveB.TERMINATE_SYMBOL) as FramerEvent.PacketComplete
            assertThat(monoDone.linkCrcValid).isTrue()
            assertThat(monoDone.payloadBytes).isEqualTo(payload)
            assertThat(monoDone.rawFrameBytes).isEqualTo(frame)

            // 4-lane group-by-group round-trip (including exact multiple requiring an all-T final group)
            val groups = FourBFiveB.parallelGroupCount(frame.size, streamCount = 4)
            val parFramer = OpticalPacketFramer()
            var parDone: FramerEvent.PacketComplete? = null
            for (g in 0 until groups) {
                val syms = FourBFiveB.extractGroupStreamSymbols(frame, streamCount = 4, groupIndex = g)
                val ev = parFramer.onGroupSymbols(syms)
                if (g < groups - 1) {
                    assertThat(ev).isInstanceOf(FramerEvent.Receiving::class.java)
                } else {
                    parDone = ev as FramerEvent.PacketComplete
                }
            }
            assertThat(parDone).isNotNull()
            assertThat(parDone!!.linkCrcValid).isTrue()
            assertThat(parDone.payloadBytes).isEqualTo(payload)
        }

        // Non-contiguous T in final group -> FrameError
        val nonContig = OpticalPacketFramer()
        val nonContigEv = nonContig.onGroupSymbols(
            intArrayOf(0x1, FourBFiveB.TERMINATE_SYMBOL, 0x2, FourBFiveB.TERMINATE_SYMBOL),
        )
        assertThat(nonContigEv).isInstanceOf(FramerEvent.FrameError::class.java)

        // Odd nibble count before T -> FrameError
        val oddFramer = OpticalPacketFramer()
        oddFramer.onSymbol(0xA)
        assertThat(oddFramer.onSymbol(FourBFiveB.TERMINATE_SYMBOL))
            .isInstanceOf(FramerEvent.FrameError::class.java)

        // Fewer than 3 bytes before T -> FrameError
        val shortFramer = OpticalPacketFramer()
        repeat(4) { shortFramer.onSymbol(0x5) }
        assertThat(shortFramer.onSymbol(FourBFiveB.TERMINATE_SYMBOL))
            .isInstanceOf(FramerEvent.FrameError::class.java)
    }

    @Test
    fun minimumOneByteAndOpaquePayloads_captureCleanlyOverMonoPipeline() {
        for (payload in listOf(byteArrayOf(0x42), byteArrayOf(0x00, 0xFF.toByte(), 0x5A), goldenPayloadBytes)) {
            val frame = OpticalProtocol.encodeFrameBytes(payload)
            val sampler = ScriptedBlobSampler()
            val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
            val framePeriodNs = 16_666_667L // 60 fps
            val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
            val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_1)
            val payLevels = FourBFiveB.encodeMonochromeLevels(frame)

            var ts = 1_000_000_000L
            repeat(4) {
                sampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
                pipeline.onFrame(dummyLuminanceFrame(ts))
                ts += framePeriodNs
            }

            val discStart = ts
            val discEnd = discStart + discLevels.size * cellNs
            val payStart = discEnd + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
            val payEnd = payStart + payLevels.size * cellNs
            val endNs = payEnd + DiscoveryProtocol.TRAILING_PAUSE_NS

            while (ts <= endNs) {
                val high = when {
                    ts < discEnd -> {
                        val idx = ((ts - discStart) / cellNs).toInt().coerceIn(0, discLevels.lastIndex)
                        discLevels[idx]
                    }
                    ts < payStart -> false
                    ts < payEnd -> {
                        val idx = ((ts - payStart) / cellNs).toInt().coerceIn(0, payLevels.lastIndex)
                        payLevels[idx]
                    }
                    else -> false
                }
                sampler.nextSnapshot = makeUniformSnapshot(ts, if (high) 0.95f else 0.05f)
                pipeline.onFrame(dummyLuminanceFrame(ts))
                ts += framePeriodNs
            }

            val state = pipeline.state.value
            assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_1)
            assertThat(state.lastError).isNull()
            val packet = state.lastCapturedPacket!!
            assertThat(packet.isValidPacket).isTrue()
            assertThat(packet.linkCrcValid).isTrue()
            assertThat(packet.payloadBytes).isEqualTo(payload)
            assertThat(packet.rawFrameBytes).isEqualTo(frame)
        }
    }

    @Test
    fun pipeline_preservesArbitraryBinaryBytesOpaqueWithoutSchemaAssumptions() {
        // Non-UTF-8 arbitrary binary bytes pass through Layer 1 unmodified.
        val opaqueBinary = byteArrayOf(0xFF.toByte(), 0x80.toByte(), 0x00, 0xED.toByte(), 0xA0.toByte(), 0x13)
        val frame = OpticalProtocol.encodeFrameBytes(opaqueBinary)

        val sampler = ScriptedBlobSampler()
        val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
        feedFourLaneBurst(pipeline, sampler, startNs = 1_000_000_000L, framePeriodNs = 16_666_667L, frameBytes = frame)

        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.CAPTURED)
        val packet = pipeline.state.value.lastCapturedPacket!!
        assertThat(packet.isValidPacket).isTrue()
        assertThat(packet.payloadBytes).isEqualTo(opaqueBinary)
        assertThat(packet.rawFrameBytes).isEqualTo(frame)
    }

    @Test
    fun pipeline_unpredictableStartWithAmbientNoise_transitionsArmedToDetectedToReceivingToCaptured() {
        val sampler = ScriptedBlobSampler()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            clockNowEpochMs = { 1_700_000_000_000L },
        )

        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.ARMED)

        val framePeriodNs = 16_666_667L // 60 fps
        var ts = 1_000_000_000L

        fun feedUniform(high: Boolean) {
            sampler.nextSnapshot = makeUniformSnapshot(ts, if (high) 0.95f else 0.05f)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += framePeriodNs
        }

        // 1. Random ambient flickering + idle dark period BEFORE discovery must NEVER produce ERROR.
        for (i in 0 until 14) {
            sampler.nextSnapshot = makeFourLaneSnapshot(ts, BooleanArray(4) { ((i + it) % 3) == 0 })
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += framePeriodNs
        }
        repeat(12) { feedUniform(false) }
        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.ARMED)
        assertThat(pipeline.state.value.lastError).isNull()

        // 2. SmokeSignals Optical v1 Discovery (4-Lane) + 50 ms LOW handover + payload.
        val observedStatuses = mutableListOf<ReceiverStatus>()
        ts = feedFourLaneBurst(
            pipeline = pipeline,
            sampler = sampler,
            startNs = ts,
            framePeriodNs = framePeriodNs,
            frameBytes = goldenFrameBytes,
            onFrameFed = { observedStatuses.add(pipeline.state.value.status) },
        )

        assertThat(observedStatuses).contains(ReceiverStatus.SIGNAL_DETECTED)
        assertThat(observedStatuses).contains(ReceiverStatus.RECEIVING)
        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(pipeline.state.value.activeProfile).isEqualTo(OpticalProfile.LANES_4)

        val packet = pipeline.state.value.lastCapturedPacket
        assertThat(packet).isNotNull()
        assertThat(packet!!.isValidPacket).isTrue()
        assertThat(packet.payloadBytes).isEqualTo(goldenPayloadBytes)
        assertThat(packet.capturedAtEpochMs).isEqualTo(1_700_000_000_000L)

        // 3. While captured (held), further idle/non-discovery frames do NOT overwrite the captured packet.
        repeat(10) { feedUniform(it % 2 == 0) }
        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(pipeline.state.value.lastCapturedPacket).isEqualTo(packet)

        // 4. Re-arming resets cleanly back to ARMED + SEEK_DISCOVERY.
        pipeline.setArmed(true)
        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.ARMED)
        assertThat(pipeline.state.value.discoveryStage).isEqualTo(DiscoveryStage.SEEK_DISCOVERY)
        assertThat(pipeline.state.value.lastCapturedPacket).isNull()
    }

    @Test
    fun pipeline_droppedFramesMidBurst_failsAndRecoversCleanlyAfterFullRediscovery() {
        val sampler = ScriptedBlobSampler()
        val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        // Burst 1: 4-lane v1 discovery + simulate a 90 ms dropped-frame stall mid-payload (> 1.75 T).
        val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_4)
        val payLanes = FourBFiveB.encodeParallelLevels(goldenFrameBytes, streamCount = 4)
        val cellNs = DiscoveryProtocol.CELL_PERIOD_NS

        repeat(3) {
            sampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += framePeriodNs
        }
        val discStart = ts
        val discEnd = discStart + discLevels.size * cellNs
        val payStart = discEnd + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
        val stallAt = payStart + 15 * cellNs
        var stalled = false
        val payEnd = payStart + payLanes[0].size * cellNs

        while (ts <= payEnd + DiscoveryProtocol.TRAILING_PAUSE_NS) {
            if (!stalled && ts >= stallAt) {
                ts += 90_000_000L
                stalled = true
            }
            sampler.nextSnapshot = sampleFourLaneAt(ts, discStart, discEnd, payStart, payEnd, discLevels, payLanes)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            if (pipeline.state.value.status == ReceiverStatus.ERROR) break
            ts += framePeriodNs
        }

        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.ERROR)
        assertThat(pipeline.state.value.discoveryStage).isEqualTo(DiscoveryStage.SEEK_DISCOVERY)
        assertThat(pipeline.state.value.lastCapturedPacket).isNull()

        // Burst 2: full rediscovery + clean golden burst -> exact golden payload!
        repeat(4) {
            sampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += framePeriodNs
        }
        feedFourLaneBurst(pipeline, sampler, ts, framePeriodNs, goldenFrameBytes)

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayloadBytes)
    }

    @Test
    fun pipeline_timeoutAndTruncationMidGroup_clearsStateAndRecoversAfterFullRediscovery() {
        val sampler = ScriptedBlobSampler()
        val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        // Transmit a truncated 4-lane burst (only first 6 groups, NO T symbol), then freeze dark for 650 ms.
        val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
        val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_4)
        val fullLanes = FourBFiveB.encodeParallelLevels(goldenFrameBytes, streamCount = 4)
        val truncatedCells = 6 * DiscoveryProtocol.CELLS_PER_GROUP
        val truncatedLanes = Array(4) { lane -> fullLanes[lane].copyOf(truncatedCells) }

        repeat(2) {
            sampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += framePeriodNs
        }
        val discStart = ts
        val discEnd = discStart + discLevels.size * cellNs
        val payStart = discEnd + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
        val payEnd = payStart + truncatedCells * cellNs
        val endNs = payEnd + 650_000_000L

        while (ts <= endNs) {
            sampler.nextSnapshot = sampleFourLaneAt(ts, discStart, discEnd, payStart, payEnd, discLevels, truncatedLanes)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += framePeriodNs
        }

        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.ERROR)
        assertThat(pipeline.state.value.discoveryStage).isEqualTo(DiscoveryStage.SEEK_DISCOVERY)
        assertThat(pipeline.state.value.debug.parallelGroupBitCount).isEqualTo(0)
        assertThat(pipeline.state.value.lastCapturedPacket).isNull()

        // Full rediscovery + golden burst -> exact recovery!
        feedFourLaneBurst(pipeline, sampler, ts, framePeriodNs, goldenFrameBytes)

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        val dump = state.lastCapturedPacket!!
        assertThat(dump.linkCrcValid).isTrue()
        assertThat(dump.payloadBytes).isEqualTo(goldenPayloadBytes)
    }

    @Test
    fun pipeline_crcErrorBurst_reportsErrorClearsStateAndCapturesAfterFullRediscovery() {
        val sampler = ScriptedBlobSampler()
        val pipeline = OpticalReceiverPipeline(blobSampler = sampler)

        val payload = "Couch Light v1".toByteArray(Charsets.UTF_8)
        val validFrame = OpticalProtocol.encodeFrameBytes(payload)
        val corruptFrame = validFrame.copyOf().also {
            it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte()
        }

        val framePeriodNs = 16_666_667L
        var ts = 1_000_000_000L

        ts = feedFourLaneBurst(pipeline, sampler, ts, framePeriodNs, corruptFrame)
        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.ERROR)
        assertThat(pipeline.state.value.discoveryStage).isEqualTo(DiscoveryStage.SEEK_DISCOVERY)
        assertThat(pipeline.state.value.lastError).contains("Fletcher-16 mismatch")

        // Sending bare valid payload WITHOUT full rediscovery must be rejected!
        val payLanes = FourBFiveB.encodeParallelLevels(validFrame, streamCount = 4)
        val bareStart = ts
        val bareEnd = bareStart + payLanes[0].size * DiscoveryProtocol.CELL_PERIOD_NS
        while (ts < bareEnd) {
            val cellIdx = ((ts - bareStart) / DiscoveryProtocol.CELL_PERIOD_NS).toInt()
                .coerceIn(0, payLanes[0].lastIndex)
            sampler.nextSnapshot = makeFourLaneSnapshot(ts, BooleanArray(4) { payLanes[it][cellIdx] })
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += framePeriodNs
        }
        assertThat(pipeline.state.value.status).isNotEqualTo(ReceiverStatus.CAPTURED)

        // Full rediscovery + valid burst captures cleanly!
        repeat(4) {
            sampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += framePeriodNs
        }
        feedFourLaneBurst(pipeline, sampler, ts, framePeriodNs, validFrame)
        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(pipeline.state.value.lastCapturedPacket!!.payloadBytes).isEqualTo(payload)
    }

    @Test
    fun pipeline_reversedStripOrientationInAutoMode_capturesGoldenVectorAndReportsReversedDirection() {
        val sampler = ScriptedBlobSampler()
        val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
        assertThat(pipeline.state.value.bitOrderMode).isEqualTo(BitOrderMode.AUTO)

        feedFourLaneBurst(
            pipeline = pipeline,
            sampler = sampler,
            startNs = 1_000_000_000L,
            framePeriodNs = 16_666_667L,
            frameBytes = goldenFrameBytes,
            reversed = true,
        )

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_4)
        assertThat(state.activeDirection).isEqualTo(DetectedBitDirection.REVERSED)

        val packet = state.lastCapturedPacket!!
        assertThat(packet.linkCrcValid).isTrue()
        assertThat(packet.payloadBytes).isEqualTo(goldenPayloadBytes)
        assertThat(state.debug.reversedLane.groupsDecoded).isEqualTo(13L)
    }

    @Test
    fun pipeline_continuousTime60FpsWithDiscoveryAndGuards_recoversExactGoldenPayload() {
        val sampler = ScriptedBlobSampler()
        val pipeline = OpticalReceiverPipeline(blobSampler = sampler)

        val framePeriodNs = 16_666_667L // 60 fps
        val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
        val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_4)
        val payLanes = FourBFiveB.encodeParallelLevels(goldenFrameBytes, streamCount = 4)

        val startNs = 1_000_000_000L
        val discStartNs = startNs + 2 * framePeriodNs
        val discEndNs = discStartNs + discLevels.size * cellNs
        val payStartNs = discEndNs + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
        val payEndNs = payStartNs + payLanes[0].size * cellNs
        val endNs = payEndNs + DiscoveryProtocol.TRAILING_PAUSE_NS

        var ts = startNs
        var capturedAtNs = -1L
        while (ts <= endNs) {
            sampler.nextSnapshot = sampleFourLaneAt(ts, discStartNs, discEndNs, payStartNs, payEndNs, discLevels, payLanes)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            if (capturedAtNs < 0L && pipeline.state.value.status == ReceiverStatus.CAPTURED) {
                capturedAtNs = ts
            }
            ts += framePeriodNs
        }

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_4)
        assertThat(state.activeDirection).isEqualTo(DetectedBitDirection.FORWARD)
        assertThat(capturedAtNs).isAtLeast(payStartNs)
        assertThat(capturedAtNs).isLessThan(endNs)
        assertThat(state.debug.forwardLane.groupsDecoded).isEqualTo(13L)
        val packet = state.lastCapturedPacket!!
        assertThat(packet.linkCrcValid).isTrue()
        assertThat(packet.payloadBytes).isEqualTo(goldenPayloadBytes)
    }

    @Test
    fun pipeline_continuousMode_capturesBackToBackBurstsWithoutManualRearm() {
        val sampler = ScriptedBlobSampler()
        var nowMs = 1_700_000_000_000L
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            clockNowEpochMs = { nowMs },
        )

        val framePeriodNs = 16_666_667L // 60 fps
        var ts = 1_000_000_000L

        val payload1 = "Hall Lamp #1".toByteArray(Charsets.UTF_8)
        val payload2 = "Couch Light #2".toByteArray(Charsets.UTF_8)
        val frame1 = OpticalProtocol.encodeFrameBytes(payload1)
        val frame2 = OpticalProtocol.encodeFrameBytes(payload2)

        // Burst #1 (Forward) — captured automatically on entry.
        ts = feedFourLaneBurst(
            pipeline = pipeline,
            sampler = sampler,
            startNs = ts,
            framePeriodNs = framePeriodNs,
            frameBytes = frame1,
            reversed = false,
        )
        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(pipeline.state.value.captureSequence).isEqualTo(1L)
        assertThat(pipeline.state.value.activeDirection).isEqualTo(DetectedBitDirection.FORWARD)
        assertThat(pipeline.state.value.lastCapturedPacket!!.payloadBytes).isEqualTo(payload1)

        // Burst #2 (Reversed) — NO setArmed(true) call! Pipeline continuously reacquires and captures #2.
        nowMs += 5_000L
        val burst2Statuses = mutableListOf<ReceiverStatus>()
        feedFourLaneBurst(
            pipeline = pipeline,
            sampler = sampler,
            startNs = ts,
            framePeriodNs = framePeriodNs,
            frameBytes = frame2,
            reversed = true,
            onFrameFed = { burst2Statuses.add(pipeline.state.value.status) },
        )

        assertThat(burst2Statuses).contains(ReceiverStatus.SIGNAL_DETECTED)
        assertThat(burst2Statuses).contains(ReceiverStatus.RECEIVING)
        val state2 = pipeline.state.value
        assertThat(state2.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state2.captureSequence).isEqualTo(2L)
        assertThat(state2.activeDirection).isEqualTo(DetectedBitDirection.REVERSED)
        assertThat(state2.lastCapturedPacket!!.payloadBytes).isEqualTo(payload2)
        assertThat(state2.captureHistory).hasSize(2)
        assertThat(state2.captureHistory[0].payloadBytes).isEqualTo(payload2)
        assertThat(state2.captureHistory[1].payloadBytes).isEqualTo(payload1)
    }

    private fun feedFourLaneBurst(
        pipeline: OpticalReceiverPipeline,
        sampler: ScriptedBlobSampler,
        startNs: Long,
        framePeriodNs: Long,
        frameBytes: ByteArray,
        reversed: Boolean = false,
        trailingPauseNs: Long = DiscoveryProtocol.TRAILING_PAUSE_NS,
        onFrameFed: (() -> Unit)? = null,
    ): Long {
        val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
        val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_4)
        val payLanes = FourBFiveB.encodeParallelLevels(frameBytes, streamCount = 4)

        var ts = startNs
        repeat(2) {
            sampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            onFrameFed?.invoke()
            ts += framePeriodNs
        }
        val discStart = ts
        val discEnd = discStart + discLevels.size * cellNs
        val payStart = discEnd + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
        val payEnd = payStart + payLanes[0].size * cellNs
        val endNs = payEnd + trailingPauseNs

        while (ts <= endNs) {
            sampler.nextSnapshot = sampleFourLaneAt(
                ts = ts,
                discStart = discStart,
                discEnd = discEnd,
                payStart = payStart,
                payEnd = payEnd,
                discLevels = discLevels,
                payLanes = payLanes,
                reversed = reversed,
            )
            pipeline.onFrame(dummyLuminanceFrame(ts))
            onFrameFed?.invoke()
            ts += framePeriodNs
        }
        return ts
    }

    private fun sampleFourLaneAt(
        ts: Long,
        discStart: Long,
        discEnd: Long,
        payStart: Long,
        payEnd: Long,
        discLevels: BooleanArray,
        payLanes: Array<BooleanArray>,
        reversed: Boolean = false,
    ): FrameBlobSnapshot {
        val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
        return when {
            ts < discStart -> makeUniformSnapshot(ts, 0.05f)
            ts < discEnd -> {
                val idx = ((ts - discStart) / cellNs).toInt().coerceIn(0, discLevels.lastIndex)
                makeUniformSnapshot(ts, if (discLevels[idx]) 0.95f else 0.05f)
            }
            ts < payStart -> makeUniformSnapshot(ts, 0.05f)
            ts < payEnd -> {
                val cellIdx = ((ts - payStart) / cellNs).toInt().coerceIn(0, payLanes[0].lastIndex)
                val physicalHighs = BooleanArray(4) { slot ->
                    val logicalLane = if (reversed) 3 - slot else slot
                    payLanes[logicalLane][cellIdx]
                }
                makeFourLaneSnapshot(ts, physicalHighs)
            }
            else -> makeUniformSnapshot(ts, 0.05f)
        }
    }

    private fun makeUniformSnapshot(timestampNs: Long, luminance: Float): FrameBlobSnapshot {
        val high = luminance >= 0.5f
        val channels = BlobRole.entries.mapIndexed { idx, role ->
            ChannelSample(role = role, luminance = luminance, isHigh = high, rawLuminance = luminance, laneIndex = idx)
        }
        return FrameBlobSnapshot(
            timestampNs = timestampNs,
            channels = channels,
            laneMask = if (high) 0xF else 0x0,
        )
    }

    private fun makeFourLaneSnapshot(
        timestampNs: Long,
        laneHighs: BooleanArray,
    ): FrameBlobSnapshot {
        var mask = 0
        val channels = BlobRole.entries.mapIndexed { idx, role ->
            val high = laneHighs[idx]
            if (high) mask = mask or (1 shl idx)
            val lum = if (high) 0.95f else 0.05f
            ChannelSample(role = role, luminance = lum, isHigh = high, rawLuminance = lum, laneIndex = idx)
        }
        return FrameBlobSnapshot(
            timestampNs = timestampNs,
            channels = channels,
            laneMask = mask,
        )
    }

    private fun dummyLuminanceFrame(ts: Long): LuminanceFrame = LuminanceFrame(
        width = 1,
        height = 1,
        yPlane = byteArrayOf(0),
        rowStride = 1,
        pixelStride = 1,
        rotationDegrees = 0,
        timestampNs = ts,
    )

    @Test
    fun pipeline_fourLaneBurst_emitsStreamSessionAndMonotonicProgressAcrossStages() {
        val sampler = ScriptedBlobSampler()
        val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
        pipeline.setArmed(true)

        val observedStages = mutableSetOf<DiscoveryStage>()
        var sawInactiveDuringDiscovery = false
        var sawActiveDuringHandover = false
        var maxHandoverProgress = 0f
        var maxSymbolsDuringPayload = 0
        var maxCellsDuringPayload = 0
        var maxElapsedMs = 0L
        val sessionIdsWhileActive = mutableSetOf<Long>()

        fun recordState() {
            val s = pipeline.state.value
            observedStages.add(s.discoveryStage)
            if (s.discoveryStage == DiscoveryStage.TRAINING ||
                s.discoveryStage == DiscoveryStage.READING_DESCRIPTOR
            ) {
                if (!s.isValidStreamActive) sawInactiveDuringDiscovery = true
            }
            if (s.discoveryStage == DiscoveryStage.PAYLOAD_GUARD) {
                if (s.isValidStreamActive) sawActiveDuringHandover = true
                if (s.discoveryStepProgress > maxHandoverProgress) {
                    maxHandoverProgress = s.discoveryStepProgress
                }
            }
            if (s.isValidStreamActive) {
                sessionIdsWhileActive.add(s.streamSessionId)
                if (s.streamElapsedMs > maxElapsedMs) maxElapsedMs = s.streamElapsedMs
            }
            if (s.discoveryStage == DiscoveryStage.PAYLOAD_PARALLEL) {
                if (s.symbolsReceivedInBurst > maxSymbolsDuringPayload) {
                    maxSymbolsDuringPayload = s.symbolsReceivedInBurst
                }
                if (s.symbolCellProgress > maxCellsDuringPayload) {
                    maxCellsDuringPayload = s.symbolCellProgress
                }
            }
        }

        val framePeriodNs = 16_666_667L
        val afterFirst = feedFourLaneBurst(
            pipeline = pipeline,
            sampler = sampler,
            frameBytes = goldenFrameBytes,
            startNs = 100_000_000L,
            framePeriodNs = framePeriodNs,
            onFrameFed = ::recordState,
        )

        assertThat(pipeline.state.value.captureSequence).isEqualTo(1L)
        assertThat(observedStages).contains(DiscoveryStage.READING_DESCRIPTOR)
        assertThat(observedStages).contains(DiscoveryStage.PAYLOAD_GUARD)
        assertThat(observedStages).contains(DiscoveryStage.PAYLOAD_PARALLEL)
        assertThat(sawInactiveDuringDiscovery).isTrue()
        assertThat(sawActiveDuringHandover).isTrue()
        assertThat(maxHandoverProgress).isGreaterThan(0.5f)
        assertThat(sessionIdsWhileActive).containsExactly(1L)
        assertThat(maxSymbolsDuringPayload).isAtLeast(4)
        assertThat(maxCellsDuringPayload).isAtLeast(1)
        assertThat(maxElapsedMs).isGreaterThan(100L)

        // After capture, live progress counters reset cleanly while streamSessionId stays monotonic.
        assertThat(pipeline.state.value.isValidStreamActive).isFalse()
        assertThat(pipeline.state.value.symbolsReceivedInBurst).isEqualTo(0)
        assertThat(pipeline.state.value.symbolCellProgress).isEqualTo(0)
        assertThat(pipeline.state.value.streamElapsedMs).isEqualTo(0L)
        assertThat(pipeline.state.value.streamSessionId).isEqualTo(1L)

        // A second valid stream increments streamSessionId to 2.
        feedFourLaneBurst(
            pipeline = pipeline,
            sampler = sampler,
            frameBytes = goldenFrameBytes,
            startNs = afterFirst + 100_000_000L,
            framePeriodNs = framePeriodNs,
            onFrameFed = ::recordState,
        )
        assertThat(pipeline.state.value.captureSequence).isEqualTo(2L)
        assertThat(pipeline.state.value.streamSessionId).isEqualTo(2L)
        assertThat(sessionIdsWhileActive).containsExactly(1L, 2L)
    }

    @Test
    fun pipeline_oneLaneMonochromeBurst_tracksHalfByteSymbolsAndCellProgress() {
        val sampler = ScriptedBlobSampler()
        val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
        pipeline.setArmed(true)

        val payload = byteArrayOf(0x12, 0x34, 0x56)
        val frameBytes = OpticalProtocol.encodeFrameBytes(payload)
        val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
        val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_1)
        val payLevels = FourBFiveB.encodeParallelLevels(frameBytes, streamCount = 1)[0]
        val framePeriodNs = 16_666_667L

        var sawOddSymbolCount = false
        var maxCellProgress = 0
        var maxSymbols = 0
        var sawStreamSession1 = false

        var ts = 100_000_000L
        repeat(2) {
            sampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += framePeriodNs
        }
        val discStart = ts
        val discEnd = discStart + discLevels.size * cellNs
        val payStart = discEnd + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
        val payEnd = payStart + payLevels.size * cellNs
        val endNs = payEnd + DiscoveryProtocol.TRAILING_PAUSE_NS

        while (ts <= endNs) {
            val lum = when {
                ts < discStart -> 0.05f
                ts < discEnd -> if (discLevels[((ts - discStart) / cellNs).toInt().coerceIn(0, discLevels.lastIndex)]) 0.95f else 0.05f
                ts < payStart -> 0.05f
                ts < payEnd -> if (payLevels[((ts - payStart) / cellNs).toInt().coerceIn(0, payLevels.lastIndex)]) 0.95f else 0.05f
                else -> 0.05f
            }
            sampler.nextSnapshot = makeUniformSnapshot(ts, lum)
            pipeline.onFrame(dummyLuminanceFrame(ts))

            val s = pipeline.state.value
            if (s.discoveryStage == DiscoveryStage.PAYLOAD_MONOCHROME) {
                if (s.streamSessionId == 1L) sawStreamSession1 = true
                if (s.symbolsReceivedInBurst % 2 == 1) sawOddSymbolCount = true
                if (s.symbolsReceivedInBurst > maxSymbols) maxSymbols = s.symbolsReceivedInBurst
                if (s.symbolCellProgress > maxCellProgress) maxCellProgress = s.symbolCellProgress
            }
            ts += framePeriodNs
        }

        assertThat(pipeline.state.value.captureSequence).isEqualTo(1L)
        assertThat(pipeline.state.value.lastCapturedPacket?.payloadBytes).isEqualTo(payload)
        assertThat(sawStreamSession1).isTrue()
        assertThat(sawOddSymbolCount).isTrue()
        assertThat(maxSymbols).isAtLeast(frameBytes.size * 2 - 1)
        assertThat(maxCellProgress).isAtLeast(3)
        assertThat(pipeline.state.value.symbolsReceivedInBurst).isEqualTo(0)
        assertThat(pipeline.state.value.streamElapsedMs).isEqualTo(0L)
    }

    @Test
    fun capturedOpticalPacket_implementsSmokeSignalPacketContract() {
        val packet: SmokeSignalPacket = CapturedOpticalPacket(
            payloadBytes = goldenPayloadBytes,
            rawFrameBytes = goldenFrameBytes,
            profile = OpticalProfile.LANES_4,
            direction = DetectedBitDirection.FORWARD,
            linkCrcValid = true,
            capturedAtEpochMs = 1_700_000_000_000L,
        )
        assertThat(packet.medium).isEqualTo(SmokeSignalMedium.OPTICAL)
        assertThat(packet.payloadBytes).isEqualTo(goldenPayloadBytes)
        assertThat(packet.rawFrameBytes).isEqualTo(goldenFrameBytes)
        assertThat(packet.isValidPacket).isTrue()
        assertThat(packet.capturedAtEpochMs).isEqualTo(1_700_000_000_000L)
    }

    private class ScriptedBlobSampler : BlobSampler {
        lateinit var nextSnapshot: FrameBlobSnapshot
        override fun sample(frame: LuminanceFrame, regions: List<BlobRegion>): FrameBlobSnapshot = nextSnapshot
        override fun reset() = Unit
    }
}
