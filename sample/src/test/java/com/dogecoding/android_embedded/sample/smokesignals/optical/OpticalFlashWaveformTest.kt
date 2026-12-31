package com.dogecoding.android_embedded.sample.smokesignals.optical

import com.dogecoding.android_embedded.inertia.components.compact_field_stream.CfsConcept
import com.dogecoding.android_embedded.inertia.components.compact_field_stream.CfsNumeric
import com.dogecoding.android_embedded.inertia.components.compact_field_stream.CompactFieldStreamDocument
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.DiscoveryProtocol
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.FourBFiveB
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.FourBFiveBDecodeEvent
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.FourBFiveBDecoder
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.FramerEvent
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.OpticalPacketFramer
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.OpticalProfile
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.random.Random

/**
 * Verifies that waveforms produced by [OpticalBurstEncoder] for the phone flash transmitter
 * decode end-to-end through the library's real [FourBFiveBDecoder], [OpticalPacketFramer],
 * and [CompactFieldStreamDocument].
 */
class OpticalFlashWaveformTest {

    @Test
    fun quickPingBurst_roundTripsThroughReal1LaneDecoderAndFramer() {
        val payload = "PING".toByteArray(Charsets.UTF_8)
        val wireBytes = OpticalBurstEncoder.buildValidatedFrame(payload)
        val waveform = OpticalBurstEncoder.encodeMonochromeBurst(wireBytes)

        assertThat(waveform.discoveryCells).isEqualTo(DiscoveryProtocol.ENCODED_CELLS)
        assertThat(waveform.payloadCells).isEqualTo(FourBFiveB.parallelCellCount(wireBytes.size, 1))
        assertThat(waveform.totalDurationNs).isEqualTo(
            DiscoveryProtocol.nominalDurationUs(wireBytes.size, OpticalProfile.LANES_1) * 1_000L,
        )

        val decoded = decodeThroughRealReceiver(waveform)
        assertThat(decoded.profile).isEqualTo(OpticalProfile.LANES_1)
        assertThat(decoded.linkCrcValid).isTrue()
        assertThat(decoded.payloadBytes).isEqualTo(payload)
    }

    @Test
    fun cfsDocumentBurst_roundTripsAndParsesCompactFieldStream() {
        val cfsBytes = OpticalBurstEncoder.buildSampleCfsDocumentBytes(
            bootCounter = 42UL,
            upTimeSeconds = 3600UL,
            temperatureCentiKelvin = 29815UL,
        )
        val wireBytes = OpticalBurstEncoder.buildValidatedFrame(cfsBytes)
        val waveform = OpticalBurstEncoder.encodeMonochromeBurst(wireBytes)

        val decoded = decodeThroughRealReceiver(waveform)
        assertThat(decoded.profile).isEqualTo(OpticalProfile.LANES_1)
        assertThat(decoded.linkCrcValid).isTrue()

        val parsed = CompactFieldStreamDocument.parse(decoded.payloadBytes)
        assertThat(parsed).isInstanceOf(CompactFieldStreamDocument.ParseResult.Valid::class.java)
        val doc = (parsed as CompactFieldStreamDocument.ParseResult.Valid).document
        assertThat(doc.version).isEqualTo(1UL)
        val odometer = doc.findFirstStructure(CfsConcept.ODOMETER)!!
        assertThat(odometer.findFirstNumeric(CfsNumeric.COUNTER)?.asUnsigned()).isEqualTo(42UL)
        assertThat(odometer.findFirstNumeric(CfsNumeric.DURATION_SECONDS)?.asUnsigned()).isEqualTo(3600UL)
        val temp = doc.children[1] as CompactFieldStreamDocument.CfsNode.Numeric
        assertThat(temp.vocabulary).isEqualTo(CfsNumeric.TEMPERATURE_CENTI_KELVIN)
        assertThat(temp.asUnsigned()).isEqualTo(29815UL)
    }

    @Test
    fun burstWithRealisticTorchHalJitter_stillDecodesCleanly() {
        val payload = "Hello Optical v1!".toByteArray(Charsets.UTF_8)
        val wireBytes = OpticalBurstEncoder.buildValidatedFrame(payload)
        val waveform = OpticalBurstEncoder.encodeMonochromeBurst(wireBytes)

        // Simulate +/- 1.75 ms random torch HAL transition jitter (7% of 25 ms cell) at 60 fps camera capture.
        val decoded = decodeThroughRealReceiver(waveform, maxJitterNs = 1_750_000L)
        assertThat(decoded.linkCrcValid).isTrue()
        assertThat(String(decoded.payloadBytes, Charsets.UTF_8)).isEqualTo("Hello Optical v1!")
    }

    @Test
    fun coalescedTransitions_alternateCleanlyAndEndLow() {
        val wireBytes = OpticalBurstEncoder.buildValidatedFrame("EdgeCheck".toByteArray(Charsets.UTF_8))
        val waveform = OpticalBurstEncoder.encodeMonochromeBurst(wireBytes)
        val transitions = waveform.coalescedTransitions()

        assertThat(transitions).isNotEmpty()
        assertThat(transitions.first().levelHigh).isTrue()
        assertThat(transitions.last().levelHigh).isFalse()
        for (i in 1 until transitions.size) {
            assertThat(transitions[i].levelHigh).isNotEqualTo(transitions[i - 1].levelHigh)
            assertThat(transitions[i].offsetNs).isGreaterThan(transitions[i - 1].offsetNs)
        }
    }

