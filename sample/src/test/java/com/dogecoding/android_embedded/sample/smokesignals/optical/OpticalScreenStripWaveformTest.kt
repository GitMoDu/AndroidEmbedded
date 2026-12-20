package com.dogecoding.android_embedded.sample.smokesignals.optical

import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.DiscoveryProtocol
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.FourBFiveB
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.FramerEvent
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.OpticalPacketFramer
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.OpticalProfile
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class OpticalScreenStripWaveformTest {

    @Test
    fun mono4Lane_roundTripsThroughParallelSymbolFramer() {
        val payload = "Hello 4-lane v1!".toByteArray(Charsets.UTF_8)
        val wireBytes = OpticalBurstEncoder.buildValidatedFrame(payload)
        val waveform = OpticalScreenStripEncoder.encode(OpticalProfile.LANES_4, wireBytes)

        assertThat(waveform.discoveryCells).isEqualTo(DiscoveryProtocol.ENCODED_CELLS)
        assertThat(waveform.regionCount).isEqualTo(4)

        val decoded = decodePayload(waveform)
        assertThat(decoded).isEqualTo(payload)
    }

    @Test
    fun rgb8Region_roundTripsThroughParallelSymbolFramer() {
        val payload = "RGB-8x 384bps SmokeSignals Optical v1 payload!".toByteArray(Charsets.UTF_8)
        val wireBytes = OpticalBurstEncoder.buildValidatedFrame(payload)
        val waveform = OpticalScreenStripEncoder.encode(OpticalProfile.RGB_8, wireBytes)

        assertThat(waveform.discoveryCells).isEqualTo(DiscoveryProtocol.ENCODED_CELLS)
        assertThat(waveform.regionCount).isEqualTo(8)

        // Verify RGB discovery frames use uniform cycling color masks across all 8 regions, starting with W(7).
        val firstHighDiscovery = waveform.frames
            .filter { it.phase == TransmitPhase.DISCOVERY }
            .first { it.regionMasks[0] != 0 }
        assertThat(firstHighDiscovery.regionMasks.toSet()).containsExactly(7)

        val decoded = decodePayload(waveform)
        assertThat(decoded).isEqualTo(payload)
    }

    @Test
    fun maskToColorInt_mapsPrimariesAccurately() {
        assertThat(OpticalScreenStripEncoder.maskToColorInt(0)).isEqualTo(0xFF000000.toInt())
        assertThat(OpticalScreenStripEncoder.maskToColorInt(4)).isEqualTo(0xFFFF0000.toInt())
        assertThat(OpticalScreenStripEncoder.maskToColorInt(2)).isEqualTo(0xFF00FF00.toInt())
        assertThat(OpticalScreenStripEncoder.maskToColorInt(1)).isEqualTo(0xFF0000FF.toInt())
        assertThat(OpticalScreenStripEncoder.maskToColorInt(7)).isEqualTo(0xFFFFFFFF.toInt())
    }

    private fun decodePayload(waveform: OpticalScreenStripWaveform): ByteArray {
        val profile = waveform.profile
        val payloadFrames = waveform.frames.filter { it.phase == TransmitPhase.PAYLOAD }
        val streamCount = profile.streamCount
        val channelsPerRegion = profile.channelsPerRegion

        val groupShift = IntArray(streamCount)
        val framer = OpticalPacketFramer()
        var completedPayload: ByteArray? = null

        for ((idx, frame) in payloadFrames.withIndex()) {
            for (r in 0 until profile.laneCount) {
                val mask = frame.regionMasks[r]
                if (channelsPerRegion == 1) {
                    val bit = if (mask != 0) 1 else 0
                    groupShift[r] = ((groupShift[r] shl 1) or bit) and 0x1F
                } else {
                    val base = r * 3
                    val bits = intArrayOf(
                        if ((mask and 4) != 0) 1 else 0,
                        if ((mask and 2) != 0) 1 else 0,
                        if ((mask and 1) != 0) 1 else 0,
                    )
                    for (c in 0 until 3) {
                        val s = base + c
                        groupShift[s] = ((groupShift[s] shl 1) or bits[c]) and 0x1F
                    }
                }
            }
            if ((idx + 1) % DiscoveryProtocol.CELLS_PER_GROUP == 0) {
                val symbols = IntArray(streamCount) { s ->
                    val decoded = FourBFiveB.decodeGroup(groupShift[s])
                    assertThat(decoded).isNotEqualTo(FourBFiveB.INVALID_GROUP)
                    decoded
                }
                when (
                    val ev = framer.onGroupSymbols(
                        symbols = symbols,
                        reversed = false,
                        channelsPerRegion = channelsPerRegion,
                    )
                ) {
                    is FramerEvent.PacketComplete -> {
                        assertThat(ev.linkCrcValid).isTrue()
                        completedPayload = ev.payloadBytes
                        break
                    }
                    is FramerEvent.FrameError -> {
                        throw AssertionError("Framer error: ${ev.reason}")
                    }
                    else -> Unit
                }
            }
        }
        return requireNotNull(completedPayload) { "Did not complete optical packet" }
    }
}
