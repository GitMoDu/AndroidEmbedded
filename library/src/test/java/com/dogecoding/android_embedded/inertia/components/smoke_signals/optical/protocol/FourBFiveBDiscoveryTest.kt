package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol

import com.dogecoding.android_embedded.inertia.components.smoke_signals.ReceiverStatus
import com.dogecoding.android_embedded.inertia.components.smoke_signals.ScannerEventKind
import com.dogecoding.android_embedded.inertia.components.smoke_signals.ScannerNotificationEvent
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobDetectionResult
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobDetector
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobRegion
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobRole
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobSampler
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.ChannelSample
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.DetectedBitDirection
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.FrameBlobSnapshot
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.LuminanceFrame
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.NormalizedPoint
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.OpticalStripTracker
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.RoiBlobSampler
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripCutoutQuad
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.TrackingStatus
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

@RunWith(JUnit4::class)
class FourBFiveBDiscoveryTest {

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

    // ------------------------------------------------------------------------
    // 1. DC-Balanced 4B/5B Mapping, Discovery v1 Profiles & Exact Timings
    // ------------------------------------------------------------------------

    @Test
    fun fourBFiveB_exactBalancedMappingAndInvalidGroupRejection() {
        val expectedHex = intArrayOf(
            0x05, 0x06, 0x09, 0x0A,
            0x0B, 0x0C, 0x0D, 0x0E,
            0x11, 0x12, 0x13, 0x14,
            0x15, 0x16, 0x19, 0x1A,
        )
        val validDataSet = expectedHex.toSet()

        for (nibble in 0..15) {
            val code = FourBFiveB.encodeNibble(nibble)
            assertThat(code).isEqualTo(expectedHex[nibble])
            assertThat(FourBFiveB.decodeGroup(code)).isEqualTo(nibble)
            // Complement symmetry: encode(n xor 0xF) == encode(n) xor 0x1F
            assertThat(FourBFiveB.encodeNibble(nibble xor 0xF)).isEqualTo(code xor 0x1F)
            val weight = Integer.bitCount(code)
            assertThat(weight).isIn(2..3)
        }

        // Max flat run across any concatenation of data codes must be <= 4
        for (a in expectedHex) {
            for (b in expectedHex) {
                val concat = (a shl 5) or b
                var run = 1
                var maxRun = 1
                for (bit in 8 downTo 0) {
                    val prev = (concat ushr (bit + 1)) and 1
                    val cur = (concat ushr bit) and 1
                    run = if (cur == prev) run + 1 else 1
                    if (run > maxRun) maxRun = run
                }
                assertThat(maxRun).isAtMost(4)
            }
        }

        // Out-of-band T symbol (0x07 = 00111) decodes to TERMINATE_SYMBOL (16).
        assertThat(FourBFiveB.encodeSymbol(FourBFiveB.TERMINATE_SYMBOL)).isEqualTo(FourBFiveB.TERMINATE_GROUP)
        assertThat(FourBFiveB.decodeGroup(FourBFiveB.TERMINATE_GROUP)).isEqualTo(FourBFiveB.TERMINATE_SYMBOL)

        // All other 15 5-bit codes (including 0x00 and 0x1F) must be rejected.
        for (group in 0..31) {
            if (group !in validDataSet && group != FourBFiveB.TERMINATE_GROUP) {
                assertThat(FourBFiveB.decodeGroup(group)).isEqualTo(FourBFiveB.INVALID_GROUP)
            }
        }

        // Verify byte bit order: high nibble first, each 5-bit group MSB first.
        // Byte 0x52 -> high=0x5 (0x0C = 01100), low=0x2 (0x09 = 01001)
        val expectedBits = booleanArrayOf(
            false, true, true, false, false,
            false, true, false, false, true,
        )
        val sampleByte = byteArrayOf(0x52)
        for (i in 0 until 10) {
            assertThat(FourBFiveB.getBit(sampleByte, i)).isEqualTo(expectedBits[i])
        }
    }

    @Test
    fun discoveryV1Profiles_acceptAll14Profiles_rejectReservedAndUnsupportedVersions_verifyTimings() {
        assertThat(DiscoveryProtocol.VERSION).isEqualTo(1)
        assertThat(DiscoveryProtocol.CELL_PERIOD_US).isEqualTo(25_000L)
        assertThat(DiscoveryProtocol.PAYLOAD_HANDOVER_US).isEqualTo(50_000L)
        assertThat(DiscoveryProtocol.TRAILING_PAUSE_US).isEqualTo(50_000L)
        assertThat(DiscoveryProtocol.SYNC_TOGGLE_CELLS).isEqualTo(4)
        assertThat(DiscoveryProtocol.PREFIX_CELLS).isEqualTo(7)
        assertThat(DiscoveryProtocol.PROFILE_CELLS).isEqualTo(5)
        assertThat(DiscoveryProtocol.ENCODED_CELLS).isEqualTo(12)

        // Exact v1 discovery duration = 12 * 25,000 us = 300,000 us (+ 50 ms handover = 350 ms)
        val discoveryUs = DiscoveryProtocol.ENCODED_CELLS * DiscoveryProtocol.CELL_PERIOD_US
        assertThat(discoveryUs).isEqualTo(300_000L)
        assertThat((discoveryUs + DiscoveryProtocol.PAYLOAD_HANDOVER_US) / 1_000_000.0)
            .isWithin(0.001).of(0.35)

        val expectedMono = listOf(
            Triple(1, OpticalProfile.LANES_1, 0x00),
            Triple(2, OpticalProfile.LANES_2, 0x01),
            Triple(4, OpticalProfile.LANES_4, 0x02),
            Triple(8, OpticalProfile.LANES_8, 0x03),
            Triple(16, OpticalProfile.LANES_16, 0x04),
            Triple(32, OpticalProfile.LANES_32, 0x05),
            Triple(64, OpticalProfile.LANES_64, 0x06),
        )
        for ((lanes, profile, profileId) in expectedMono) {
            val res = DiscoveryProtocol.validateProfile(version = 1, profileId = profileId)
            assertThat(res).isInstanceOf(DiscoveryProtocol.ValidationResult.Valid::class.java)
            val desc = (res as DiscoveryProtocol.ValidationResult.Valid).descriptor
            assertThat(desc.version).isEqualTo(1)
            assertThat(desc.profileId).isEqualTo(profileId)
            assertThat(desc.laneCount).isEqualTo(lanes)
            assertThat(desc.isRgb).isFalse()
            assertThat(desc.profile).isEqualTo(profile)
            assertThat(profile.nominalBitsPerSecond).isEqualTo(32 * lanes)
        }

        val expectedRgb = listOf(
            OpticalProfile.RGB_1 to 0x08,
            OpticalProfile.RGB_2 to 0x09,
            OpticalProfile.RGB_4 to 0x0A,
            OpticalProfile.RGB_8 to 0x0B,
            OpticalProfile.RGB_16 to 0x0C,
            OpticalProfile.RGB_32 to 0x0D,
            OpticalProfile.RGB_64 to 0x0E,
        )
        for ((profile, profileId) in expectedRgb) {
            val res = DiscoveryProtocol.validateProfile(version = 1, profileId = profileId)
            assertThat(res).isInstanceOf(DiscoveryProtocol.ValidationResult.Valid::class.java)
            val desc = (res as DiscoveryProtocol.ValidationResult.Valid).descriptor
            assertThat(desc.profile).isEqualTo(profile)
            assertThat(desc.isRgb).isTrue()
            assertThat(desc.laneCount).isEqualTo(profile.laneCount)
            assertThat(desc.streamCount).isEqualTo(profile.laneCount * 3)
        }

        // Golden 25-byte frame (23 B payload + 2 B Fletcher-16):
        // 1-lane: 50 nibbles + 1 T = 51 groups = 255 cells -> (12 + 255) * 25 ms + 100 ms = 6.775 s
        // 4-lane: 50 / 4 + 1 = 13 groups = 65 cells -> (12 + 65) * 25 ms + 100 ms = 2.025 s
        assertThat(DiscoveryProtocol.nominalDurationUs(goldenFrameBytes.size, OpticalProfile.LANES_1))
            .isEqualTo(6_775_000L)
        assertThat(DiscoveryProtocol.nominalDurationUs(goldenFrameBytes.size, OpticalProfile.LANES_4))
            .isEqualTo(2_025_000L)
        assertThat(DiscoveryProtocol.nominalDurationUs(goldenFrameBytes.size, OpticalProfile.RGB_1))
            .isLessThan(DiscoveryProtocol.nominalDurationUs(goldenFrameBytes.size, OpticalProfile.LANES_1))

        // Reject reserved profile IDs (0x07, 0x0F) and unsupported versions
        for (reserved in intArrayOf(0x07, 0x0F, -1, 16)) {
            assertThat(DiscoveryProtocol.validateProfile(version = 1, profileId = reserved))
                .isInstanceOf(DiscoveryProtocol.ValidationResult.Invalid::class.java)
        }
        for (badVer in intArrayOf(0, 2, 3, 6)) {
            assertThat(DiscoveryProtocol.validateProfile(version = badVer, profileId = 0x00))
                .isInstanceOf(DiscoveryProtocol.ValidationResult.Invalid::class.java)
        }
    }

    @Test
    fun parallelNibblePerStreamMapping_matchesSpecAcrossAllStreamCounts() {
        // N = 4 streams, bytes [0x12, 0x34] (4 nibbles = exact multiple -> 2 groups, final group all-T)
        val exact = byteArrayOf(0x12, 0x34)
        assertThat(FourBFiveB.parallelGroupCount(exact.size, streamCount = 4)).isEqualTo(2)
        assertThat(FourBFiveB.extractGroupStreamSymbols(exact, streamCount = 4, groupIndex = 0).toList())
            .containsExactly(0x1, 0x2, 0x3, 0x4).inOrder()
        assertThat(FourBFiveB.extractGroupStreamSymbols(exact, streamCount = 4, groupIndex = 1).toList())
            .containsExactly(
                FourBFiveB.TERMINATE_SYMBOL,
                FourBFiveB.TERMINATE_SYMBOL,
                FourBFiveB.TERMINATE_SYMBOL,
                FourBFiveB.TERMINATE_SYMBOL,
            ).inOrder()

        // N = 4 streams, bytes [0x12, 0x34, 0x56] (6 nibbles -> 2 groups, final group [5, 6, T, T])
        val partial = byteArrayOf(0x12, 0x34, 0x56)
        assertThat(FourBFiveB.parallelGroupCount(partial.size, streamCount = 4)).isEqualTo(2)
        assertThat(FourBFiveB.extractGroupStreamSymbols(partial, streamCount = 4, groupIndex = 1).toList())
            .containsExactly(0x5, 0x6, FourBFiveB.TERMINATE_SYMBOL, FourBFiveB.TERMINATE_SYMBOL).inOrder()

        // Direct-NRZ 1-lane monochrome matches parallel streamCount = 1 bit-for-bit
        val monoLevels = FourBFiveB.encodeMonochromeLevels(goldenFrameBytes)
        val parallel1 = FourBFiveB.encodeParallelLevels(goldenFrameBytes, streamCount = 1)[0]
        assertThat(parallel1).isEqualTo(monoLevels)

        // Verify OpticalPacketFramer.onGroupSymbols round-trip across ALL 14 profiles (mono + RGB),
        // forward & reversed, and varied payload lengths (including 1 B minimum and exact multiples).
        val testLengths = intArrayOf(1, 2, 3, 5, 7, 9, 15, 17, 23)
        for (profile in OpticalProfile.entries) {
            val streams = profile.streamCount
            val channelsPerRegion = profile.channelsPerRegion
            val regionCount = profile.laneCount
            for (len in testLengths) {
                val payload = ByteArray(len) { ((it * 37 + 13) and 0xFF).toByte() }
                val frame = OpticalProtocol.encodeFrameBytes(payload)
                val groupCount = FourBFiveB.parallelGroupCount(frame.size, streams)

                for (reversed in if (regionCount == 1) listOf(false) else listOf(false, true)) {
                    val framer = OpticalPacketFramer()
                    var completed: FramerEvent.PacketComplete? = null
                    for (g in 0 until groupCount) {
                        val logical = FourBFiveB.extractGroupStreamSymbols(frame, streams, g)
                        val physical = IntArray(streams) { physIdx ->
                            if (!reversed) {
                                logical[physIdx]
                            } else if (channelsPerRegion == 1) {
                                logical[streams - 1 - physIdx]
                            } else {
                                val physReg = physIdx / channelsPerRegion
                                val ch = physIdx % channelsPerRegion
                                logical[(regionCount - 1 - physReg) * channelsPerRegion + ch]
                            }
                        }
                        val ev = framer.onGroupSymbols(
                            symbols = physical,
                            reversed = reversed,
                            channelsPerRegion = channelsPerRegion,
                        )
                        if (g < groupCount - 1) {
                            assertThat(ev).isInstanceOf(FramerEvent.Receiving::class.java)
                        } else {
                            completed = ev as FramerEvent.PacketComplete
                        }
                    }
                    assertThat(completed).isNotNull()
                    assertThat(completed!!.linkCrcValid).isTrue()
                    assertThat(completed.payloadBytes).isEqualTo(payload)
                }
            }
        }
    }

    @Test
    fun directNrzDiscoveryEncoding_exact12Cells_andExtendedSyncCompatibility() {
        for (profile in OpticalProfile.entries) {
            val levels = DiscoveryProtocol.encodeDiscoveryLevels(profile)
            assertThat(levels.size).isEqualTo(12)
            // Cells 0..6: 1 0 1 0 1 1 0
            assertThat(levels.slice(0..6))
                .containsExactly(true, false, true, false, true, true, false)
                .inOrder()
            // Cells 7..11: 5-bit balanced 4B/5B code of profileId
            val expectedCode = FourBFiveB.encodeNibble(profile.profileId)
            var decodedCode = 0
            for (i in 0 until 5) {
                decodedCode = (decodedCode shl 1) or if (levels[7 + i]) 1 else 0
            }
            assertThat(decodedCode).isEqualTo(expectedCode)
        }

        // Future extended alternating sync (`1 0 1 0 1 0 1 1 0`, 14 cells) must lock & decode identically!
        val frameDtNs = 16_666_667L
        val decoder = FourBFiveBDecoder()
        val extLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_4, extraSyncPairs = 1)
        assertThat(extLevels.size).isEqualTo(14)