    @Test
    fun parseHexBytes_handlesSeparatorsAndRejectsInvalidInput() {
        assertThat(OpticalBurstEncoder.parseHexBytes("0xDE, AD:be ef"))
            .isEqualTo(byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()))
        assertThat(OpticalBurstEncoder.parseHexBytes("")).isEmpty()
        assertThat(OpticalBurstEncoder.parseHexBytes("ABC")).isNull()
        assertThat(OpticalBurstEncoder.parseHexBytes("ZZ")).isNull()
    }

    @Test
    fun flashTimingOverrunGuard_allowsFastHalAndIsolatedHiccups() {
        val guard = FlashTimingOverrunGuard(cellPeriodMs = 25f)
        repeat(100) { i ->
            val lagMs = if (i == 10 || i == 50) 18f else 0.3f
            val halMs = if (i % 2 == 0) 10f else 5f
            assertThat(guard.recordTransition(scheduleLagMs = lagMs, halCallMs = halMs)).isFalse()
        }
        assertThat(guard.consecutiveOverruns).isEqualTo(0)
        assertThat(guard.peakHalCallMs).isEqualTo(10f)
    }

    @Test
    fun flashTimingOverrunGuard_tripsQuicklyOnSlowTorchHalDrift() {
        val guard = FlashTimingOverrunGuard(cellPeriodMs = 25f)
        // Simulate Samsung-like HAL: 21 ms ON, 65 ms OFF on 25 ms cells -> lag grows 0 -> 0 -> 40 -> 37 -> 77 ms.
        assertThat(guard.recordTransition(scheduleLagMs = 0.1f, halCallMs = 21f)).isFalse()
        assertThat(guard.recordTransition(scheduleLagMs = 0.2f, halCallMs = 65f)).isFalse()
        assertThat(guard.recordTransition(scheduleLagMs = 40.1f, halCallMs = 22f)).isFalse()
        assertThat(guard.recordTransition(scheduleLagMs = 37.2f, halCallMs = 65f)).isFalse()
        assertThat(guard.recordTransition(scheduleLagMs = 77.3f, halCallMs = 21f)).isTrue()
        assertThat(guard.peakHalCallMs).isEqualTo(65f)
        assertThat(guard.peakLagMs).isWithin(0.01f).of(77.3f)

        guard.reset()
        assertThat(guard.consecutiveOverruns).isEqualTo(0)
        assertThat(guard.peakHalCallMs).isEqualTo(0f)
    }

    private class DecodedBurst(
        val profile: OpticalProfile,
        val payloadBytes: ByteArray,
        val linkCrcValid: Boolean,
    )

    private fun decodeThroughRealReceiver(
        waveform: OpticalBurstWaveform,
        framePeriodNs: Long = 16_666_667L, // 60 fps camera
        maxJitterNs: Long = 0L,
    ): DecodedBurst {
        val decoder = FourBFiveBDecoder()
        val framer = OpticalPacketFramer()
        val rng = Random(12345)

        val leadQuietNs = 250_000_000L
        val trailQuietNs = 300_000_000L
        val burstStartNs = 1_000_000_000L + leadQuietNs
        val endTs = burstStartNs + waveform.totalDurationNs + trailQuietNs

        val jitteredTransitions = waveform.coalescedTransitions().map { t ->
            val offsetJitter = if (maxJitterNs > 0L) rng.nextLong(-maxJitterNs, maxJitterNs + 1L) else 0L
            (t.offsetNs + offsetJitter).coerceAtLeast(0L) to t.levelHigh
        }

        fun levelAtRelNs(relNs: Long): Boolean {
            if (relNs < 0L || relNs >= waveform.totalDurationNs) return false
            if (maxJitterNs == 0L) return waveform.levelAt(relNs)
            var cur = false
            for ((tNs, lvl) in jitteredTransitions) {
                if (relNs >= tNs) cur = lvl else break
            }
            return cur
        }

        var validatedProfile: OpticalProfile? = null
        var completed: FramerEvent.PacketComplete? = null

        var ts = 1_000_000_000L
        while (ts <= endTs) {
            val high = levelAtRelNs(ts - burstStartNs)
            val brightness = if (high) 0.93f else 0.05f
            when (val ev = decoder.process(ts, brightness)) {
                is FourBFiveBDecodeEvent.DescriptorValidated -> {
                    validatedProfile = ev.descriptor.profile
                }
                is FourBFiveBDecodeEvent.PayloadSymbol -> {
                    when (val fe = framer.onSymbol(ev.symbol)) {
                        is FramerEvent.PacketComplete -> {
                            completed = fe
                        }
                        is FramerEvent.FrameError -> {
                            throw AssertionError("Framer error: ${fe.reason}")
                        }
                        else -> Unit
                    }
                }
                is FourBFiveBDecodeEvent.Failed -> {
                    if (completed == null) {
                        throw AssertionError("Decoder failed before packet completion: ${ev.reason}")
                    }
                }
                else -> Unit
            }
            ts += framePeriodNs
        }

        val packet = requireNotNull(completed) { "Receiver did not complete a packet" }
        val profile = requireNotNull(validatedProfile) { "Receiver did not validate discovery descriptor" }
        return DecodedBurst(
            profile = profile,
            payloadBytes = packet.payloadBytes,
            linkCrcValid = packet.linkCrcValid,
        )
    }
}