        var ts = 1_000_000_000L
        repeat(3) {
            decoder.process(ts, 0.05f)
            ts += frameDtNs
        }
        val dStart = ts
        val dEnd = dStart + extLevels.size * DiscoveryProtocol.CELL_PERIOD_NS
        var validated: FourBFiveBDecodeEvent.DescriptorValidated? = null
        while (ts < dEnd + 2 * DiscoveryProtocol.CELL_PERIOD_NS) {
            val idx = ((ts - dStart) / DiscoveryProtocol.CELL_PERIOD_NS).toInt()
            val high = idx in extLevels.indices && extLevels[idx]
            val ev = decoder.process(ts, if (high) 0.92f else 0.05f)
            if (ev is FourBFiveBDecodeEvent.DescriptorValidated) validated = ev
            ts += frameDtNs
        }
        assertThat(validated).isNotNull()
        assertThat(validated!!.descriptor.profile).isEqualTo(OpticalProfile.LANES_4)
        assertThat(validated.prefixCells).isEqualTo(9)
    }

    // ------------------------------------------------------------------------
    // 2. 1-Lane Monochrome at 60 / 90 / 120 fps & 59.5 fps Beating
    // ------------------------------------------------------------------------

    @Test
    fun lanes1Monochrome_immediateStartNoLeadingGuard_at60_90_120FpsAnd59_5FpsBeating() {
        val framePeriods = listOf(
            16_666_667L to "60fps",
            11_111_111L to "90fps",
            8_333_333L to "120fps",
            16_806_723L to "59.5fps-beating",
        )
        val phaseOffsetsNs = listOf(0L, 4_000_000L, 9_500_000L, 15_000_000L)

        for ((frameDtNs, _) in framePeriods) {
            for (phaseOffsetNs in phaseOffsetsNs) {
                val sampler = ScriptedBlobSampler()
                val pipeline = OpticalReceiverPipeline(blobSampler = sampler)

                val waveform = buildMonochromeFullWaveform(
                    profile = OpticalProfile.LANES_1,
                    frameBytes = goldenFrameBytes,
                )

                val startNs = 1_000_000_000L
                var ts = startNs

                repeat(2) {
                    sampler.nextSnapshot = makeUniformSnapshot(ts, 0.22f)
                    pipeline.onFrame(dummyLuminanceFrame(ts))
                    ts += frameDtNs
                }

                val burstOriginNs = ts - phaseOffsetNs
                var sawHandover = false
                var sawMonoPayload = false
                var capturedAtRelNs = -1L

                while (ts <= burstOriginNs + waveform.totalDurationNs) {
                    val tRel = ts - burstOriginNs
                    val level = waveform.sampleWithRollingShutter(
                        tRelNs = tRel,
                        lowVal = 0.22f,
                        highVal = 0.86f,
                        shutterSpanNs = 3_000_000L,
                    )
                    sampler.nextSnapshot = makeUniformSnapshot(ts, level)
                    pipeline.onFrame(dummyLuminanceFrame(ts))

                    val st = pipeline.state.value
                    if (st.discoveryStage == DiscoveryStage.PAYLOAD_GUARD) sawHandover = true
                    if (st.discoveryStage == DiscoveryStage.PAYLOAD_MONOCHROME) sawMonoPayload = true
                    if (capturedAtRelNs < 0L && st.status == ReceiverStatus.CAPTURED) {
                        capturedAtRelNs = tRel
                    }
                    ts += frameDtNs
                }

                assertThat(sawHandover).isTrue()
                assertThat(sawMonoPayload).isTrue()
                assertThat(capturedAtRelNs).isAtLeast(0L)
                assertThat(capturedAtRelNs).isLessThan(waveform.totalDurationNs)

                val finalState = pipeline.state.value
                assertThat(finalState.status).isEqualTo(ReceiverStatus.CAPTURED)
                assertThat(finalState.activeProfile).isEqualTo(OpticalProfile.LANES_1)

                val packet = finalState.lastCapturedPacket!!
                assertThat(packet.linkCrcValid).isTrue()
                assertThat(packet.payloadBytes).isEqualTo(goldenPayloadBytes)
            }
        }
    }

    // ------------------------------------------------------------------------
    // 3. All 7 Lane Counts (1, 2, 4, 8, 16, 32, 64), Orientations & Ambiguity
    // ------------------------------------------------------------------------

    @Test
    fun allSevenLaneCounts_at60Fps_forwardAndReversed_includingOddAndExactMultipleLengths() {
        val frameDtNs = 16_666_667L // 60 fps

        val payloads = listOf(
            goldenPayloadBytes,
            byteArrayOf(0x7A), // 1-byte minimum (3 frame bytes = 6 nibbles)
            ByteArray(14) { (0xA0 + it).toByte() }, // 16 frame bytes = 32 nibbles (exact multiple of 2, 4, 8, 16, 32)
        )

        for (profile in OpticalProfile.entries.filter { !it.isRgb }) {
            val lanes = profile.laneCount
            val orientations = if (lanes == 1) listOf(false) else listOf(false, true)

            for ((packetIdx, payload) in payloads.withIndex()) {
                val frameBytes = OpticalProtocol.encodeFrameBytes(payload)
                for (reversed in orientations) {
                    if (reversed && packetIdx != 0) continue

                    val sampler = ScriptedBlobSampler()
                    val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
                    val waveform = buildParallelFullWaveform(
                        profile = profile,
                        frameBytes = frameBytes,
                        reversed = reversed,
                    )

                    val laneLows = FloatArray(lanes) { 0.08f }
                    val laneHighs = FloatArray(lanes) { 0.90f }

                    var ts = 1_000_000_000L
                    repeat(2) {
                        sampler.nextSnapshot = makeParallelLuminanceSnapshot(ts, laneLows)
                        pipeline.onFrame(dummyLuminanceFrame(ts))
                        ts += frameDtNs
                    }
                    val origin = ts
                    var capturedRelNs = -1L
                    while (ts <= origin + waveform.totalDurationNs) {
                        val tRel = ts - origin
                        val lums = waveform.sampleLanes(tRel, laneLows, laneHighs)
                        sampler.nextSnapshot = makeParallelLuminanceSnapshot(ts, lums)
                        pipeline.onFrame(dummyLuminanceFrame(ts))
                        if (capturedRelNs < 0L && pipeline.state.value.status == ReceiverStatus.CAPTURED) {
                            capturedRelNs = tRel
                        }
                        ts += frameDtNs
                    }

                    val state = pipeline.state.value
                    assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
                    assertThat(state.activeProfile).isEqualTo(profile)
                    if (lanes >= 2) {
                        assertThat(state.activeDirection).isEqualTo(
                            if (reversed) DetectedBitDirection.REVERSED else DetectedBitDirection.FORWARD,
                        )
                    }
                    assertThat(capturedRelNs).isAtLeast(0L)
                    assertThat(capturedRelNs).isLessThan(waveform.totalDurationNs)

                    val packet = state.lastCapturedPacket!!
                    assertThat(packet.linkCrcValid).isTrue()
                    assertThat(packet.payloadBytes).isEqualTo(payload)
                }
            }
        }
    }

    @Test
    fun dualOrientationAmbiguity_differingCrcValidCandidatesAreRejected_invalidReversedDoesNotBlockForward() = runBlocking {
        val frameDtNs = 16_666_667L // 60 fps

        fun reverse4StreamGroups(frame: ByteArray): ByteArray {
            require(frame.size % 2 == 0)
            val out = ByteArray(frame.size)
            var i = 0
            while (i < frame.size) {
                val b0 = frame[i].toInt() and 0xFF
                val b1 = frame[i + 1].toInt() and 0xFF
                val n0 = b0 ushr 4
                val n1 = b0 and 0xF
                val n2 = b1 ushr 4
                val n3 = b1 and 0xF
                // Reversed streams: [n3, n2, n1, n0]
                out[i] = ((n3 shl 4) or n2).toByte()
                out[i + 1] = ((n1 shl 4) or n0).toByte()
                i += 2
            }
            return out
        }

        // Deterministically find a 4-byte payload (6-byte frame -> 3 groups + 1 all-T group)
        // whose 4-lane reversed nibble order ALSO produces a valid Fletcher-16 with a DIFFERENT payload!
        var ambiguousFrame: ByteArray? = null
        outer@ for (x in 1..255) {
            for (y in 0..255) {
                val candPayload = byteArrayOf(0x12, 0x34, x.toByte(), y.toByte())
                val candFrame = OpticalProtocol.encodeFrameBytes(candPayload)
                val revFrame = reverse4StreamGroups(candFrame)
                val revPayload = revFrame.copyOf(4)
                if (!revPayload.contentEquals(candPayload)) {
                    val revExpected = OpticalPacketFramer.computeFletcher16(revPayload)
                    val revGot = (revFrame[4].toInt() and 0xFF) or ((revFrame[5].toInt() and 0xFF) shl 8)
                    if (revExpected == revGot) {
                        ambiguousFrame = candFrame
                        break@outer
                    }
                }
            }
        }
        assertThat(ambiguousFrame).isNotNull()

        // Case 1: Both Forward and Reversed terminate on the exact same all-T group with
        // DIFFERENT CRC-valid payloads -> MUST report Ambiguous ERROR!
        run {
            val sampler = ScriptedBlobSampler()
            val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
            val emitted = mutableListOf<ScannerNotificationEvent>()
            val job = launch(Dispatchers.Unconfined) { pipeline.events.collect { emitted.add(it) } }

            val waveform = buildParallelFullWaveform(
                profile = OpticalProfile.LANES_4,
                frameBytes = ambiguousFrame!!,
            )
            var ts = 1_000_000_000L
            repeat(2) {
                sampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
                pipeline.onFrame(dummyLuminanceFrame(ts))
                ts += frameDtNs
            }
            val origin = ts
            while (ts <= origin + waveform.totalDurationNs) {
                val lums = waveform.sampleLanes(ts - origin, FloatArray(4) { 0.05f }, FloatArray(4) { 0.92f })
                sampler.nextSnapshot = makeParallelLuminanceSnapshot(ts, lums)
                pipeline.onFrame(dummyLuminanceFrame(ts))
                ts += frameDtNs
            }

            assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.ERROR)
            assertThat(pipeline.state.value.lastCapturedPacket).isNull()
            assertThat(pipeline.state.value.lastError).contains("Ambiguous")
            assertThat(pipeline.state.value.discoveryStage).isEqualTo(DiscoveryStage.SEEK_DISCOVERY)
            assertThat(emitted.any { it.kind == ScannerEventKind.FRAME_FAILED }).isTrue()
            job.cancel()
        }

        // Case 2: Normal even-byte payload where Forward is CRC-valid and Reversed fails CRC ->
        // Forward MUST be accepted cleanly!
        run {
            val normalPayload = byteArrayOf(0x11, 0x22, 0x33, 0x44)
            val normalFrame = OpticalProtocol.encodeFrameBytes(normalPayload)
            val sampler = ScriptedBlobSampler()
            val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
            val waveform = buildParallelFullWaveform(
                profile = OpticalProfile.LANES_4,
                frameBytes = normalFrame,
            )
            var ts = 1_000_000_000L
            repeat(2) {
                sampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
                pipeline.onFrame(dummyLuminanceFrame(ts))
                ts += frameDtNs
            }
            val origin = ts
            while (ts <= origin + waveform.totalDurationNs) {
                val lums = waveform.sampleLanes(ts - origin, FloatArray(4) { 0.05f }, FloatArray(4) { 0.92f })
                sampler.nextSnapshot = makeParallelLuminanceSnapshot(ts, lums)
                pipeline.onFrame(dummyLuminanceFrame(ts))
                ts += frameDtNs
            }

            assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(pipeline.state.value.activeDirection).isEqualTo(DetectedBitDirection.FORWARD)
            assertThat(pipeline.state.value.lastCapturedPacket!!.payloadBytes).isEqualTo(normalPayload)
        }
    }

    @Test
    fun unsupportedVersionAndReservedProfiles_areRejectedAndNeverDispatchPayload_thenV1RecoversCleanly() {
        val sampler = ScriptedBlobSampler()
        val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
        val frameDtNs = 16_666_667L // 60 fps
        var ts = 1_000_000_000L

        val badDiscoveries = listOf(
            // v2 (hold 3 ones: 1 0 1 1 1 0) + LANES_4 profile
            DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_4, version = 2),
            // v3 (hold 4 ones: 1 0 1 1 1 1 0) + LANES_4 profile
            DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_4, version = 3),
            // v1 + reserved profile 0x07 (code 0x0E)
            buildCustomDiscoveryLevels(version = 1, profileCode5 = FourBFiveB.encodeNibble(0x07)),
            // v1 + reserved profile 0x0F (code 0x1A)
            buildCustomDiscoveryLevels(version = 1, profileCode5 = FourBFiveB.encodeNibble(0x0F)),
            // v1 + invalid 4B/5B profile code 0x1F (11111)
            buildCustomDiscoveryLevels(version = 1, profileCode5 = 0x1F),
            // v1 + T symbol in profile slot (0x07 = 00111)
            buildCustomDiscoveryLevels(version = 1, profileCode5 = FourBFiveB.TERMINATE_GROUP),
        )

        for (discLevels in badDiscoveries) {
            ts = feedLevels(pipeline, sampler, ts, frameDtNs, discLevels)
            assertThat(pipeline.state.value.activeProfile).isNull()
            assertThat(pipeline.state.value.status).isNotEqualTo(ReceiverStatus.CAPTURED)
            assertThat(pipeline.state.value.lastCapturedPacket).isNull()
            assertThat(pipeline.state.value.discoveryStage).isEqualTo(DiscoveryStage.SEEK_DISCOVERY)
        }

        // Immediately following valid v1 4-lane burst captures cleanly!
        repeat(4) {
            sampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
        }
        val validWaveform = buildParallelFullWaveform(
            profile = OpticalProfile.LANES_4,
            frameBytes = goldenFrameBytes,
        )
        val origin2 = ts
        while (ts <= origin2 + validWaveform.totalDurationNs) {
            val lums = validWaveform.sampleLanes(ts - origin2, FloatArray(4) { 0.05f }, FloatArray(4) { 0.92f })
            sampler.nextSnapshot = makeParallelLuminanceSnapshot(ts, lums)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
        }
        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(pipeline.state.value.activeProfile).isEqualTo(OpticalProfile.LANES_4)
        assertThat(pipeline.state.value.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayloadBytes)
    }

    @Test
    fun lanes4_at60_90_120FpsAnd59_5FpsBeating_withVignettingRollingShutterSkewAndJitter() {
        val framePeriods = listOf(
            16_666_667L to "60fps",
            11_111_111L to "90fps",
            8_333_333L to "120fps",
            16_806_723L to "59.5fps-beating",
        )
        val laneLows = floatArrayOf(0.18f, 0.22f, 0.20f, 0.16f)
        val laneHighs = floatArrayOf(0.58f, 0.88f, 0.90f, 0.60f)
        val laneSkewsNs = longArrayOf(0L, 850_000L, 1_700_000L, 2_500_000L)

        for ((frameDtNs, _) in framePeriods) {
            val phaseOffsets = listOf(0L, 4_500_000L, 10_000_000L, 15_000_000L)

            for ((pIdx, phaseOffsetNs) in phaseOffsets.withIndex()) {
                val sampler = ScriptedBlobSampler()
                val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
                val waveform = buildParallelFullWaveform(
                    profile = OpticalProfile.LANES_4,
                    frameBytes = goldenFrameBytes,
                )
                val rng = Random(1000L + frameDtNs + pIdx)
                val maxJitterNs = 750_000L

                val burstOriginNs = 1_000_000_000L + 3 * frameDtNs - phaseOffsetNs
                var nominalTs = 1_000_000_000L
                var lastSentTs = nominalTs - frameDtNs

                while (nominalTs <= burstOriginNs + waveform.totalDurationNs) {
                    val jitter = ((rng.nextDouble() * 2.0 - 1.0) * maxJitterNs).toLong()
                    val ts = (nominalTs + jitter).coerceAtLeast(lastSentTs + 1_000_000L)
                    lastSentTs = ts
                    val tRel = ts - burstOriginNs
                    val lums = waveform.sampleLanes(
                        tRelNs = tRel,
                        laneLow = laneLows,
                        laneHigh = laneHighs,
                        laneSkewNs = laneSkewsNs,
                        shutterSpanNs = 1_250_000L,
                    )
                    sampler.nextSnapshot = makeParallelLuminanceSnapshot(ts, lums)
                    pipeline.onFrame(dummyLuminanceFrame(ts))
                    nominalTs += frameDtNs
                }

                val state = pipeline.state.value
                assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
                assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_4)
                val packet = state.lastCapturedPacket!!
                assertThat(packet.linkCrcValid).isTrue()
                assertThat(packet.payloadBytes).isEqualTo(goldenPayloadBytes)
            }
        }
    }

    @Test
    fun parallelLaneDecoder_invalid4B5BGroupOnAnyLane_failsClearsStateAndRecovers() {
        val frameDtNs = 16_666_667L // 60 fps

        for (badLane in 0 until 4) {
            val decoder = ParallelLaneDecoder()
            val payloadStartNs = 2_000_000_000L
            val cellNs = DiscoveryProtocol.CELL_PERIOD_NS

            decoder.start(
                laneCount = 4,
                payloadStartNs = payloadStartNs,
                initialLaneLow = FloatArray(4) { 0.05f },
                initialLaneHigh = FloatArray(4) { 0.92f },
                prevFrameTimestampNs = payloadStartNs - frameDtNs,
                prevFrameValues = FloatArray(4) { 0.05f },
            )

            // Group 0: bytes [0x12, 0x34] -> nibbles [1, 2, 3, 4]
            // Group 1: inject invalid 5-bit group (00000 on badLane; valid 0xA on other lanes)
            val group0Lanes = FourBFiveB.encodeParallelLevels(byteArrayOf(0x12, 0x34), streamCount = 4)
            val combined = Array(4) { l ->
                val out = BooleanArray(10)
                for (c in 0 until 5) out[c] = group0Lanes[l][c]
                val code5 = if (l == badLane) 0x00 else FourBFiveB.encodeNibble(0xA)
                for (b in 0 until 5) {
                    out[5 + b] = ((code5 ushr (4 - b)) and 1) != 0
                }
                out
            }

            var ts = payloadStartNs
            var sawGroup0 = false
            var sawInvalidFail = false
            val endNs = payloadStartNs + 12 * cellNs
            while (ts < endNs) {
                val cellIdx = ((ts - payloadStartNs) / cellNs).toInt()
                val vals = FloatArray(4) { l ->
                    val high = cellIdx in 0 until 10 && combined[l][cellIdx]
                    if (high) 0.92f else 0.05f
                }
                when (val ev = decoder.process(ts, vals)) {
                    is ParallelLaneEvent.GroupDecoded -> {
                        sawGroup0 = true
                        assertThat(ev.nibbles.toList()).containsExactly(0x1, 0x2, 0x3, 0x4).inOrder()
                    }
                    is ParallelLaneEvent.Failed -> {
                        sawInvalidFail = true
                        assertThat(ev.reason).contains("Invalid 4B/5B group")
                        assertThat(ev.reason).contains("stream $badLane")
                        assertThat(decoder.isActive).isFalse()
                        break
                    }
                    ParallelLaneEvent.None -> Unit
                }
                ts += frameDtNs
            }

            assertThat(sawGroup0).isTrue()
            assertThat(sawInvalidFail).isTrue()
        }
    }

    // ------------------------------------------------------------------------
    // 4. False Sync, Handover Violations, Invalid Groups, Reset & Truncation
    // ------------------------------------------------------------------------

    @Test
    fun falseSyncAndMalformedDiscovery_neverDispatchPayloadAndRecoverOnNextValidDiscovery() = runBlocking {
        val sampler = ScriptedBlobSampler()
        val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
        val emitted = mutableListOf<ScannerNotificationEvent>()
        val collectJob = launch(Dispatchers.Unconfined) {
            pipeline.events.collect { emitted.add(it) }
        }

        val frameDtNs = 16_666_667L // 60 fps
        var ts = 1_000_000_000L

        // A) Short single flash (1 0 0 0) must NEVER lock version/profile.
        ts = feedLevels(pipeline, sampler, ts, frameDtNs, booleanArrayOf(true, false, false, false))
        assertThat(pipeline.state.value.discoveryStage).isEqualTo(DiscoveryStage.SEEK_DISCOVERY)
        assertThat(pipeline.state.value.activeProfile).isNull()

        // B) Valid v1 sync followed by reserved profile 0x07 -> rejected with FRAME_FAILED!
        ts = feedLevels(pipeline, sampler, ts, frameDtNs, buildCustomDiscoveryLevels(1, FourBFiveB.encodeNibble(0x07)))
        assertThat(pipeline.state.value.discoveryStage).isEqualTo(DiscoveryStage.SEEK_DISCOVERY)
        assertThat(pipeline.state.value.activeProfile).isNull()
        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.ERROR)
        assertThat(emitted.any { it.kind == ScannerEventKind.FRAME_FAILED }).isTrue()

        // C) Valid v1 sync followed by INVALID 4B/5B profile (0x1F) -> rejected!
        ts = feedLevels(pipeline, sampler, ts, frameDtNs, buildCustomDiscoveryLevels(1, 0x1F))
        assertThat(pipeline.state.value.discoveryStage).isEqualTo(DiscoveryStage.SEEK_DISCOVERY)
        assertThat(pipeline.state.value.activeProfile).isNull()

        // D) Immediately following valid v1 1-lane discovery + golden packet captures cleanly!
        repeat(4) {
            sampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
        }
        val waveform = buildMonochromeFullWaveform(OpticalProfile.LANES_1, goldenFrameBytes)
        val startOk = ts
        while (ts <= startOk + waveform.totalDurationNs) {
            val v = waveform.sampleWithRollingShutter(ts - startOk, 0.05f, 0.92f, 0L)
            sampler.nextSnapshot = makeUniformSnapshot(ts, v)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
        }
        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(pipeline.state.value.activeProfile).isEqualTo(OpticalProfile.LANES_1)
        assertThat(pipeline.state.value.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayloadBytes)

        collectJob.cancel()
    }

    @Test
    fun handover_50msPhaseTimedInterval_rejectsEarlyAndLateHandoverAndAcceptsLongerTrailingPause() {
        for (frameDtNs in listOf(16_666_667L, 8_333_333L)) {
            val decoder = FourBFiveBDecoder()
            var ts = 1_000_000_000L

            // 1. Clean 12-cell v1 discovery + exact 50 ms LOW handover -> enters PAYLOAD_PARALLEL!
            repeat(3) {
                decoder.process(ts, 0.05f)
                ts += frameDtNs
            }
            val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_4)
            val discStart = ts
            val discEnd = discStart + discLevels.size * DiscoveryProtocol.CELL_PERIOD_NS
            val payStart = discEnd + DiscoveryProtocol.PAYLOAD_HANDOVER_NS

            var validated = false
            var started = false
            while (ts < payStart + 2 * DiscoveryProtocol.CELL_PERIOD_NS) {
                val high = when {
                    ts < discEnd -> discLevels[((ts - discStart) / DiscoveryProtocol.CELL_PERIOD_NS).toInt().coerceIn(0, discLevels.lastIndex)]
                    ts < payStart -> false
                    else -> true
                }
                val ev = decoder.process(ts, if (high) 0.90f else 0.05f)
                assertThat(ev).isNotInstanceOf(FourBFiveBDecodeEvent.Failed::class.java)
                if (ev is FourBFiveBDecodeEvent.DescriptorValidated) {
                    validated = true
                    assertThat(ev.descriptor.profile).isEqualTo(OpticalProfile.LANES_4)
                    assertThat(ev.payloadStartNs - ev.descriptorEndNs).isEqualTo(50_000_000L)
                }
                if (ev is FourBFiveBDecodeEvent.PayloadStarted) started = true
                ts += frameDtNs
            }
            assertThat(validated).isTrue()
            assertThat(started).isTrue()
            assertThat(decoder.stage).isEqualTo(DiscoveryStage.PAYLOAD_PARALLEL)

            // 2. Missing handover (payload starts HIGH immediately after profile) MUST fail and reset!
            decoder.reset()
            repeat(3) {
                decoder.process(ts, 0.05f)
                ts += frameDtNs
            }
            val discStart2 = ts
            val discEnd2 = discStart2 + discLevels.size * DiscoveryProtocol.CELL_PERIOD_NS
            val nominalPayStart2 = discEnd2 + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
            var handoverFailed = false
            while (ts < nominalPayStart2 + DiscoveryProtocol.CELL_PERIOD_NS) {
                val high = when {
                    ts < discEnd2 -> discLevels[((ts - discStart2) / DiscoveryProtocol.CELL_PERIOD_NS).toInt().coerceIn(0, discLevels.lastIndex)]
                    else -> true // no 50 ms dark handover!
                }
                val ev = decoder.process(ts, if (high) 0.90f else 0.05f)
                if (ev is FourBFiveBDecodeEvent.Failed) {
                    handoverFailed = true
                    assertThat(ev.reason).contains("50 ms payload handover")
                    assertThat(decoder.stage).isEqualTo(DiscoveryStage.SEEK_DISCOVERY)
                    break
                }
                ts += frameDtNs
            }
            assertThat(handoverFailed).isTrue()
        }

        // 3. Handover is phase-timed (NOT an arbitrary minimum): a 75 ms handover shifts
        //    cell 0 past the 50 ms handover boundary and MUST fail capture in BOTH 1-lane & 4-lane.
        run {
            val frameDtNs = 16_666_667L
            val monoSampler = ScriptedBlobSampler()
            val monoPipeline = OpticalReceiverPipeline(blobSampler = monoSampler)
            var ts = 1_000_000_000L
            repeat(3) {
                monoSampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
                monoPipeline.onFrame(dummyLuminanceFrame(ts))
                ts += frameDtNs
            }
            val lateMono = buildMonochromeFullWaveform(
                profile = OpticalProfile.LANES_1,
                frameBytes = goldenFrameBytes,
                handoverNs = 75_000_000L,
            )
            val startLate = ts
            while (ts <= startLate + lateMono.totalDurationNs) {
                val v = lateMono.sampleWithRollingShutter(ts - startLate, 0.05f, 0.92f, 0L)
                monoSampler.nextSnapshot = makeUniformSnapshot(ts, v)
                monoPipeline.onFrame(dummyLuminanceFrame(ts))
                ts += frameDtNs
            }
            assertThat(monoPipeline.state.value.status).isNotEqualTo(ReceiverStatus.CAPTURED)
            assertThat(monoPipeline.state.value.lastCapturedPacket).isNull()

            val fourSampler = ScriptedBlobSampler()
            val fourPipeline = OpticalReceiverPipeline(blobSampler = fourSampler)
            ts = 1_000_000_000L
            repeat(3) {
                fourSampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
                fourPipeline.onFrame(dummyLuminanceFrame(ts))
                ts += frameDtNs
            }
            val lateFour = buildParallelFullWaveform(
                profile = OpticalProfile.LANES_4,
                frameBytes = goldenFrameBytes,
                handoverNs = 75_000_000L,
            )
            val startLate4 = ts
            while (ts <= startLate4 + lateFour.totalDurationNs) {
                val lums = lateFour.sampleLanes(ts - startLate4, FloatArray(4) { 0.05f }, FloatArray(4) { 0.92f })
                fourSampler.nextSnapshot = makeParallelLuminanceSnapshot(ts, lums)
                fourPipeline.onFrame(dummyLuminanceFrame(ts))
                ts += frameDtNs
            }
            assertThat(fourPipeline.state.value.status).isNotEqualTo(ReceiverStatus.CAPTURED)
            assertThat(fourPipeline.state.value.lastCapturedPacket).isNull()
        }

        // 4. Trailing LOW pause >= 100 ms: longer pauses (750 ms > 500 ms idle timeout) remain valid
        //    and BOTH 1-lane & 4-lane complete immediately on T + Fletcher-16!
        run {
            val frameDtNs = 16_666_667L
            val monoSampler = ScriptedBlobSampler()
            val monoPipeline = OpticalReceiverPipeline(blobSampler = monoSampler)
            val monoWaveform = buildMonochromeFullWaveform(
                profile = OpticalProfile.LANES_1,
                frameBytes = goldenFrameBytes,
                trailingPauseNs = 750_000_000L,
            )
            var ts = 1_000_000_000L
            repeat(3) {
                monoSampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
                monoPipeline.onFrame(dummyLuminanceFrame(ts))
                ts += frameDtNs
            }
            val monoOrigin = ts
            val monoPayloadEndRelNs = monoWaveform.totalDurationNs - 750_000_000L
            var monoCapturedRelNs = -1L
            while (ts <= monoOrigin + monoWaveform.totalDurationNs) {
                val tRel = ts - monoOrigin
                val v = monoWaveform.sampleWithRollingShutter(tRel, 0.05f, 0.92f, 0L)
                monoSampler.nextSnapshot = makeUniformSnapshot(ts, v)
                monoPipeline.onFrame(dummyLuminanceFrame(ts))
                if (monoCapturedRelNs < 0L && monoPipeline.state.value.status == ReceiverStatus.CAPTURED) {
                    monoCapturedRelNs = tRel
                }
                ts += frameDtNs
            }
            assertThat(monoPipeline.state.value.status).isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(monoCapturedRelNs).isAtLeast(0L)
            assertThat(monoCapturedRelNs).isLessThan(monoPayloadEndRelNs + 50_000_000L)

            val fourSampler = ScriptedBlobSampler()
            val fourPipeline = OpticalReceiverPipeline(blobSampler = fourSampler)
            val fourWaveform = buildParallelFullWaveform(
                profile = OpticalProfile.LANES_4,
                frameBytes = goldenFrameBytes,
                trailingPauseNs = 750_000_000L,
            )
            ts = 1_000_000_000L
            repeat(3) {
                fourSampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
                fourPipeline.onFrame(dummyLuminanceFrame(ts))
                ts += frameDtNs
            }
            val fourOrigin = ts
            val fourPayloadEndRelNs = fourWaveform.totalDurationNs - 750_000_000L
            var fourCapturedRelNs = -1L
            while (ts <= fourOrigin + fourWaveform.totalDurationNs) {
                val tRel = ts - fourOrigin
                val lums = fourWaveform.sampleLanes(tRel, FloatArray(4) { 0.05f }, FloatArray(4) { 0.92f })
                fourSampler.nextSnapshot = makeParallelLuminanceSnapshot(ts, lums)
                fourPipeline.onFrame(dummyLuminanceFrame(ts))
                if (fourCapturedRelNs < 0L && fourPipeline.state.value.status == ReceiverStatus.CAPTURED) {
                    fourCapturedRelNs = tRel
                }
                ts += frameDtNs
            }
            assertThat(fourPipeline.state.value.status).isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(fourCapturedRelNs).isAtLeast(0L)
            assertThat(fourCapturedRelNs).isLessThan(fourPayloadEndRelNs + 50_000_000L)
        }
    }

    @Test
    fun invalid4B5BGroupInMonochromePayload_rejectsClearsStateAndRequiresFullDiscovery() {
        val decoder = FourBFiveBDecoder()
        val frameDtNs = 16_666_667L // 60 fps
        var ts = 1_000_000_000L

        val monoLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_1)
        val payloadLevels = BooleanArray(15)
        val byteFF = byteArrayOf(0xFF.toByte())
        for (bitIdx in 0 until 10) payloadLevels[bitIdx] = FourBFiveB.getBit(byteFF, bitIdx)
        // Cells 10..14 = 00000 -> INVALID_GROUP
        for (bitIdx in 10 until 15) payloadLevels[bitIdx] = false

        repeat(3) {
            decoder.process(ts, 0.05f)
            ts += frameDtNs
        }
        val discStart = ts
        val discEnd = discStart + monoLevels.size * DiscoveryProtocol.CELL_PERIOD_NS
        val payStart = discEnd + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
        val payEnd = payStart + payloadLevels.size * DiscoveryProtocol.CELL_PERIOD_NS

        val symbols = mutableListOf<Int>()
        var sawPayloadGroupFail = false
        while (ts < payEnd + 4 * DiscoveryProtocol.CELL_PERIOD_NS) {
            val high = when {
                ts < discEnd -> monoLevels[((ts - discStart) / DiscoveryProtocol.CELL_PERIOD_NS).toInt().coerceIn(0, monoLevels.lastIndex)]
                ts < payStart -> false
                ts < payEnd -> payloadLevels[((ts - payStart) / DiscoveryProtocol.CELL_PERIOD_NS).toInt().coerceIn(0, payloadLevels.lastIndex)]
                else -> false
            }
            val ev = decoder.process(ts, if (high) 0.92f else 0.05f)
            if (ev is FourBFiveBDecodeEvent.PayloadSymbol) {
                symbols.add(ev.symbol)
            }
            if (ev is FourBFiveBDecodeEvent.Failed) {
                sawPayloadGroupFail = true
                assertThat(ev.reason).contains("Invalid 4B/5B group")
                assertThat(decoder.stage).isEqualTo(DiscoveryStage.SEEK_DISCOVERY)
                assertThat(decoder.activeDescriptor).isNull()
                break
            }
            ts += frameDtNs
        }
        assertThat(symbols).containsExactly(0xF, 0xF).inOrder()
        assertThat(sawPayloadGroupFail).isTrue()
    }

    @Test
    fun cancellationResetMidHandoverAndMidPayload_clearsPartialStateAndRequiresFullRediscovery() {
        val sampler = ScriptedBlobSampler()
        val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
        val frameDtNs = 16_666_667L
        var ts = 1_000_000_000L

        // 1. Run 1-lane discovery into the 50 ms handover, then cancel/re-arm mid-handover!
        repeat(3) {
            sampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
        }
        val monoWaveform = buildMonochromeFullWaveform(OpticalProfile.LANES_1, goldenFrameBytes)
        val start1 = ts
        var cancelledInHandover = false
        while (ts <= start1 + monoWaveform.totalDurationNs) {
            val v = monoWaveform.sampleWithRollingShutter(ts - start1, 0.05f, 0.92f, 0L)
            sampler.nextSnapshot = makeUniformSnapshot(ts, v)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
            if (!cancelledInHandover && pipeline.state.value.discoveryStage == DiscoveryStage.PAYLOAD_GUARD) {
                pipeline.setArmed(false)
                assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.DISARMED)
                assertThat(pipeline.state.value.discoveryStage).isEqualTo(DiscoveryStage.SEEK_DISCOVERY)
                assertThat(pipeline.state.value.activeProfile).isNull()
                pipeline.setArmed(true)
                assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.ARMED)
                cancelledInHandover = true
            }
        }
        assertThat(cancelledInHandover).isTrue()
        assertThat(pipeline.state.value.status).isNotEqualTo(ReceiverStatus.CAPTURED)
        assertThat(pipeline.state.value.lastCapturedPacket).isNull()

        // 2. 4-lane discovery + partial payload mid-group, then reset via setArmed(true)!
        repeat(4) {
            sampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
        }
        val fourWaveform = buildParallelFullWaveform(OpticalProfile.LANES_4, goldenFrameBytes)
        val start2 = ts
        var cancelledMidPayload = false
        while (ts <= start2 + fourWaveform.totalDurationNs) {
            val lums = fourWaveform.sampleLanes(ts - start2, FloatArray(4) { 0.05f }, FloatArray(4) { 0.92f })
            sampler.nextSnapshot = makeParallelLuminanceSnapshot(ts, lums)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
            if (pipeline.state.value.debug.parallelGroupsDecoded >= 5L) {
                assertThat(pipeline.state.value.discoveryStage).isEqualTo(DiscoveryStage.PAYLOAD_PARALLEL)
                pipeline.setArmed(true)
                assertThat(pipeline.state.value.discoveryStage).isEqualTo(DiscoveryStage.SEEK_DISCOVERY)
                assertThat(pipeline.state.value.debug.parallelGroupsDecoded).isEqualTo(0L)
                cancelledMidPayload = true
                break
            }
        }
        assertThat(cancelledMidPayload).isTrue()

        // Full rediscovery + 4-lane payload captures exact golden packet!
        repeat(4) {
            sampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
        }
        val start3 = ts
        while (ts <= start3 + fourWaveform.totalDurationNs) {
            val lums = fourWaveform.sampleLanes(ts - start3, FloatArray(4) { 0.05f }, FloatArray(4) { 0.92f })
            sampler.nextSnapshot = makeParallelLuminanceSnapshot(ts, lums)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
        }
        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(pipeline.state.value.activeProfile).isEqualTo(OpticalProfile.LANES_4)
        assertThat(pipeline.state.value.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayloadBytes)
    }

    @Test
    fun monochromeTruncationAndTimingLoss_clearStateAndRecoverOnNextFullDiscovery() {
        val sampler = ScriptedBlobSampler()
        val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
        val frameDtNs = 16_666_667L // 60 fps
        var ts = 1_000_000_000L

        repeat(3) {
            sampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
        }

        // Send only first 60 payload cells (6 bytes, NO T termination) then stay dark 650 ms
        val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
        val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_1)
        val truncPayLevels = FourBFiveB.encodeMonochromeLevels(goldenFrameBytes).copyOf(60)
        val segs = ArrayList<Pair<Long, Boolean>>()
        var t = 0L
        for (lvl in discLevels) { segs.add(t to lvl); t += cellNs }
        segs.add(t to false); t += DiscoveryProtocol.PAYLOAD_HANDOVER_NS
        for (lvl in truncPayLevels) { segs.add(t to lvl); t += cellNs }
        segs.add(t to false); t += 650_000_000L
        val truncatedWaveform = PiecewiseWaveform(segs, t)

        val start1 = ts
        while (ts <= start1 + truncatedWaveform.totalDurationNs) {
            val v = truncatedWaveform.sampleWithRollingShutter(ts - start1, 0.05f, 0.92f, 0L)
            sampler.nextSnapshot = makeUniformSnapshot(ts, v)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
        }
        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.ERROR)
        assertThat(pipeline.state.value.discoveryStage).isEqualTo(DiscoveryStage.SEEK_DISCOVERY)
        assertThat(pipeline.state.value.lastCapturedPacket).isNull()

        val fullWaveform = buildMonochromeFullWaveform(
            profile = OpticalProfile.LANES_1,
            frameBytes = goldenFrameBytes,
        )
        val start2 = ts
        while (ts <= start2 + fullWaveform.totalDurationNs) {
            val v = fullWaveform.sampleWithRollingShutter(ts - start2, 0.05f, 0.92f, 0L)
            sampler.nextSnapshot = makeUniformSnapshot(ts, v)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
        }
        assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(pipeline.state.value.activeProfile).isEqualTo(OpticalProfile.LANES_1)
        assertThat(pipeline.state.value.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayloadBytes)
    }

    // ------------------------------------------------------------------------
    // 5. Real-Camera Simulations (1-Lane Full-Frame/Bar/Round & 4-Blob Strip)
    // ------------------------------------------------------------------------

    @Test
    fun realCameraSimulation_monochromeFullFrameBarAndRoundLampAt60And120Fps_decodeGoldenPacket() {
        val w = 360
        val h = 480
        val framePeriods = listOf(16_666_667L, 8_333_333L)

        for (geometry in listOf("full_frame", "bar", "round")) {
            for (frameDtNs in framePeriods) {
                val tracker = OpticalStripTracker()
                val sampler = RoiBlobSampler(autoAdaptive = true)
                val pipeline = OpticalReceiverPipeline(
                    blobSampler = sampler,
                    blobDetector = tracker,
                )

                val waveform = buildMonochromeFullWaveform(
                    profile = OpticalProfile.LANES_1,
                    frameBytes = goldenFrameBytes,
                )

                val startNs = 1_000_000_000L
                var ts = startNs

                val burstStartNs = startNs + 2 * frameDtNs
                while (ts <= burstStartNs + waveform.totalDurationNs) {
                    val level = if (ts < burstStartNs) {
                        30f / 255f
                    } else {
                        waveform.sampleWithRollingShutter(
                            tRelNs = ts - burstStartNs,
                            lowVal = 30f / 255f,
                            highVal = 225f / 255f,
                            shutterSpanNs = 3_000_000L,
                        )
                    }
                    val lampY = (level * 255f).toInt().coerceIn(0, 255).toByte()
                    val yPlane = when (geometry) {
                        "full_frame" -> ByteArray(w * h) { lampY }
                        "round" -> ByteArray(w * h) { 12 }.also { buf ->
                            val cx = w / 2
                            val cy = h / 2
                            val rSq = 95 * 95
                            for (y in (cy - 95)..(cy + 95)) {
                                val dy = y - cy
                                val row = y * w
                                for (x in (cx - 95)..(cx + 95)) {
                                    val dx = x - cx
                                    if (dx * dx + dy * dy <= rSq) {
                                        buf[row + x] = lampY
                                    }
                                }
                            }
                        }
                        else -> ByteArray(w * h) { 12 }.also { buf ->
                            for (y in (h / 2 - 22)..(h / 2 + 22)) {
                                val row = y * w
                                for (x in (w / 10)..(w - w / 10)) {
                                    buf[row + x] = lampY
                                }
                            }
                        }
                    }
                    pipeline.onFrame(
                        LuminanceFrame(
                            width = w,
                            height = h,
                            rowStride = w,
                            pixelStride = 1,
                            rotationDegrees = 0,
                            timestampNs = ts,
                            yPlane = yPlane,
                        ),
                    )
                    ts += frameDtNs
                }

                val state = pipeline.state.value
                assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
                assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_1)
                if (geometry == "full_frame") {
                    assertThat(state.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)
                }
                val packet = state.lastCapturedPacket!!
                assertThat(packet.linkCrcValid).isTrue()
                assertThat(packet.payloadBytes).isEqualTo(goldenPayloadBytes)
            }
        }
    }

    @Test
    fun realCameraSimulation_fourBlobPairedStripV1At60And120Fps_tracksAcrossDiscoveryHandoverAndPayload() {
        for (frameDtNs in listOf(16_666_667L, 8_333_333L)) {
            val tracker = OpticalStripTracker()
            val sampler = RoiBlobSampler(autoAdaptive = true)
            val pipeline = OpticalReceiverPipeline(
                blobSampler = sampler,
                blobDetector = tracker,
            )

            val w = 480
            val h = 640
            var ts = 1_000_000_000L

            val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(OpticalProfile.LANES_4)
            val payLanes = FourBFiveB.encodeParallelLevels(goldenFrameBytes, streamCount = 4)
            val cellNs = DiscoveryProtocol.CELL_PERIOD_NS

            val discStart = ts + 2 * frameDtNs
            val discEnd = discStart + discLevels.size * cellNs
            val payStart = discEnd + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
            val payEnd = payStart + payLanes[0].size * cellNs
            val endNs = payEnd + DiscoveryProtocol.TRAILING_PAUSE_NS

            val angleRad = (12.0 * PI / 180.0).toFloat()
            val dx = cos(angleRad)
            val dy = sin(angleRad)

            while (ts <= endNs) {
                val slotHighs = when {
                    ts < discStart -> BooleanArray(4) { false }
                    ts < discEnd -> {
                        val idx = ((ts - discStart) / cellNs).toInt().coerceIn(0, discLevels.lastIndex)
                        BooleanArray(4) { discLevels[idx] }
                    }
                    ts < payStart -> BooleanArray(4) { false }
                    ts < payEnd -> {
                        val cellIdx = ((ts - payStart) / cellNs).toInt().coerceIn(0, payLanes[0].lastIndex)
                        BooleanArray(4) { slot -> payLanes[slot][cellIdx] }
                    }
                    else -> BooleanArray(4) { false }
                }

                val yPlane = ByteArray(w * h) { 12 }
                for (slot in 0 until 4) {
                    if (!slotHighs[slot]) continue
                    val sCenter = (2 * slot - 3) / 3f
                    for (side in -1..1 step 2) {
                        val s = sCenter + side * (1f / 9f)
                        val u = (114f * s) / (1f + 0.12f * s)
                        val cx = 240f + dx * u
                        val cy = 320f + dy * u
                        val r = 10
                        for (y in (cy.toInt() - r).coerceAtLeast(0)..(cy.toInt() + r).coerceAtMost(h - 1)) {
                            val ry = y - cy
                            val row = y * w
                            for (x in (cx.toInt() - r).coerceAtLeast(0)..(cx.toInt() + r).coerceAtMost(w - 1)) {
                                val rx = x - cx
                                val dSq = rx * rx + ry * ry
                                if (dSq <= r * r) {
                                    val falloff = exp((-dSq / (2.0 * 4.5 * 4.5))).toFloat()
                                    val cur = yPlane[row + x].toInt() and 0xFF
                                    yPlane[row + x] = (cur + (195f * falloff).toInt()).coerceAtMost(255).toByte()
                                }
                            }
                        }
                    }
                }

                pipeline.onFrame(
                    LuminanceFrame(
                        width = w,
                        height = h,
                        rowStride = w,
                        pixelStride = 1,
                        rotationDegrees = 0,
                        timestampNs = ts,
                        yPlane = yPlane,
                    ),
                )
                ts += frameDtNs
            }

            val state = pipeline.state.value
            assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_4)
            assertThat(state.trackingStatus).isEqualTo(TrackingStatus.LOCKED)
            val packet = state.lastCapturedPacket!!
            assertThat(packet.linkCrcValid).isTrue()
            assertThat(packet.payloadBytes).isEqualTo(goldenPayloadBytes)
        }
    }

    @Test
    fun threeLevelOffToHighLowPedestal_gammaCompressedAt60Fps_locksDiscoveryAndDecodes() {
        val frameDtNs = 16_666_667L
        val waveform = buildMonochromeFullWaveform(
            profile = OpticalProfile.LANES_1,
            frameBytes = goldenFrameBytes,
        )
        for (lowPedestal in listOf(0.55f, 0.68f)) {
            for (phaseOffsetNs in listOf(0L, 4_000_000L, 8_333_333L, 12_500_000L)) {
                val sampler = ScriptedBlobSampler()
                val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
                var ts = 1_000_000_000L + phaseOffsetNs
                val burstStartNs = ts + 600_000_000L
                while (ts <= burstStartNs + waveform.totalDurationNs) {
                    val level = if (ts < burstStartNs) {
                        0.03f
                    } else {
                        waveform.sampleWithRollingShutter(
                            tRelNs = ts - burstStartNs,
                            lowVal = lowPedestal,
                            highVal = 0.95f,
                            shutterSpanNs = 3_000_000L,
                        )
                    }
                    sampler.nextSnapshot = makeUniformSnapshot(ts, level)
                    pipeline.onFrame(dummyLuminanceFrame(ts))
                    ts += frameDtNs
                }
                val state = pipeline.state.value
                assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
                assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_1)
                val packet = state.lastCapturedPacket!!
                assertThat(packet.linkCrcValid).isTrue()
                assertThat(packet.payloadBytes).isEqualTo(goldenPayloadBytes)
            }
        }
    }

    @Test
    fun threeLevelOffToHighLowPedestal_edge0FrameDrop_recoversOnExtendedSyncAndDecodes() {
        val frameDtNs = 16_666_667L
        val waveform = buildMonochromeFullWaveform(
            profile = OpticalProfile.LANES_1,
            frameBytes = goldenFrameBytes,
            extraSyncPairs = 1,
        )
        val sampler = ScriptedBlobSampler()
        val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
        var ts = 1_000_000_000L
        val burstStartNs = ts + 600_000_000L
        var droppedEdge0Frame = false

        while (ts <= burstStartNs + waveform.totalDurationNs) {
            val tRel = ts - burstStartNs
            if (!droppedEdge0Frame && tRel in 0L until frameDtNs) {
                droppedEdge0Frame = true
                ts += frameDtNs
                continue
            }
            val level = if (tRel < 0L) {
                0.01f
            } else {
                waveform.sampleWithRollingShutter(
                    tRelNs = tRel,
                    lowVal = 0.58f,
                    highVal = 1.00f,
                    shutterSpanNs = 2_500_000L,
                )
            }
            sampler.nextSnapshot = makeUniformSnapshot(ts, level)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
        }

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_1)
        val packet = state.lastCapturedPacket!!
        assertThat(packet.linkCrcValid).isTrue()
        assertThat(packet.payloadBytes).isEqualTo(goldenPayloadBytes)
    }

    @Test
    fun asymmetricLowPwmBeat_againstClippedHigh_tracksMeanLowAndDecodesDescriptor() {
        val frameDtNs = 16_666_667L
        val waveform = buildMonochromeFullWaveform(
            profile = OpticalProfile.LANES_1,
            frameBytes = goldenFrameBytes,
        )
        val sampler = ScriptedBlobSampler()
        val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
        var ts = 1_000_000_000L
        val burstStartNs = ts + 500_000_000L

        while (ts <= burstStartNs + waveform.totalDurationNs) {
            val tRel = ts - burstStartNs
            val level = if (tRel < 0L) {
                0.01f
            } else {
                val beatPhase = 2.0 * PI * 1.4 * (tRel / 1_000_000_000.0)
                val lowVal = (0.465 + 0.165 * sin(beatPhase)).toFloat()
                waveform.sampleWithRollingShutter(
                    tRelNs = tRel,
                    lowVal = lowVal,
                    highVal = 0.99f,
                    shutterSpanNs = 2_500_000L,
                )
            }
            sampler.nextSnapshot = makeUniformSnapshot(ts, level)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
        }

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_1)
        val packet = state.lastCapturedPacket!!
        assertThat(packet.linkCrcValid).isTrue()
        assertThat(packet.payloadBytes).isEqualTo(goldenPayloadBytes)
    }

    @Test
    fun sixtyFpsAllPhaseAlignments_narrowInteriorWindowRejectsBoundarySpillover() {
        val frameDtNs = 16_666_667L
        val waveform = buildMonochromeFullWaveform(
            profile = OpticalProfile.LANES_1,
            frameBytes = goldenFrameBytes,
        )

        for (phaseMs in 0..16) {
            val sampler = ScriptedBlobSampler()
            val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
            var ts = 1_000_000_000L + phaseMs * 1_000_000L
            val burstStartNs = 1_500_000_000L

            while (ts <= burstStartNs + waveform.totalDurationNs) {
                val tRel = ts - burstStartNs
                val level = if (tRel < 0L) {
                    0.01f
                } else {
                    waveform.sampleWithRollingShutter(
                        tRelNs = tRel,
                        lowVal = 0.56f,
                        highVal = 1.00f,
                        shutterSpanNs = 4_000_000L,
                    )
                }
                sampler.nextSnapshot = makeUniformSnapshot(ts, level)
                pipeline.onFrame(dummyLuminanceFrame(ts))
                ts += frameDtNs
            }

            val state = pipeline.state.value
            assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(state.lastCapturedPacket!!.linkCrcValid).isTrue()
            assertThat(state.lastCapturedPacket.payloadBytes).isEqualTo(goldenPayloadBytes)
        }
    }

    @Test
    fun sampleSingleLaneCutoutBrightness_resistsSingleLedDieSaturationAndJitter() {
        val pipeline = OpticalReceiverPipeline()
        val w = 640
        val h = 360
        val stripY = 180
        val startX = 120
        val pitchPx = 28
        val ledCount = 15

        fun renderStripFrame(isHigh: Boolean, spikeCenterLed: Boolean): LuminanceFrame {
            val yPlane = ByteArray(w * h) { 10.toByte() }
            for (led in 0 until ledCount) {
                val cx = startX + led * pitchPx
                val sigma = if (isHigh) 11.5f else 2.2f
                val peak = when {
                    isHigh -> 240f
                    spikeCenterLed && led == 7 -> 248f
                    else -> 215f
                }
                val r = if (isHigh) 24 else 8
                for (dy in -r..r) {
                    val py = stripY + dy
                    if (py !in 0 until h) continue
                    for (dx in -r..r) {
                        val px = cx + dx
                        if (px !in 0 until w) continue
                        val d2 = (dx * dx + dy * dy).toFloat()
                        val v = (10f + peak * exp(-d2 / (2f * sigma * sigma))).toInt().coerceIn(0, 255)
                        val idx = py * w + px
                        if (v > (yPlane[idx].toInt() and 0xFF)) {
                            yPlane[idx] = v.toByte()
                        }
                    }
                }
            }
            return LuminanceFrame(
                width = w,
                height = h,
                yPlane = yPlane,
                rowStride = w,
                pixelStride = 1,
                rotationDegrees = 0,
                timestampNs = 1_000_000_000L,
            )
        }

        fun quadWithOffset(dxPx: Float, dyPx: Float): StripCutoutQuad {
            val x0 = (startX - 18f + dxPx) / (w - 1)
            val x1 = (startX + (ledCount - 1) * pitchPx + 18f + dxPx) / (w - 1)
            val y0 = (stripY - 18f + dyPx) / (h - 1)
            val y1 = (stripY + 18f + dyPx) / (h - 1)
            return StripCutoutQuad(
                p0 = NormalizedPoint(x0, y0),
                p1 = NormalizedPoint(x1, y0),
                p2 = NormalizedPoint(x1, y1),
                p3 = NormalizedPoint(x0, y1),
                axisDirX = 1f,
                axisDirY = 0f,
                pitchViewport = 0.04f,
                angleDegrees = 0f,
                perspectiveC = 0f,
            )
        }

        val lowPlain = renderStripFrame(isHigh = false, spikeCenterLed = false)
        val lowSpiked = renderStripFrame(isHigh = false, spikeCenterLed = true)
        val highFrame = renderStripFrame(isHigh = true, spikeCenterLed = false)

        val lowReadings = mutableListOf<Float>()
        val highReadings = mutableListOf<Float>()
        for (dx in -3..3) {
            for (dy in -2..2) {
                val quad = quadWithOffset(dx.toFloat(), dy.toFloat())
                lowReadings.add(pipeline.sampleSingleLaneCutoutBrightness(lowPlain, quad)!!)
                lowReadings.add(pipeline.sampleSingleLaneCutoutBrightness(lowSpiked, quad)!!)
                highReadings.add(pipeline.sampleSingleLaneCutoutBrightness(highFrame, quad)!!)
            }
        }

        val lowMin = lowReadings.min()
        val lowMax = lowReadings.max()
        val highMin = highReadings.min()
        assertThat(lowMax - lowMin).isLessThan(0.04f)
        assertThat(highMin - lowMax).isAtLeast(0.35f)
    }

    @Test
    fun singleLaneCollapseAtHandover_excludesCell0HighAndRecalibratesCleanly() {
        val minPayload = byteArrayOf(
            0xF0.toByte(), 0x01, 0x78, 0x56, 0x34, 0x12,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        )
        val minFrame = OpticalProtocol.encodeFrameBytes(minPayload)

        val frameDtNs = 16_666_667L
        val waveform = buildMonochromeFullWaveform(
            profile = OpticalProfile.LANES_1,
            frameBytes = minFrame,
        )

        val w = 320
        val h = 180
        val singleQuad = StripCutoutQuad(
            p0 = NormalizedPoint(0.10f, 0.40f),
            p1 = NormalizedPoint(0.90f, 0.40f),
            p2 = NormalizedPoint(0.90f, 0.60f),
            p3 = NormalizedPoint(0.10f, 0.60f),
            axisDirX = 1f,
            axisDirY = 0f,
            pitchViewport = 0.08f,
            angleDegrees = 0f,
            perspectiveC = 0f,
        )
        val fourSlotRegions = List(4) { i ->
            BlobRegion(
                role = BlobRole.forIndex(i),
                center = NormalizedPoint(0.20f + i * 0.20f, 0.50f),
                radius = 0.04f,
                laneIndex = i,
                label = "L$i",
            )
        }
        val oneSlotRegions = listOf(
            BlobRegion(
                role = BlobRole.forIndex(0),
                center = NormalizedPoint(0.50f, 0.50f),
                radius = 0.06f,
                laneIndex = 0,
                label = "1L",
            ),
        )

        fun uniformFrame(ts: Long, level01: Float): LuminanceFrame {
            val b = (level01 * 255f).toInt().coerceIn(0, 255).toByte()
            return LuminanceFrame(
                width = w,
                height = h,
                yPlane = ByteArray(w * h) { b },
                rowStride = w,
                pixelStride = 1,
                rotationDegrees = 0,
                timestampNs = ts,
            )
        }

        val scenarios = listOf(
            Triple(0.70f to 0.90f, 0.22f to 0.78f, 0),
            Triple(0.20f to 0.42f, 0.55f to 0.92f, 7),
        )

        for ((discLevels, singleLevels, phaseMs) in scenarios) {
            var collapsedToSingle = false
            val fakeDetector = object : BlobDetector {
                override var globalDiscoveryBrightness: Float? = null
                override fun detect(frame: LuminanceFrame): BlobDetectionResult {
                    val regions = if (collapsedToSingle) oneSlotRegions else fourSlotRegions
                    return BlobDetectionResult.Locked(
                        regions = regions,
                        cutoutQuad = singleQuad,
                        axisDirX = 1f,
                        axisDirY = 0f,
                        pitchUprightPx = 20f,
                        perspectiveC = 0f,
                        litSlotCount = regions.size,
                    )
                }

                override fun onDiscoveryValidated(laneCount: Int, frame: LuminanceFrame): BlobDetectionResult {
                    if (laneCount == 1) collapsedToSingle = true
                    return detect(frame)
                }

                override fun reset() {
                    collapsedToSingle = false
                }
            }

            val sampler = ScriptedBlobSampler()
            val pipeline = OpticalReceiverPipeline(
                blobDetector = fakeDetector,
                blobSampler = sampler,
            ).apply {
                setAutoTrackingEnabled(true)
            }

            var ts = 1_000_000_000L + phaseMs * 1_000_000L
            val burstStartNs = 1_500_000_000L

            while (ts <= burstStartNs + waveform.totalDurationNs) {
                val tRel = ts - burstStartNs
                val discB = if (tRel < 0L) {
                    0.02f
                } else {
                    waveform.sampleWithRollingShutter(
                        tRelNs = tRel,
                        lowVal = discLevels.first,
                        highVal = discLevels.second,
                        shutterSpanNs = 2_500_000L,
                    )
                }
                val singleB = if (tRel < 0L) {
                    0.02f
                } else {
                    waveform.sampleWithRollingShutter(
                        tRelNs = tRel,
                        lowVal = singleLevels.first,
                        highVal = singleLevels.second,
                        shutterSpanNs = 2_500_000L,
                    )
                }
                sampler.nextSnapshot = makeUniformSnapshot(ts, discB)
                pipeline.onFrame(uniformFrame(ts, singleB))
                ts += frameDtNs
            }

            val state = pipeline.state.value
            assertThat(collapsedToSingle).isTrue()
            assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_1)
            val packet = state.lastCapturedPacket!!
            assertThat(packet.linkCrcValid).isTrue()
            assertThat(packet.isValidPacket).isTrue()
            assertThat(packet.payloadBytes).isEqualTo(minPayload)
        }
    }

    @Test
    fun twoLaneRelockAtHandover_recalibratesLowAndSnapsHighOnFirstPayloadCell() {
        val minPayload = byteArrayOf(
            0xF2.toByte(), 0x01, 0x78, 0x56, 0x34, 0x12,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        )
        val minFrame = OpticalProtocol.encodeFrameBytes(minPayload)

        val frameDtNs = 16_666_667L
        val waveform = buildParallelFullWaveform(
            profile = OpticalProfile.LANES_2,
            frameBytes = minFrame,
            reversed = false,
        )

        val w = 320
        val h = 180
        val stripQuad = StripCutoutQuad(
            p0 = NormalizedPoint(0.20f, 0.40f),
            p1 = NormalizedPoint(0.80f, 0.40f),
            p2 = NormalizedPoint(0.80f, 0.60f),
            p3 = NormalizedPoint(0.20f, 0.60f),
            axisDirX = 1f,
            axisDirY = 0f,
            pitchViewport = 0.20f,
            angleDegrees = 0f,
            perspectiveC = 0f,
        )
        val oneSlotRegions = listOf(
            BlobRegion(
                role = BlobRole.forIndex(0),
                center = NormalizedPoint(0.50f, 0.50f),
                radius = 0.06f,
                laneIndex = 0,
                label = "1L",
            ),
        )
        val twoSlotRegions = List(2) { i ->
            BlobRegion(
                role = BlobRole.forIndex(i),
                center = NormalizedPoint(0.35f + i * 0.30f, 0.50f),
                radius = 0.05f,
                laneIndex = i,
                label = "L$i",
            )
        }

        fun uniformFrame(ts: Long, level01: Float): LuminanceFrame {
            val b = (level01 * 255f).toInt().coerceIn(0, 255).toByte()
            return LuminanceFrame(
                width = w,
                height = h,
                yPlane = ByteArray(w * h) { b },
                rowStride = w,
                pixelStride = 1,
                rotationDegrees = 0,
                timestampNs = ts,
            )
        }

        for (phaseMs in listOf(0L, 6L, 12L)) {
            var relockedToTwo = false
            val fakeDetector = object : BlobDetector {
                override var globalDiscoveryBrightness: Float? = null
                override fun detect(frame: LuminanceFrame): BlobDetectionResult {
                    val regions = if (relockedToTwo) twoSlotRegions else oneSlotRegions
                    return BlobDetectionResult.Locked(
                        regions = regions,
                        cutoutQuad = stripQuad,
                        axisDirX = 1f,
                        axisDirY = 0f,
                        pitchUprightPx = 40f,
                        perspectiveC = 0f,
                        litSlotCount = regions.size,
                    )
                }

                override fun onDiscoveryValidated(laneCount: Int, frame: LuminanceFrame): BlobDetectionResult {
                    if (laneCount == 2) relockedToTwo = true
                    return detect(frame)
                }

                override fun reset() {
                    relockedToTwo = false
                }
            }

            val sampler = ScriptedBlobSampler()
            val pipeline = OpticalReceiverPipeline(
                blobDetector = fakeDetector,
                blobSampler = sampler,
            ).apply {
                setAutoTrackingEnabled(true)
            }

            var ts = 1_000_000_000L + phaseMs * 1_000_000L
            val burstStartNs = 1_500_000_000L
            val discLowArr = floatArrayOf(0.05f, 0.05f)
            val discHighArr = floatArrayOf(0.22f, 0.22f)
            val lowArr = floatArrayOf(0.28f, 0.28f)
            val highArr = floatArrayOf(0.90f, 0.90f)
            val skewArr = longArrayOf(0L, 1_500_000L)

            while (ts <= burstStartNs + waveform.totalDurationNs) {
                val tRel = ts - burstStartNs
                val discLevel = if (tRel < 0L) {
                    0.02f
                } else {
                    val dl = waveform.sampleLanes(
                        tRelNs = tRel,
                        laneLow = discLowArr,
                        laneHigh = discHighArr,
                        shutterSpanNs = 2_500_000L,
                    )
                    (dl[0] + dl[1]) * 0.5f
                }
                val laneVals = if (tRel < 0L) {
                    floatArrayOf(0.05f, 0.05f)
                } else {
                    waveform.sampleLanes(
                        tRelNs = tRel,
                        laneLow = lowArr,
                        laneHigh = highArr,
                        laneSkewNs = skewArr,
                        shutterSpanNs = 2_500_000L,
                    )
                }
                sampler.nextSnapshot = if (relockedToTwo) {
                    makeParallelLuminanceSnapshot(ts, laneVals)
                } else {
                    makeUniformSnapshot(ts, discLevel)
                }
                pipeline.onFrame(uniformFrame(ts, discLevel))
                ts += frameDtNs
            }

            val state = pipeline.state.value
            assertThat(relockedToTwo).isTrue()
            assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(state.activeProfile).isEqualTo(OpticalProfile.LANES_2)
            val packet = state.lastCapturedPacket!!
            assertThat(packet.linkCrcValid).isTrue()
            assertThat(packet.isValidPacket).isTrue()
            assertThat(packet.payloadBytes).isEqualTo(minPayload)
        }
    }

    @Test
    fun parallelLaneDecoder_populatesLastDiagTraceOnInvalidGroup() {
        val decoder = ParallelLaneDecoder()
        val payloadStartNs = 2_000_000_000L
        val frameDtNs = 16_666_667L
        decoder.start(
            laneCount = 2,
            payloadStartNs = payloadStartNs,
            initialLaneLow = floatArrayOf(0.28f, 0.28f),
            initialLaneHigh = floatArrayOf(0.45f, 0.45f),
            prevFrameTimestampNs = payloadStartNs - frameDtNs,
            prevFrameValues = floatArrayOf(0.28f, 0.28f),
            awaitingHighCalibration = booleanArrayOf(true, true),
        )

        // Direct NRZ: 5 consecutive HIGH cells -> 5B = 11111 = 0x1F (invalid!)
        var ts = payloadStartNs
        var failedReason: String? = null
        val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
        while (ts < payloadStartNs + 7 * cellNs) {
            val ev = decoder.process(ts, floatArrayOf(0.90f, 0.90f))
            if (ev is ParallelLaneEvent.Failed) {
                failedReason = ev.reason
                break
            }
            ts += frameDtNs
        }

        assertThat(failedReason).contains("Invalid 4B/5B group 0x1F")
        assertThat(decoder.lastDiagTrace).contains("L0[")
        assertThat(decoder.lastDiagTrace).contains("L1[")
        assertThat(decoder.lastDiagTrace).contains("/90 p=")
    }

    // ------------------------------------------------------------------------
    // 6. RGB Discovery Calibration & End-to-End RGB Profiles
    // ------------------------------------------------------------------------

    @Test
    fun rgbSingleRegion_matchesExactDiscoveryAndPayloadWaveformVector() {
        // RGB_1 profileId = 0x08 -> balanced 4B/5B = 0x11 (10001).
        // Discovery levels: 1 0 1 0 1 1 0 | 1 0 0 0 1 (6 HIGH cells)
        // RGB calibration cycle on HIGH cells: W(7), Y(6), C(3), M(5), G(2), R(4)
        val discoveryMasks = DiscoveryProtocol.encodeDiscoveryRgbMasks(OpticalProfile.RGB_1)
        assertThat(discoveryMasks.toList()).containsExactly(
            7, 0, 6, 0, 3, 5, 0, 2, 0, 0, 0, 4,
        ).inOrder()

        // RGB_4 profileId = 0x0A -> balanced 4B/5B = 0x13 (10011, weight 3 -> 7 HIGH cells: W,Y,C,M,G,R,B)
        val rgb4Masks = DiscoveryProtocol.encodeDiscoveryRgbMasks(OpticalProfile.RGB_4)
        assertThat(rgb4Masks.toList()).containsExactly(
            7, 0, 6, 0, 3, 5, 0, 2, 0, 0, 4, 1,
        ).inOrder()

        // 1-region RGB payload: bytes [0x12, 0x34] -> Group 0 nibbles [1, 2, 3], Group 1 [4, T, T]
        // R=encode(1)=00110, G=encode(2)=01001, B=encode(3)=01010
        // Cells 0..4 masks: 000(0), 011(3), 100(4), 101(5), 010(2)
        val payloadMasks = FourBFiveB.encodeParallelRgbMasks(byteArrayOf(0x12, 0x34), regionCount = 1)
        assertThat(payloadMasks.size).isEqualTo(1)
        assertThat(payloadMasks[0].size).isEqualTo(10)
        assertThat(payloadMasks[0].take(5)).containsExactly(0, 3, 4, 5, 2).inOrder()
    }

    @Test
    fun rgbAllSevenProfiles_decodeGoldenAndOddPayloads_forwardAndReversedRegions() {
        val frameDtNs = 16_666_667L // 60 fps
        val oddPayload = byteArrayOf(0x7A, 0x3C, 0x91.toByte(), 0x05, 0xEE.toByte())
        val payloads = listOf(goldenPayloadBytes, oddPayload)

        for (profile in OpticalProfile.entries.filter { it.isRgb }) {
            val regions = profile.laneCount
            val orientations = if (regions == 1) listOf(false) else listOf(false, true)

            for ((packetIdx, payload) in payloads.withIndex()) {
                val frameBytes = OpticalProtocol.encodeFrameBytes(payload)
                for (reversed in orientations) {
                    if (reversed && packetIdx != 0) continue

                    val sampler = ScriptedBlobSampler()
                    val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
                    val waveform = buildRgbFullWaveform(
                        profile = profile,
                        frameBytes = frameBytes,
                        reversedRegions = reversed,
                    )

                    var ts = 1_000_000_000L
                    repeat(2) {
                        sampler.nextSnapshot = makeRgbSnapshot(ts, IntArray(regions) { 0 })
                        pipeline.onFrame(dummyLuminanceFrame(ts))
                        ts += frameDtNs
                    }
                    val origin = ts
                    var capturedRelNs = -1L
                    while (ts <= origin + waveform.totalDurationNs) {
                        val tRel = ts - origin
                        val masks = waveform.sampleMasks(tRel)
                        sampler.nextSnapshot = makeRgbSnapshot(ts, masks)
                        pipeline.onFrame(dummyLuminanceFrame(ts))
                        if (capturedRelNs < 0L && pipeline.state.value.status == ReceiverStatus.CAPTURED) {
                            capturedRelNs = tRel
                        }
                        ts += frameDtNs
                    }

                    val state = pipeline.state.value
                    assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
                    assertThat(state.activeProfile).isEqualTo(profile)
                    if (regions == 1) {
                        assertThat(state.activeDirection).isNull()
                    } else {
                        assertThat(state.activeDirection).isEqualTo(
                            if (reversed) DetectedBitDirection.REVERSED else DetectedBitDirection.FORWARD,
                        )
                    }
                    assertThat(capturedRelNs).isAtLeast(0L)
                    assertThat(capturedRelNs).isLessThan(waveform.totalDurationNs)
                    val packet = state.lastCapturedPacket!!
                    assertThat(packet.linkCrcValid).isTrue()
                    assertThat(packet.payloadBytes).isEqualTo(payload)
                }
            }
        }
    }

    @Test
    fun rgbPrototypeDemapper_handlesSpectralCrosstalkNonlinearRgbwWhiteAndV1SixStateSynthesis() {
        // Empirical 8-state table with heavy Bayer/ISP crosstalk + non-linear RGBW warm-white (mask 7)
        val table = arrayOf(
            floatArrayOf(0.05f, 0.05f, 0.05f), // 000 OFF
            floatArrayOf(0.14f, 0.24f, 0.88f), // 001 B
            floatArrayOf(0.18f, 0.86f, 0.20f), // 010 G
            floatArrayOf(0.24f, 0.90f, 0.92f), // 011 C (G+B)
            floatArrayOf(0.90f, 0.16f, 0.08f), // 100 R
            floatArrayOf(0.92f, 0.30f, 0.86f), // 101 M (R+B)
            floatArrayOf(0.94f, 0.88f, 0.22f), // 110 Y (R+G)
            floatArrayOf(0.72f, 0.58f, 0.28f), // 111 RGBW warm-white die (non-linear!)
        )

        val demapper = RgbPrototypeDemapper()
        val sumR = FloatArray(8) { table[it][0] * 3f }
        val sumG = FloatArray(8) { table[it][1] * 3f }
        val sumB = FloatArray(8) { table[it][2] * 3f }
        val counts = IntArray(8) { 3 }
        assertThat(demapper.calibrate(regions = 1, sumR = sumR, sumG = sumG, sumB = sumB, counts = counts)).isTrue()

        val out = FloatArray(3)
        for (mask in 0 until 8) {
            demapper.demap(
                regR = floatArrayOf(table[mask][0]),
                regG = floatArrayOf(table[mask][1]),
                regB = floatArrayOf(table[mask][2]),
                outStreams = out,
            )
            if ((mask and 4) != 0) assertThat(out[0]).isGreaterThan(0.70f) else assertThat(out[0]).isLessThan(0.30f)
            if ((mask and 2) != 0) assertThat(out[1]).isGreaterThan(0.70f) else assertThat(out[1]).isLessThan(0.30f)
            if ((mask and 1) != 0) assertThat(out[2]).isGreaterThan(0.70f) else assertThat(out[2]).isLessThan(0.30f)
        }

        // Exact v1 discovery 6-state subset: {0, W(7), Y(6), C(3), M(5), G(2)} — missing R(4) & B(1) —
        // WITH non-linear RGBW white W(7)! Must synthesize R(4) & B(1) cleanly via {Y, C, M} without W(7) contamination.
        val v1SumR = FloatArray(8)
        val v1SumG = FloatArray(8)
        val v1SumB = FloatArray(8)
        val v1Counts = IntArray(8)
        for (m in intArrayOf(0, 2, 3, 5, 6, 7)) {
            v1SumR[m] = table[m][0]
            v1SumG[m] = table[m][1]
            v1SumB[m] = table[m][2]
            v1Counts[m] = 1
        }
        assertThat(demapper.calibrate(regions = 1, sumR = v1SumR, sumG = v1SumG, sumB = v1SumB, counts = v1Counts)).isTrue()
        for (mask in 0 until 8) {
            demapper.demap(
                regR = floatArrayOf(table[mask][0]),
                regG = floatArrayOf(table[mask][1]),
                regB = floatArrayOf(table[mask][2]),
                outStreams = out,
            )
            if ((mask and 4) != 0) assertThat(out[0]).isGreaterThan(0.65f) else assertThat(out[0]).isLessThan(0.35f)
            if ((mask and 2) != 0) assertThat(out[1]).isGreaterThan(0.65f) else assertThat(out[1]).isLessThan(0.35f)
            if ((mask and 1) != 0) assertThat(out[2]).isGreaterThan(0.65f) else assertThat(out[2]).isLessThan(0.35f)
        }
    }

    @Test
    fun rgbPipeline_crosstalkAndNonlinearRgbwWhite_decodesViaDiscovery8PrototypeCalibration() {
        val rgbwTable = arrayOf(
            floatArrayOf(0.05f, 0.05f, 0.05f), // 000
            floatArrayOf(0.14f, 0.24f, 0.88f), // 001 B
            floatArrayOf(0.18f, 0.86f, 0.20f), // 010 G
            floatArrayOf(0.24f, 0.90f, 0.92f), // 011 G+B
            floatArrayOf(0.90f, 0.16f, 0.08f), // 100 R
            floatArrayOf(0.92f, 0.30f, 0.86f), // 101 R+B
            floatArrayOf(0.94f, 0.88f, 0.22f), // 110 R+G
            floatArrayOf(0.72f, 0.58f, 0.28f), // 111 RGBW warm-white
        )

        val regions = 4
        val frameDtNs = 16_666_667L
        val sampler = ScriptedBlobSampler()
        val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
        val waveform = buildRgbFullWaveform(
            profile = OpticalProfile.RGB_4,
            frameBytes = goldenFrameBytes,
            reversedRegions = true,
        )

        var ts = 1_000_000_000L
        repeat(2) {
            sampler.nextSnapshot = makeRgbSnapshotFromTable(ts, IntArray(regions) { 0 }, rgbwTable)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
        }
        val origin = ts
        while (ts <= origin + waveform.totalDurationNs) {
            val masks = waveform.sampleMasks(ts - origin)
            sampler.nextSnapshot = makeRgbSnapshotFromTable(ts, masks, rgbwTable)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
        }

        val state = pipeline.state.value
        assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.RGB_4)
        assertThat(state.activeDirection).isEqualTo(DetectedBitDirection.REVERSED)
        val packet = state.lastCapturedPacket!!
        assertThat(packet.linkCrcValid).isTrue()
        assertThat(packet.payloadBytes).isEqualTo(goldenPayloadBytes)
    }

    @Test
    fun rgbPrototypeDemapper_elevatedNonZeroOffBaselineSk6812_synthesizesPureRedAndBlueCleanly() {
        // Real SK6812 strip (`LowBrightness=5`, `HighBrightness=40`) sampled with adaptive ROI core:
        // `000` has elevated uniform gray `(0.62, 0.63, 0.65)`, while lit states focus on the
        // bright lit die(s) so unlit channels drop well below `000` (`R_off~0.15`, `G_off~0.30`).
        val sk6812Table = arrayOf(
            floatArrayOf(0.62f, 0.63f, 0.65f), // 000 OFF (LowBrightness=5)
            floatArrayOf(0.12f, 0.26f, 0.88f), // 001 B (synthesized on 4-RGB & 8-RGB)
            floatArrayOf(0.17f, 0.87f, 0.43f), // 010 G
            floatArrayOf(0.20f, 0.85f, 0.82f), // 011 C
            floatArrayOf(0.90f, 0.25f, 0.30f), // 100 R (synthesized on 8-RGB, observed on 4-RGB)
            floatArrayOf(0.89f, 0.33f, 0.79f), // 101 M
            floatArrayOf(0.84f, 0.77f, 0.41f), // 110 Y
            floatArrayOf(0.88f, 0.88f, 0.88f), // 111 W
        )

        val subsets = listOf(
            "weight-2 (1/2/8-RGB)" to intArrayOf(0, 2, 3, 5, 6, 7),
            "weight-3 (4/16/32/64-RGB)" to intArrayOf(0, 2, 3, 4, 5, 6, 7),
        )
        val out = FloatArray(3)
        for ((label, observedMasks) in subsets) {
            val demapper = RgbPrototypeDemapper()
            val sumR = FloatArray(8)
            val sumG = FloatArray(8)
            val sumB = FloatArray(8)
            val counts = IntArray(8)
            for (m in observedMasks) {
                sumR[m] = sk6812Table[m][0]
                sumG[m] = sk6812Table[m][1]
                sumB[m] = sk6812Table[m][2]
                counts[m] = 1
            }
            assertWithMessage("$label calibration should succeed")
                .that(demapper.calibrate(regions = 1, sumR = sumR, sumG = sumG, sumB = sumB, counts = counts))
                .isTrue()

            for (mask in 0 until 8) {
                demapper.demap(
                    regR = floatArrayOf(sk6812Table[mask][0]),
                    regG = floatArrayOf(sk6812Table[mask][1]),
                    regB = floatArrayOf(sk6812Table[mask][2]),
                    outStreams = out,
                )
                if ((mask and 4) != 0) {
                    assertWithMessage("$label mask=$mask R").that(out[0]).isGreaterThan(0.75f)
                } else {
                    assertWithMessage("$label mask=$mask R").that(out[0]).isLessThan(0.25f)
                }
                if ((mask and 2) != 0) {
                    assertWithMessage("$label mask=$mask G").that(out[1]).isGreaterThan(0.75f)
                } else {
                    assertWithMessage("$label mask=$mask G").that(out[1]).isLessThan(0.25f)
                }
                if ((mask and 1) != 0) {
                    assertWithMessage("$label mask=$mask B").that(out[2]).isGreaterThan(0.75f)
                } else {
                    assertWithMessage("$label mask=$mask B").that(out[2]).isLessThan(0.25f)
                }
            }
        }
    }

    @Test
    fun rgbPipeline_fourAndEightRegionElevatedOffBaseline_decodesIntegerRayV1ViaPrototypes() {
        val sk6812Table = arrayOf(
            floatArrayOf(0.62f, 0.63f, 0.65f), // 000 OFF
            floatArrayOf(0.12f, 0.26f, 0.88f), // 001 B
            floatArrayOf(0.17f, 0.87f, 0.43f), // 010 G
            floatArrayOf(0.20f, 0.85f, 0.82f), // 011 C
            floatArrayOf(0.90f, 0.25f, 0.30f), // 100 R
            floatArrayOf(0.89f, 0.33f, 0.79f), // 101 M
            floatArrayOf(0.84f, 0.77f, 0.41f), // 110 Y
            floatArrayOf(0.88f, 0.88f, 0.88f), // 111 W
        )
        val payload = "IntegerRay v1".toByteArray(Charsets.US_ASCII)
        val frameBytes = OpticalProtocol.encodeFrameBytes(payload)
        val frameDtNs = 16_666_667L // 60 fps

        for (profile in listOf(OpticalProfile.RGB_4, OpticalProfile.RGB_8)) {
            val regions = profile.laneCount
            val logs = mutableListOf<String>()
            val sampler = ScriptedBlobSampler()
            val pipeline = OpticalReceiverPipeline(
                blobSampler = sampler,
                onDebugLog = { logs.add(it) },
            )
            val waveform = buildRgbFullWaveform(
                profile = profile,
                frameBytes = frameBytes,
                reversedRegions = false,
            )

            var ts = 1_000_000_000L
            repeat(3) {
                sampler.nextSnapshot = makeRgbSnapshotFromTable(ts, IntArray(regions) { 0 }, sk6812Table)
                pipeline.onFrame(dummyLuminanceFrame(ts))
                ts += frameDtNs
            }
            val origin = ts
            while (ts <= origin + waveform.totalDurationNs + 100_000_000L) {
                val masks = waveform.sampleMasks(ts - origin)
                sampler.nextSnapshot = makeRgbSnapshotFromTable(ts, masks, sk6812Table)
                pipeline.onFrame(dummyLuminanceFrame(ts))
                if (pipeline.state.value.status == ReceiverStatus.CAPTURED) break
                ts += frameDtNs
            }

            val logDump = logs.joinToString("\n")
            val state = pipeline.state.value
            assertWithMessage("${profile.label} failed:\n$logDump")
                .that(state.status)
                .isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(state.activeProfile).isEqualTo(profile)
            val packet = state.lastCapturedPacket!!
            assertThat(packet.linkCrcValid).isTrue()
            assertThat(packet.payloadBytes).isEqualTo(payload)
            assertWithMessage("${profile.label} should use calibrated prototypes:\n$logDump")
                .that(logs.any { it.contains("PAYLOAD START") && it.contains("proto=true") })
                .isTrue()
        }
    }

    @Test
    fun rgbEndToEndYuv420CameraFrames_pureBlueDiscoveryAndPayload_decodesSingleAndFourRegion() {
        val frameDtNs = 16_666_667L // 60 fps

        // 1) Single-region RGB_1
        run {
            val tracker = OpticalStripTracker()
            val sampler = RoiBlobSampler(autoAdaptive = true)
            val pipeline = OpticalReceiverPipeline(blobSampler = sampler, blobDetector = tracker)
            val waveform = buildRgbFullWaveform(
                profile = OpticalProfile.RGB_1,
                frameBytes = goldenFrameBytes,
                reversedRegions = false,
            )

            var ts = 1_000_000_000L
            repeat(4) {
                pipeline.onFrame(renderYuv420RgbStripFrame(ts, intArrayOf(0)))
                ts += frameDtNs
            }
            repeat(2) {
                if (pipeline.state.value.status != ReceiverStatus.CAPTURED) {
                    val origin = ts
                    while (ts <= origin + waveform.totalDurationNs) {
                        val masks = waveform.sampleMasks(ts - origin)
                        pipeline.onFrame(renderYuv420RgbStripFrame(ts, masks))
                        if (pipeline.state.value.status == ReceiverStatus.CAPTURED) break
                        ts += frameDtNs
                    }
                    if (pipeline.state.value.status != ReceiverStatus.CAPTURED) {
                        repeat(4) {
                            pipeline.onFrame(renderYuv420RgbStripFrame(ts, intArrayOf(0)))
                            ts += frameDtNs
                        }
                    }
                }
            }

            val state = pipeline.state.value
            assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(state.activeProfile).isEqualTo(OpticalProfile.RGB_1)
            assertThat(state.activeDirection).isNull()
            assertThat(state.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayloadBytes)
        }

        // 2) 4-region RGB_4
        run {
            val tracker = OpticalStripTracker()
            val sampler = RoiBlobSampler(autoAdaptive = true)
            val pipeline = OpticalReceiverPipeline(blobSampler = sampler, blobDetector = tracker)
            val waveform = buildRgbFullWaveform(
                profile = OpticalProfile.RGB_4,
                frameBytes = goldenFrameBytes,
                reversedRegions = false,
            )

            var ts = 1_000_000_000L
            repeat(4) {
                pipeline.onFrame(renderYuv420RgbStripFrame(ts, IntArray(4) { 0 }))
                ts += frameDtNs
            }
            repeat(2) {
                if (pipeline.state.value.status != ReceiverStatus.CAPTURED) {
                    val origin = ts
                    while (ts <= origin + waveform.totalDurationNs) {
                        val masks = waveform.sampleMasks(ts - origin)
                        pipeline.onFrame(renderYuv420RgbStripFrame(ts, masks))
                        if (pipeline.state.value.status == ReceiverStatus.CAPTURED) break
                        ts += frameDtNs
                    }
                    if (pipeline.state.value.status != ReceiverStatus.CAPTURED) {
                        repeat(4) {
                            pipeline.onFrame(renderYuv420RgbStripFrame(ts, IntArray(4) { 0 }))
                            ts += frameDtNs
                        }
                    }
                }
            }

            val state = pipeline.state.value
            assertThat(state.status).isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(state.activeProfile).isEqualTo(OpticalProfile.RGB_4)
            assertThat(state.activeDirection).isEqualTo(DetectedBitDirection.FORWARD)
            assertThat(state.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayloadBytes)
        }
    }

    @Test
    fun rgbFourSquareTiles_60fpsTiltedWithRollingShutterAndSpectralCrosstalk_locksHandsOffAndDecodes() {
        val frameDtNs = 16_666_667L // 60 fps
        val crosstalkPalette = arrayOf(
            intArrayOf(0, 0, 0),       // 000 OFF
            intArrayOf(18, 42, 165),   // 001 Blue
            intArrayOf(22, 235, 38),   // 010 Green
            intArrayOf(28, 240, 225),  // 011 Cyan
            intArrayOf(238, 36, 20),   // 100 Red
            intArrayOf(236, 48, 210),  // 101 Magenta
            intArrayOf(245, 244, 135), // 110 Yellow (heavy B crosstalk ~53%)
            intArrayOf(255, 255, 255), // 111 White
        )

        for (phaseOffsetNs in longArrayOf(0L, 5_500_000L, 11_000_000L)) {
            val tracker = OpticalStripTracker()
            val sampler = RoiBlobSampler(autoAdaptive = true)
            val logs = mutableListOf<String>()
            val pipeline = OpticalReceiverPipeline(
                blobSampler = sampler,
                blobDetector = tracker,
                onDebugLog = { logs.add(it) },
            )
            val waveform = buildRgbFullWaveform(
                profile = OpticalProfile.RGB_4,
                frameBytes = goldenFrameBytes,
                reversedRegions = false,
            )

            var ts = 1_000_000_000L + phaseOffsetNs
            repeat(4) {
                pipeline.onFrame(
                    renderYuv420SquareRgbStripFrame(
                        timestampNs = ts,
                        width = 360,
                        height = 480,
                        pitchPx = 42f,
                        tileLongFrac = 0.88f,
                        tileCrossFrac = 0.96f,
                        angleDeg = 39.5f,
                        palette = crosstalkPalette,
                        sampleMasksAt = { IntArray(4) { 0 } },
                        rollingShutterNs = 0L,
                    ),
                )
                ts += frameDtNs
            }

            val origin = ts
            while (ts <= origin + waveform.totalDurationNs + 100_000_000L) {
                pipeline.onFrame(
                    renderYuv420SquareRgbStripFrame(
                        timestampNs = ts,
                        width = 360,
                        height = 480,
                        pitchPx = 42f,
                        tileLongFrac = 0.88f,
                        tileCrossFrac = 0.96f,
                        angleDeg = 39.5f,
                        palette = crosstalkPalette,
                        sampleMasksAt = { rowTimeNs -> waveform.sampleMasks(rowTimeNs - origin) },
                        rollingShutterNs = 7_000_000L,
                    ),
                )
                if (pipeline.state.value.status == ReceiverStatus.CAPTURED) break
                ts += frameDtNs
            }

            val logDump = logs.joinToString("\n")
            val state = pipeline.state.value
            assertWithMessage("phase=${phaseOffsetNs / 1_000_000}ms logs:\n$logDump")
                .that(state.status)
                .isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(state.activeProfile).isEqualTo(OpticalProfile.RGB_4)
            assertThat(state.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayloadBytes)
            assertWithMessage("Should calibrate 8-color prototypes at 60fps without false diffuser xtalk:\n$logDump")
                .that(logs.any { it.contains("PAYLOAD START") && it.contains("proto=true") && it.contains("xtalk=0.00") })
                .isTrue()
            assertWithMessage("Should not lose or switch track during discovery/handover/payload:\n$logDump")
                .that(logs.none { it.contains("TRACK SWITCHED") || it.contains("TRACK RELEASED") })
                .isTrue()
        }
    }

    @Test
    fun rgbFourLane_firstBurstFailsAndDropsLockDuringPause_retainsFourLaneShapeAndDecodesSecondBurst() {
        val frameDtNs = 16_666_667L
        val palette = arrayOf(
            intArrayOf(0, 0, 0),
            intArrayOf(12, 30, 215),
            intArrayOf(22, 235, 38),
            intArrayOf(28, 240, 225),
            intArrayOf(238, 36, 20),
            intArrayOf(236, 48, 210),
            intArrayOf(245, 244, 135),
            intArrayOf(255, 255, 255),
        )
        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )

        val badFrameBytes = goldenFrameBytes.copyOf().also {
            it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte()
        }
        val badWaveform = buildRgbFullWaveform(
            profile = OpticalProfile.RGB_4,
            frameBytes = badFrameBytes,
            reversedRegions = false,
        )
        val goodWaveform = buildRgbFullWaveform(
            profile = OpticalProfile.RGB_4,
            frameBytes = goldenFrameBytes,
            reversedRegions = false,
        )

        var ts = 1_000_000_000L
        fun feedDark(frames: Int) {
            repeat(frames) {
                pipeline.onFrame(
                    renderYuv420SquareRgbStripFrame(
                        timestampNs = ts,
                        width = 360,
                        height = 480,
                        pitchPx = 42f,
                        tileLongFrac = 0.88f,
                        tileCrossFrac = 0.96f,
                        angleDeg = 0f,
                        palette = palette,
                        sampleMasksAt = { IntArray(4) { 0 } },
                        rollingShutterNs = 0L,
                    ),
                )
                ts += frameDtNs
            }
        }

        // 1. Attempt 1: RGB_4 with bad Fletcher-16 checksum -> fails payload decode.
        feedDark(4)
        val origin1 = ts
        while (ts <= origin1 + badWaveform.totalDurationNs + 100_000_000L) {
            pipeline.onFrame(
                renderYuv420SquareRgbStripFrame(
                    timestampNs = ts,
                    width = 360,
                    height = 480,
                    pitchPx = 42f,
                    tileLongFrac = 0.88f,
                    tileCrossFrac = 0.96f,
                    angleDeg = 0f,
                    palette = palette,
                    sampleMasksAt = { rowTimeNs -> badWaveform.sampleMasks(rowTimeNs - origin1) },
                    rollingShutterNs = 0L,
                ),
            )
            ts += frameDtNs
        }
        assertThat(pipeline.state.value.status).isNotEqualTo(ReceiverStatus.CAPTURED)

        // 2. Inter-burst dark pause > 1.4s -> lock drops back to SEARCHING, yet the validated
        //    4-lane shape hint must survive for Attempt 2!
        feedDark(104)
        assertThat(pipeline.state.value.trackingStatus).isEqualTo(TrackingStatus.SEARCHING)

        // 3. Attempt 2: valid RGB_4 burst -> must reacquire 4 slots immediately, calibrate 8-color
        //    prototypes, and decode cleanly.
        val origin2 = ts
        var lockedSlotsDuringBurst2 = 0
        while (ts <= origin2 + goodWaveform.totalDurationNs + 100_000_000L) {
            pipeline.onFrame(
                renderYuv420SquareRgbStripFrame(
                    timestampNs = ts,
                    width = 360,
                    height = 480,
                    pitchPx = 42f,
                    tileLongFrac = 0.88f,
                    tileCrossFrac = 0.96f,
                    angleDeg = 0f,
                    palette = palette,
                    sampleMasksAt = { rowTimeNs -> goodWaveform.sampleMasks(rowTimeNs - origin2) },
                    rollingShutterNs = 0L,
                ),
            )
            val s = pipeline.state.value
            if (s.trackingStatus == TrackingStatus.LOCKED && lockedSlotsDuringBurst2 == 0) {
                lockedSlotsDuringBurst2 = s.regions.size
            }
            if (s.status == ReceiverStatus.CAPTURED) break
            ts += frameDtNs
        }

        val logDump = logs.joinToString("\n")
        val state = pipeline.state.value
        assertWithMessage("Attempt 2 should reacquire 4 lanes and capture cleanly:\n$logDump")
            .that(state.status)
            .isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(lockedSlotsDuringBurst2).isEqualTo(4)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.RGB_4)
        assertThat(state.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayloadBytes)
        assertWithMessage("Attempt 2 should calibrate 8-color prototypes:\n$logDump")
            .that(logs.count { it.contains("PAYLOAD START") && it.contains("proto=true") })
            .isAtLeast(2)
    }

    @Test
    fun rgbFourLane_colorSwitchingWithoutBlackDuringDiscoveryListening_doesNotEvictDeadSlot() {
        val frameDtNs = 16_666_667L
        // All 7 non-black colors share nearly identical peak channel (~235) so peak-only tracking
        // sees near-zero delta unless per-channel RGB modulation is tracked!
        val equalPeakPalette = arrayOf(
            intArrayOf(0, 0, 0),
            intArrayOf(10, 10, 235),
            intArrayOf(10, 235, 10),
            intArrayOf(10, 235, 235),
            intArrayOf(235, 10, 10),
            intArrayOf(235, 10, 235),
            intArrayOf(235, 235, 10),
            intArrayOf(235, 235, 235),
        )
        val tracker = OpticalStripTracker()
        tracker.setDiscoveryListening(true)

        var ts = 1_000_000_000L
        fun detectMasks(masks: IntArray): BlobDetectionResult {
            val frame = renderYuv420SquareRgbStripFrame(
                timestampNs = ts,
                width = 360,
                height = 480,
                pitchPx = 42f,
                tileLongFrac = 0.88f,
                tileCrossFrac = 0.96f,
                angleDeg = 0f,
                palette = equalPeakPalette,
                sampleMasksAt = { masks },
                rollingShutterNs = 0L,
            )
            ts += frameDtNs
            return tracker.detect(frame)
        }

        // Initial OFF -> ON white flash locks the 4-lane strip.
        repeat(4) { detectMasks(intArrayOf(0, 0, 0, 0)) }
        val initial = detectMasks(intArrayOf(7, 7, 7, 7))
        assertThat(initial).isInstanceOf(BlobDetectionResult.Locked::class.java)
        assertThat((initial as BlobDetectionResult.Locked).regions).hasSize(4)

        // Now for 750 ms (> DEAD_SLOT_EVICT_NS = 450 ms), Slot 0 cycles non-black RGB colors
        // (R -> G -> B -> C -> Y -> M) at constant peak=235 while Slots 1..3 flash ON/OFF.
        // Slot 0 is actively modulating in RGB and must NOT be evicted as a dead slot!
        val colorCycle = intArrayOf(4, 2, 1, 3, 6, 5)
        var latest: BlobDetectionResult = initial
        for (cell in 0 until 15) {
            val slot0Mask = colorCycle[cell % colorCycle.size]
            val otherMask = if (cell % 2 == 0) 7 else 0
            val masks = intArrayOf(slot0Mask, otherMask, otherMask, otherMask)
            repeat(3) {
                latest = detectMasks(masks)
                assertWithMessage("Lock must survive RGB color transitions at cell=$cell")
                    .that(latest)
                    .isInstanceOf(BlobDetectionResult.Locked::class.java)
            }
        }
        assertThat((latest as BlobDetectionResult.Locked).regions).hasSize(4)
    }

    @Test
    fun rgbCloseUpLargeSquareTiles_60fpsWithFlatTopSensorNoise_acquiresFourRegionsAndDecodes() {
        val frameDtNs = 16_666_667L
        val palette = arrayOf(
            intArrayOf(0, 0, 0),
            intArrayOf(12, 30, 185),
            intArrayOf(15, 240, 20),
            intArrayOf(20, 245, 235),
            intArrayOf(242, 22, 16),
            intArrayOf(240, 30, 225),
            intArrayOf(250, 248, 110),
            intArrayOf(255, 255, 255),
        )

        val tracker = OpticalStripTracker()
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val logs = mutableListOf<String>()
        val pipeline = OpticalReceiverPipeline(
            blobSampler = sampler,
            blobDetector = tracker,
            onDebugLog = { logs.add(it) },
        )
        val waveform = buildRgbFullWaveform(
            profile = OpticalProfile.RGB_4,
            frameBytes = goldenFrameBytes,
            reversedRegions = false,
        )

        var ts = 1_000_000_000L
        repeat(4) {
            pipeline.onFrame(
                renderYuv420SquareRgbStripFrame(
                    timestampNs = ts,
                    width = 360,
                    height = 480,
                    pitchPx = 72f,
                    tileLongFrac = 0.87f,
                    tileCrossFrac = 0.94f,
                    angleDeg = 6.0f,
                    palette = palette,
                    sampleMasksAt = { IntArray(4) { 0 } },
                    rollingShutterNs = 0L,
                    addPlateauNoise = true,
                ),
            )
            ts += frameDtNs
        }

        val origin = ts
        while (ts <= origin + waveform.totalDurationNs + 100_000_000L) {
            pipeline.onFrame(
                renderYuv420SquareRgbStripFrame(
                    timestampNs = ts,
                    width = 360,
                    height = 480,
                    pitchPx = 72f,
                    tileLongFrac = 0.87f,
                    tileCrossFrac = 0.94f,
                    angleDeg = 6.0f,
                    palette = palette,
                    sampleMasksAt = { rowTimeNs -> waveform.sampleMasks(rowTimeNs - origin) },
                    rollingShutterNs = 5_000_000L,
                    addPlateauNoise = true,
                ),
            )
            if (pipeline.state.value.status == ReceiverStatus.CAPTURED) break
            ts += frameDtNs
        }

        val logDump = logs.joinToString("\n")
        val state = pipeline.state.value
        assertWithMessage("logs:\n$logDump").that(state.status).isEqualTo(ReceiverStatus.CAPTURED)
        assertThat(state.activeProfile).isEqualTo(OpticalProfile.RGB_4)
        assertThat(state.regions).hasSize(4)
        assertThat(state.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayloadBytes)
        assertWithMessage("logs:\n$logDump")
            .that(logs.any { it.contains("PAYLOAD START") && it.contains("proto=true") && it.contains("xtalk=0.00") })
            .isTrue()
    }

    @Test
    fun rgbMultiSlotCollapseToSingleAndDualRegion_preservesDiscoveryCalibrationPrototypes() {
        // Reproduces the real hardware case where an N-LED strip (here 4 visible tiles) broadcasts
        // RGB_1 or RGB_2: OpticalStripTracker locks 4 physical slots during discovery and collapses
        // them to 1 or 2 logical regions at DescriptorValidated. Discovery RGB calibration must be
        // preserved across the slot collapse (proto=true) rather than falling back to proto=false.
        val frameDtNs = 16_666_667L
        val palette = arrayOf(
            intArrayOf(0, 0, 0),
            intArrayOf(28, 36, 220),
            intArrayOf(34, 224, 38),
            intArrayOf(40, 232, 236),
            intArrayOf(238, 34, 28),
            intArrayOf(234, 42, 226),
            intArrayOf(244, 240, 80),
            intArrayOf(255, 255, 255),
        )

        for (profile in listOf(OpticalProfile.RGB_1, OpticalProfile.RGB_2)) {
            val tracker = OpticalStripTracker()
            val sampler = RoiBlobSampler(autoAdaptive = true)
            val logs = mutableListOf<String>()
            val pipeline = OpticalReceiverPipeline(
                blobSampler = sampler,
                blobDetector = tracker,
                onDebugLog = { logs.add(it) },
            )
            val waveform = buildRgbFullWaveform(
                profile = profile,
                frameBytes = goldenFrameBytes,
                reversedRegions = false,
            )

            var ts = 1_000_000_000L
            repeat(4) {
                pipeline.onFrame(
                    renderYuv420SquareRgbStripFrame(
                        timestampNs = ts,
                        width = 360,
                        height = 480,
                        pitchPx = 48f,
                        tileLongFrac = 0.85f,
                        tileCrossFrac = 0.90f,
                        angleDeg = 12.0f,
                        palette = palette,
                        sampleMasksAt = { IntArray(4) { 0 } },
                        rollingShutterNs = 0L,
                    ),
                )
                ts += frameDtNs
            }

            val origin = ts
            while (ts <= origin + waveform.totalDurationNs + 100_000_000L) {
                pipeline.onFrame(
                    renderYuv420SquareRgbStripFrame(
                        timestampNs = ts,
                        width = 360,
                        height = 480,
                        pitchPx = 48f,
                        tileLongFrac = 0.85f,
                        tileCrossFrac = 0.90f,
                        angleDeg = 12.0f,
                        palette = palette,
                        sampleMasksAt = { rowTimeNs ->
                            val logical = waveform.sampleMasks(rowTimeNs - origin)
                            when (profile) {
                                OpticalProfile.RGB_1 -> IntArray(4) { logical[0] }
                                OpticalProfile.RGB_2 -> intArrayOf(logical[0], logical[0], logical[1], logical[1])
                                else -> logical
                            }
                        },
                        rollingShutterNs = 8_000_000L,
                    ),
                )
                if (pipeline.state.value.status == ReceiverStatus.CAPTURED) break
                ts += frameDtNs
            }

            val logDump = logs.joinToString("\n")
            val state = pipeline.state.value
            assertWithMessage("profile=${profile.name} logs:\n$logDump")
                .that(state.status)
                .isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(state.activeProfile).isEqualTo(profile)
            assertThat(state.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayloadBytes)
            assertWithMessage("profile=${profile.name} should preserve proto=true across slot collapse:\n$logDump")
                .that(logs.any { it.contains("PAYLOAD START") && it.contains("proto=true") })
                .isTrue()
        }
    }

    @Test
    fun midCell0Join_locksOnFourRemainingSyncEdges_andCapturesPayload() {
        // With the 12-cell discovery preamble (`1 0 1 0 1 1 0`), joining mid-Cell-0 still leaves
        // 4 alternating edges (`F-R-F-R`), allowing immediate lock without waiting for the next burst.
        for (frameDtNs in listOf(16_666_667L, 8_333_333L)) {
            val sampler = ScriptedBlobSampler()
            val pipeline = OpticalReceiverPipeline(blobSampler = sampler)
            val waveform = buildMonochromeFullWaveform(OpticalProfile.LANES_1, goldenFrameBytes)

            val origin = 1_000_000_000L
            // Camera opens 10 ms AFTER Cell 0 rose (mid-Cell-0, misses the initial dark->HIGH edge)
            var ts = origin + 10_000_000L
            while (ts <= origin + waveform.totalDurationNs) {
                val v = waveform.sampleWithRollingShutter(ts - origin, 0.05f, 0.92f, 0L)
                sampler.nextSnapshot = makeUniformSnapshot(ts, v)
                pipeline.onFrame(dummyLuminanceFrame(ts))
                if (pipeline.state.value.status == ReceiverStatus.CAPTURED) break
                ts += frameDtNs
            }
            assertThat(pipeline.state.value.status).isEqualTo(ReceiverStatus.CAPTURED)
            assertThat(pipeline.state.value.activeProfile).isEqualTo(OpticalProfile.LANES_1)
            assertThat(pipeline.state.value.lastCapturedPacket!!.payloadBytes).isEqualTo(goldenPayloadBytes)
        }
    }

    // ------------------------------------------------------------------------
    // Waveform & Snapshot Helpers
    // ------------------------------------------------------------------------

    private class PiecewiseWaveform(
        private val segments: List<Pair<Long, Boolean>>,
        val totalDurationNs: Long,
    ) {
        private fun levelAt(tRelNs: Long): Boolean {
            if (tRelNs < 0L || tRelNs >= totalDurationNs) return false
            var lo = 0
            var hi = segments.lastIndex
            var ans = 0
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (segments[mid].first <= tRelNs) {
                    ans = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            return segments[ans].second
        }

        fun sampleWithRollingShutter(
            tRelNs: Long,
            lowVal: Float,
            highVal: Float,
            shutterSpanNs: Long,
        ): Float {
            if (shutterSpanNs <= 0L) {
                return if (levelAt(tRelNs)) highVal else lowVal
            }
            val taps = 5
            var highCount = 0
            val half = shutterSpanNs / 2L
            for (k in 0 until taps) {
                val sampleT = tRelNs - half + (shutterSpanNs * k) / (taps - 1)
                if (levelAt(sampleT)) highCount++
            }
            val frac = highCount.toFloat() / taps.toFloat()
            return lowVal + (highVal - lowVal) * frac
        }
    }

    private class ParallelWaveform(
        private val lanes: Array<PiecewiseWaveform>,
        val totalDurationNs: Long,
    ) {
        fun sampleLanes(
            tRelNs: Long,
            laneLow: FloatArray,
            laneHigh: FloatArray,
            laneSkewNs: LongArray = LongArray(lanes.size),
            shutterSpanNs: Long = 0L,
        ): FloatArray = FloatArray(lanes.size) { l ->
            lanes[l].sampleWithRollingShutter(
                tRelNs = tRelNs + laneSkewNs[l],
                lowVal = laneLow[l],
                highVal = laneHigh[l],
                shutterSpanNs = shutterSpanNs,
            )
        }
    }

    private fun buildMonochromeFullWaveform(
        profile: OpticalProfile,
        frameBytes: ByteArray,
        handoverNs: Long = DiscoveryProtocol.PAYLOAD_HANDOVER_NS,
        trailingPauseNs: Long = DiscoveryProtocol.TRAILING_PAUSE_NS,
        extraSyncPairs: Int = 0,
    ): PiecewiseWaveform {
        val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
        val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(profile, extraSyncPairs = extraSyncPairs)
        val payLevels = FourBFiveB.encodeMonochromeLevels(frameBytes)

        val segs = ArrayList<Pair<Long, Boolean>>(discLevels.size + payLevels.size + 3)
        var t = 0L
        for (lvl in discLevels) {
            segs.add(t to lvl)
            t += cellNs
        }
        segs.add(t to false)
        t += handoverNs
        for (lvl in payLevels) {
            segs.add(t to lvl)
            t += cellNs
        }
        segs.add(t to false)
        t += trailingPauseNs
        return PiecewiseWaveform(segs, t)
    }

    private fun buildParallelFullWaveform(
        profile: OpticalProfile,
        frameBytes: ByteArray,
        reversed: Boolean = false,
        handoverNs: Long = DiscoveryProtocol.PAYLOAD_HANDOVER_NS,
        trailingPauseNs: Long = DiscoveryProtocol.TRAILING_PAUSE_NS,
    ): ParallelWaveform {
        val cellNs = DiscoveryProtocol.CELL_PERIOD_NS
        val laneCount = profile.laneCount
        val discLevels = DiscoveryProtocol.encodeDiscoveryLevels(profile)
        val payLanes = FourBFiveB.encodeParallelLevels(frameBytes, streamCount = laneCount)

        var totalDuration = 0L
        val waveforms = Array(laneCount) { slot ->
            val logicalLane = if (reversed) laneCount - 1 - slot else slot
            val segs = ArrayList<Pair<Long, Boolean>>(discLevels.size + payLanes[logicalLane].size + 3)
            var t = 0L
            for (lvl in discLevels) {
                segs.add(t to lvl)
                t += cellNs
            }
            segs.add(t to false)
            t += handoverNs
            for (lvl in payLanes[logicalLane]) {
                segs.add(t to lvl)
                t += cellNs
            }
            segs.add(t to false)
            t += trailingPauseNs
            totalDuration = t
            PiecewiseWaveform(segs, t)
        }
        return ParallelWaveform(waveforms, totalDuration)
    }

    private fun buildCustomDiscoveryLevels(version: Int, profileCode5: Int): BooleanArray {
        val syncCells = DiscoveryProtocol.SYNC_TOGGLE_CELLS
        val prefixLen = syncCells + (version + 1) + 1
        val out = BooleanArray(prefixLen + DiscoveryProtocol.PROFILE_CELLS)
        var idx = 0
        for (i in 0 until syncCells) {
            out[idx++] = (i and 1) == 0
        }
        repeat(version + 1) { out[idx++] = true }
        out[idx++] = false
        for (k in 4 downTo 0) {
            out[idx++] = ((profileCode5 ushr k) and 1) != 0
        }
        return out
    }

    private fun feedLevels(
        pipeline: OpticalReceiverPipeline,
        sampler: ScriptedBlobSampler,
        startNs: Long,
        frameDtNs: Long,
        levels: BooleanArray,
    ): Long {
        var ts = startNs
        repeat(3) {
            sampler.nextSnapshot = makeUniformSnapshot(ts, 0.05f)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
        }
        val dStart = ts
        val dEnd = dStart + levels.size * DiscoveryProtocol.CELL_PERIOD_NS
        while (ts < dEnd + 4 * DiscoveryProtocol.CELL_PERIOD_NS) {
            val idx = ((ts - dStart) / DiscoveryProtocol.CELL_PERIOD_NS).toInt()
            val high = idx in levels.indices && levels[idx]
            sampler.nextSnapshot = makeUniformSnapshot(ts, if (high) 0.92f else 0.05f)
            pipeline.onFrame(dummyLuminanceFrame(ts))
            ts += frameDtNs
        }
        return ts
    }

    private fun makeUniformSnapshot(timestampNs: Long, luminance: Float): FrameBlobSnapshot {
        val high = luminance >= 0.5f
        val channels = BlobRole.entries.mapIndexed { idx, role ->
            ChannelSample(
                role = role,
                luminance = luminance,
                isHigh = high,
                rawLuminance = luminance,
                laneIndex = idx,
            )
        }
        return FrameBlobSnapshot(
            timestampNs = timestampNs,
            channels = channels,
            laneMask = if (high) 0xF else 0x0,
        )
    }

    private fun makeParallelLuminanceSnapshot(
        timestampNs: Long,
        laneLuminances: FloatArray,
    ): FrameBlobSnapshot {
        var mask = 0
        val channels = List(laneLuminances.size) { idx ->
            val lum = laneLuminances[idx].coerceIn(0f, 1f)
            val high = lum >= 0.5f
            if (high && idx < 31) mask = mask or (1 shl idx)
            ChannelSample(
                role = BlobRole.forIndex(idx),
                luminance = lum,
                isHigh = high,
                rawLuminance = lum,
                laneIndex = idx,
            )
        }
        return FrameBlobSnapshot(
            timestampNs = timestampNs,
            channels = channels,
            laneMask = mask,
        )
    }

    private fun renderYuv420SquareRgbStripFrame(
        timestampNs: Long,
        width: Int,
        height: Int,
        pitchPx: Float,
        tileLongFrac: Float,
        tileCrossFrac: Float,
        angleDeg: Float,
        palette: Array<IntArray>,
        sampleMasksAt: (Long) -> IntArray,
        rollingShutterNs: Long,
        addPlateauNoise: Boolean = false,
    ): LuminanceFrame {
        val rPlane = IntArray(width * height) { 8 }
        val gPlane = IntArray(width * height) { 8 }
        val bPlane = IntArray(width * height) { 8 }

        val cx0 = width * 0.5f
        val cy0 = height * 0.5f
        val rad = Math.toRadians(angleDeg.toDouble())
        val dirX = cos(rad).toFloat()
        val dirY = sin(rad).toFloat()
        val perpX = -dirY
        val perpY = dirX
        val halfLong = pitchPx * tileLongFrac * 0.5f
        val halfCross = pitchPx * tileCrossFrac * 0.5f
        val count = 4
        val softEdge = 1.6f

        for (y in 0 until height) {
            val rowOffsetNs = if (rollingShutterNs > 0L) {
                ((y.toFloat() / height.toFloat() - 0.5f) * rollingShutterNs).toLong()
            } else {
                0L
            }
            val rowMasks = sampleMasksAt(timestampNs + rowOffsetNs)
            val rowOff = y * width
            val dy0 = y - cy0
            for (x in 0 until width) {
                val dx0 = x - cx0
                val along = dx0 * dirX + dy0 * dirY
                val cross = dx0 * perpX + dy0 * perpY
                val absCross = kotlin.math.abs(cross)
                if (absCross > halfCross + softEdge) continue

                val crossW = if (absCross <= halfCross) {
                    1f
                } else {
                    (1f - (absCross - halfCross) / softEdge).coerceIn(0f, 1f)
                }

                for (i in 0 until count) {
                    val slotU = (i - (count - 1) * 0.5f) * pitchPx
                    val du = kotlin.math.abs(along - slotU)
                    if (du > halfLong + softEdge) continue
                    val mask = rowMasks[i] and 7
                    if (mask == 0) continue
                    val longW = if (du <= halfLong) {
                        1f
                    } else {
                        (1f - (du - halfLong) / softEdge).coerceIn(0f, 1f)
                    }
                    val wgt = crossW * longW
                    val rgb = palette[mask]
                    val idx = rowOff + x
                    val noise = if (addPlateauNoise && ((x + y) and 1) == 0) -1 else 0
                    rPlane[idx] = (rPlane[idx] + (rgb[0] * wgt).toInt() + noise).coerceIn(0, 255)
                    gPlane[idx] = (gPlane[idx] + (rgb[1] * wgt).toInt() + noise).coerceIn(0, 255)
                    bPlane[idx] = (bPlane[idx] + (rgb[2] * wgt).toInt() + noise).coerceIn(0, 255)
                }
            }
        }

        val yBytes = ByteArray(width * height)
        val uvW = width / 2
        val uvH = height / 2
        val uBytes = ByteArray(uvW * uvH)
        val vBytes = ByteArray(uvW * uvH)

        for (i in 0 until width * height) {
            val r = rPlane[i]
            val g = gPlane[i]
            val b = bPlane[i]
            yBytes[i] = (((77 * r + 150 * g + 29 * b + 128) shr 8).coerceIn(0, 255)).toByte()
        }
        for (uy in 0 until uvH) {
            for (ux in 0 until uvW) {
                val px = (uy * 2) * width + (ux * 2)
                val r = (rPlane[px] + rPlane[px + 1] + rPlane[px + width] + rPlane[px + width + 1]) / 4
                val g = (gPlane[px] + gPlane[px + 1] + gPlane[px + width] + gPlane[px + width + 1]) / 4
                val b = (bPlane[px] + bPlane[px + 1] + bPlane[px + width] + bPlane[px + width + 1]) / 4
                val u = (((-43 * r - 85 * g + 128 * b + 128) shr 8) + 128).coerceIn(0, 255)
                val v = (((128 * r - 107 * g - 21 * b + 128) shr 8) + 128).coerceIn(0, 255)
                val uvIdx = uy * uvW + ux
                uBytes[uvIdx] = u.toByte()
                vBytes[uvIdx] = v.toByte()
            }
        }

        return LuminanceFrame(
            width = width,
            height = height,
            rowStride = width,
            pixelStride = 1,
            rotationDegrees = 0,
            timestampNs = timestampNs,
            yPlane = yBytes,
            uPlane = uBytes,
            vPlane = vBytes,
            uvRowStride = uvW,
            uvPixelStride = 1,
        )
    }

    private class RgbWaveform(
        val discoveryMasks: IntArray,
        val payloadRegionMasks: Array<IntArray>,
        val regionCount: Int,
        val reversedRegions: Boolean,
    ) {
        val discoveryDurationNs: Long = discoveryMasks.size * DiscoveryProtocol.CELL_PERIOD_NS
        val handoverEndNs: Long = discoveryDurationNs + DiscoveryProtocol.PAYLOAD_HANDOVER_NS
        val payloadCells: Int = payloadRegionMasks[0].size
        val payloadEndNs: Long = handoverEndNs + payloadCells * DiscoveryProtocol.CELL_PERIOD_NS
        val totalDurationNs: Long = payloadEndNs + DiscoveryProtocol.TRAILING_PAUSE_NS

        fun sampleMasks(tRelNs: Long): IntArray {
            if (tRelNs < 0L || tRelNs >= payloadEndNs) return IntArray(regionCount) { 0 }
            if (tRelNs < discoveryDurationNs) {
                val cell = (tRelNs / DiscoveryProtocol.CELL_PERIOD_NS).toInt()
                    .coerceIn(0, discoveryMasks.lastIndex)
                val mask = discoveryMasks[cell]
                return IntArray(regionCount) { mask }
            }
            if (tRelNs < handoverEndNs) {
                return IntArray(regionCount) { 0 }
            }
            val cell = ((tRelNs - handoverEndNs) / DiscoveryProtocol.CELL_PERIOD_NS).toInt()
                .coerceIn(0, payloadCells - 1)
            return IntArray(regionCount) { slotIdx ->
                val logicalRegion = if (reversedRegions) (regionCount - 1 - slotIdx) else slotIdx
                payloadRegionMasks[logicalRegion][cell]
            }
        }
    }

    private fun buildRgbFullWaveform(
        profile: OpticalProfile,
        frameBytes: ByteArray,
        reversedRegions: Boolean,
    ): RgbWaveform {
        val discoveryMasks = DiscoveryProtocol.encodeDiscoveryRgbMasks(profile)
        val payloadMasks = FourBFiveB.encodeParallelRgbMasks(frameBytes, regionCount = profile.laneCount)
        return RgbWaveform(
            discoveryMasks = discoveryMasks,
            payloadRegionMasks = payloadMasks,
            regionCount = profile.laneCount,
            reversedRegions = reversedRegions,
        )
    }

    private fun makeRgbSnapshot(
        timestampNs: Long,
        regionMasks: IntArray,
        low: Float = 0.06f,
        high: Float = 0.90f,
    ): FrameBlobSnapshot {
        var laneMask = 0
        val channels = List(regionMasks.size) { idx ->
            val m = regionMasks[idx] and 7
            val r = if ((m and 4) != 0) high else low
            val g = if ((m and 2) != 0) high else low
            val b = if ((m and 1) != 0) high else low
            val peak = maxOf(r, g, b)
            val isHigh = peak >= 0.5f
            if (isHigh && idx < 31) laneMask = laneMask or (1 shl idx)
            ChannelSample(
                role = BlobRole.forIndex(idx),
                luminance = peak,
                isHigh = isHigh,
                rawLuminance = peak,
                laneIndex = idx,
                red = r,
                green = g,
                blue = b,
                rawRed = r,
                rawGreen = g,
                rawBlue = b,
            )
        }
        return FrameBlobSnapshot(
            timestampNs = timestampNs,
            channels = channels,
            laneMask = laneMask,
        )
    }

    private fun makeRgbSnapshotFromTable(
        timestampNs: Long,
        regionMasks: IntArray,
        table: Array<FloatArray>,
    ): FrameBlobSnapshot {
        var laneMask = 0
        val channels = List(regionMasks.size) { idx ->
            val rgb = table[regionMasks[idx] and 7]
            val r = rgb[0]
            val g = rgb[1]
            val b = rgb[2]
            val peak = maxOf(r, g, b)
            val isHigh = peak >= 0.5f
            if (isHigh && idx < 31) laneMask = laneMask or (1 shl idx)
            ChannelSample(
                role = BlobRole.forIndex(idx),
                luminance = peak,
                isHigh = isHigh,
                rawLuminance = peak,
                laneIndex = idx,
                red = r,
                green = g,
                blue = b,
                rawRed = r,
                rawGreen = g,
                rawBlue = b,
            )
        }
        return FrameBlobSnapshot(
            timestampNs = timestampNs,
            channels = channels,
            laneMask = laneMask,
        )
    }

    private fun renderYuv420RgbStripFrame(
        timestampNs: Long,
        regionMasks: IntArray,
    ): LuminanceFrame {
        val width = 240
        val height = 320
        val rPlane = IntArray(width * height) { 14 }
        val gPlane = IntArray(width * height) { 14 }
        val bPlane = IntArray(width * height) { 14 }

        val count = regionMasks.size
        val cx0 = width * 0.5f
        val cy0 = height * 0.5f
        val pitch = if (count == 1) 0f else 34f
        val radius = if (count == 1) 12f else 5.5f

        for (i in 0 until count) {
            val m = regionMasks[i] and 7
            val ledR = if ((m and 4) != 0) 235f else 0f
            val ledG = if ((m and 2) != 0) 235f else 0f
            val ledB = if ((m and 1) != 0) 235f else 0f
            if (ledR == 0f && ledG == 0f && ledB == 0f) continue

            val lx = cx0 + (i - (count - 1) * 0.5f) * pitch
            val ly = cy0
            val bound = (radius * 2.5f).toInt()
            val inv2Sigma2 = 1f / (2f * radius * radius)
            val yMin = (ly.toInt() - bound).coerceAtLeast(0)
            val yMax = (ly.toInt() + bound).coerceAtMost(height - 1)
            val xMin = (lx.toInt() - bound).coerceAtLeast(0)
            val xMax = (lx.toInt() + bound).coerceAtMost(width - 1)
            for (y in yMin..yMax) {
                val dy = y - ly
                val rowOff = y * width
                for (x in xMin..xMax) {
                    val dx = x - lx
                    val wgt = exp(-(dx * dx + dy * dy) * inv2Sigma2)
                    val idx = rowOff + x
                    rPlane[idx] = (rPlane[idx] + (ledR * wgt).toInt()).coerceIn(0, 255)
                    gPlane[idx] = (gPlane[idx] + (ledG * wgt).toInt()).coerceIn(0, 255)
                    bPlane[idx] = (bPlane[idx] + (ledB * wgt).toInt()).coerceIn(0, 255)
                }
            }
        }

        val yBytes = ByteArray(width * height)
        val uvW = width / 2
        val uvH = height / 2
        val uBytes = ByteArray(uvW * uvH)
        val vBytes = ByteArray(uvW * uvH)

        for (y in 0 until height) {
            val rowOff = y * width
            for (x in 0 until width) {
                val idx = rowOff + x
                val r = rPlane[idx]
                val g = gPlane[idx]
                val b = bPlane[idx]
                val yy = ((77 * r + 150 * g + 29 * b + 128) shr 8).coerceIn(0, 255)
                yBytes[idx] = yy.toByte()
            }
        }
        for (uy in 0 until uvH) {
            for (ux in 0 until uvW) {
                val px = (uy * 2) * width + (ux * 2)
                val r = (rPlane[px] + rPlane[px + 1] + rPlane[px + width] + rPlane[px + width + 1]) / 4
                val g = (gPlane[px] + gPlane[px + 1] + gPlane[px + width] + gPlane[px + width + 1]) / 4
                val b = (bPlane[px] + bPlane[px + 1] + bPlane[px + width] + bPlane[px + width + 1]) / 4
                val u = (((-43 * r - 85 * g + 128 * b + 128) shr 8) + 128).coerceIn(0, 255)
                val v = (((128 * r - 107 * g - 21 * b + 128) shr 8) + 128).coerceIn(0, 255)
                val uvIdx = uy * uvW + ux
                uBytes[uvIdx] = u.toByte()
                vBytes[uvIdx] = v.toByte()
            }
        }

        return LuminanceFrame(
            width = width,
            height = height,
            rowStride = width,
            pixelStride = 1,
            rotationDegrees = 0,
            timestampNs = timestampNs,
            yPlane = yBytes,
            uPlane = uBytes,
            vPlane = vBytes,
            uvRowStride = uvW,
            uvPixelStride = 1,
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

    private class ScriptedBlobSampler : BlobSampler {
        lateinit var nextSnapshot: FrameBlobSnapshot
        override fun sample(frame: LuminanceFrame, regions: List<BlobRegion>): FrameBlobSnapshot = nextSnapshot
        override fun reset() = Unit
    }
}
