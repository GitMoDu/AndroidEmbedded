package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class RoiBlobSamplerTest {

    @Test
    fun sample_illuminatedFourLanes_decodesLaneMaskAndReversedOrder() {
        val width = 200
        val height = 100
        val regions = BlobLayoutPreset.HORIZONTAL_STRIP.defaultRegions()
        assertThat(regions).hasSize(4)
        val sampler = RoiBlobSampler(
            thresholdConfig = ThresholdConfig(lowThreshold = 0.40f, highThreshold = 0.60f),
            autoAdaptive = false,
        )

        // Target lane pattern: L0=1, L1=0, L2=1, L3=0 -> mask 0b0101 = 0x5
        val expectedMask = 0x5
        val yPlane = ByteArray(width * height) { 10 } // dark room background

        for (region in regions) {
            val isLit = ((expectedMask shr region.role.laneIndex) and 1) == 1
            if (isLit) {
                paintCircle(
                    buffer = yPlane,
                    width = width,
                    height = height,
                    cx = (region.center.x * (width - 1)).toInt(),
                    cy = (region.center.y * (height - 1)).toInt(),
                    radius = 8,
                    value = 245,
                )
            }
        }

        val frame = LuminanceFrame(
            width = width,
            height = height,
            rowStride = width,
            pixelStride = 1,
            rotationDegrees = 0,
            timestampNs = 1_000L,
            yPlane = yPlane,
        )

        val snapshot = sampler.sample(frame, regions)
        assertThat(snapshot.laneMask).isEqualTo(expectedMask)
        assertThat(snapshot.channels.map { it.isHigh }).containsExactly(true, false, true, false).inOrder()

        // Physical slots [L0=1, L1=0, L2=1, L3=0] reversed -> [0, 1, 0, 1] -> mask 0b1010 = 0xA
        val reversed = snapshot.reversedOrder()
        assertThat(reversed.laneMask).isEqualTo(0xA)
        assertThat(reversed.channels.map { it.isHigh }).containsExactly(false, true, false, true).inOrder()
    }

    @Test
    fun sample_hysteresisBand_preservesPreviousChannelState() {
        val width = 100
        val height = 100
        val region = listOf(BlobRegion(BlobRole.LANE_0, NormalizedPoint(0.5f, 0.5f), radius = 0.05f))
        val sampler = RoiBlobSampler(
            thresholdConfig = ThresholdConfig(lowThreshold = 0.30f, highThreshold = 0.70f),
            autoAdaptive = false,
        )

        fun uniformFrame(yVal: Int) = LuminanceFrame(
            width = width,
            height = height,
            rowStride = width,
            pixelStride = 1,
            rotationDegrees = 0,
            timestampNs = 0L,
            yPlane = ByteArray(width * height) { yVal.toByte() },
        )

        // Start HIGH (y = 220 -> ~0.86)
        assertThat(sampler.sample(uniformFrame(220), region).channelFor(BlobRole.LANE_0).isHigh).isTrue()
        // Mid-band (y = 128 -> ~0.50) should stay HIGH due to hysteresis
        assertThat(sampler.sample(uniformFrame(128), region).channelFor(BlobRole.LANE_0).isHigh).isTrue()
        // Drop LOW (y = 40 -> ~0.16)
        assertThat(sampler.sample(uniformFrame(40), region).channelFor(BlobRole.LANE_0).isHigh).isFalse()
        // Return to mid-band (y = 128 -> ~0.50) should stay LOW due to hysteresis
        assertThat(sampler.sample(uniformFrame(128), region).channelFor(BlobRole.LANE_0).isHigh).isFalse()
    }

    @Test
    fun sample_fillCenterViewportCropAndRotation_alignsFourReticlesToExactDisplayedPixels() {
        // Real phone portrait scenario: 640x480 landscape sensor rotated 90 deg -> 480x640 upright,
        // displayed in a tall 1080x2400 PreviewView with fillCenter (which crops left/right edges).
        val sensorW = 640
        val sensorH = 480
        val viewportW = 1080
        val viewportH = 2400
        val yPlane = ByteArray(sensorW * sensorH) { 8 }

        val templateFrame = LuminanceFrame(
            width = sensorW,
            height = sensorH,
            rowStride = sensorW,
            pixelStride = 1,
            rotationDegrees = 90,
            timestampNs = 1_000L,
            yPlane = yPlane,
            viewportWidth = viewportW,
            viewportHeight = viewportH,
        )

        val regions = BlobLayoutPreset.HORIZONTAL_STRIP.defaultRegions(span = 0.68f)
        // Illuminate L0 + L3 (0b1001 = 0x9) at the EXACT fillCenter-mapped sensor positions.
        val expectedMask = 0x9
        for (region in regions) {
            val isLit = ((expectedMask shr region.role.laneIndex) and 1) == 1
            if (isLit) {
                val (fx, fy) = templateFrame.viewportToUprightNormalized(region.center.x, region.center.y)
                // Invert 90-degree upright -> raw sensor mapping: bx = fy, by = 1 - fx
                val bx = (fy * (sensorW - 1)).toInt()
                val by = ((1f - fx) * (sensorH - 1)).toInt()
                paintCircle(
                    buffer = yPlane,
                    width = sensorW,
                    height = sensorH,
                    cx = bx,
                    cy = by,
                    radius = 6,
                    value = 240,
                )
            }
        }

        val sampler = RoiBlobSampler()
        val snapshot = sampler.sample(templateFrame, regions)

        assertThat(snapshot.laneMask).isEqualTo(expectedMask)
    }

    @Test
    fun sample_pointSourceSmallLedInDarkCircle_detectsBrightCoreWithTop3Mean() {
        val width = 300
        val height = 300
        val yPlane = ByteArray(width * height) { 5 }

        paintCircle(
            buffer = yPlane,
            width = width,
            height = height,
            cx = 150,
            cy = 150,
            radius = 3,
            value = 210,
        )

        val frame = LuminanceFrame(
            width = width,
            height = height,
            rowStride = width,
            pixelStride = 1,
            rotationDegrees = 0,
            timestampNs = 2_000L,
            yPlane = yPlane,
        )
        val region = listOf(BlobRegion(BlobRole.LANE_0, NormalizedPoint(0.5f, 0.5f), radius = 0.05f))
        val sampler = RoiBlobSampler(autoAdaptive = false)

        val snapshot = sampler.sample(frame, region)
        assertThat(snapshot.channelFor(BlobRole.LANE_0).isHigh).isTrue()
        assertThat(snapshot.channelFor(BlobRole.LANE_0).luminance).isGreaterThan(0.5f)
    }

    @Test
    fun calibrateFromDiscovery_setsPerSlotThresholdsForVignettedFourLanes() {
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val offSnap = FrameBlobSnapshot(
            timestampNs = 100L,
            channels = BlobRole.entries.map { role ->
                ChannelSample(role = role, luminance = 0.05f, isHigh = false)
            },
            laneMask = 0x0,
        )
        val onLums = floatArrayOf(0.40f, 0.80f, 0.85f, 0.45f)
        val onSnap = FrameBlobSnapshot(
            timestampNs = 200L,
            channels = BlobRole.entries.mapIndexed { idx, role ->
                ChannelSample(role = role, luminance = onLums[idx], isHigh = true)
            },
            laneMask = 0xF,
        )

        repeat(4) { sampler.calibrateFromDiscovery(isAllOn = false, snapshot = offSnap) }
        repeat(4) { sampler.calibrateFromDiscovery(isAllOn = true, snapshot = onSnap) }

        // Sample one frame so per-slot adaptive thresholds are evaluated into telemetry.
        val regions = BlobLayoutPreset.HORIZONTAL_STRIP.defaultRegions()
        val frame = LuminanceFrame(
            width = 200,
            height = 100,
            rowStride = 200,
            pixelStride = 1,
            rotationDegrees = 0,
            timestampNs = 300L,
            yPlane = ByteArray(200 * 100) { 10 },
        )
        sampler.sample(frame, regions)

        val telemetry = sampler.adaptiveTelemetry()
        assertThat(telemetry.calibrated).isTrue()
        assertThat(telemetry.perSlotThresholds).hasSize(4)
        // Outer vignetted lanes L0/L3 must have lower thresholds than bright inner lanes L1/L2.
        assertThat(telemetry.perSlotThresholds[0]).isLessThan(telemetry.perSlotThresholds[1])
        assertThat(telemetry.perSlotThresholds[3]).isLessThan(telemetry.perSlotThresholds[2])
    }

    @Test
    fun sample_nonZeroLowPedestal_anchorsGlobalOffAndBinarizesLowVsHigh() {
        val width = 200
        val height = 100
        val regions = BlobLayoutPreset.HORIZONTAL_STRIP.defaultRegions()
        val sampler = RoiBlobSampler(autoAdaptive = true)

        fun buildPedestalFrame(mask: Int, ts: Long): LuminanceFrame {
            val yPlane = ByteArray(width * height) { 10 }
            for (region in regions) {
                val isHigh = ((mask shr region.role.laneIndex) and 1) == 1
                paintCircle(
                    buffer = yPlane,
                    width = width,
                    height = height,
                    cx = (region.center.x * (width - 1)).toInt(),
                    cy = (region.center.y * (height - 1)).toInt(),
                    radius = 7,
                    value = if (isHigh) 225 else 75,
                )
            }
            return LuminanceFrame(
                width = width,
                height = height,
                rowStride = width,
                pixelStride = 1,
                rotationDegrees = 0,
                timestampNs = ts,
                yPlane = yPlane,
            )
        }

        // Pre-burst steady all-LOW pedestal frames + alternating discovery HIGH/LOW calibration
        var ts = 1_000L
        repeat(4) {
            val snap = sampler.sample(buildPedestalFrame(0x0, ts), regions)
            sampler.calibrateFromDiscovery(isAllOn = false, snapshot = snap)
            ts += 16_666_667L
        }
        repeat(4) {
            val highSnap = sampler.sample(buildPedestalFrame(0xF, ts), regions)
            sampler.calibrateFromDiscovery(isAllOn = true, snapshot = highSnap)
            ts += 16_666_667L
            val lowSnap = sampler.sample(buildPedestalFrame(0x0, ts), regions)
            sampler.calibrateFromDiscovery(isAllOn = false, snapshot = lowSnap)
            ts += 16_666_667L
        }

        val telemetry = sampler.adaptiveTelemetry()
        assertThat(telemetry.calibrated).isTrue()
        // Net LOW pedestal = (75 - 10) / 255 ~= 0.255 -> globalOff must anchor well above 0.02!
        assertThat(telemetry.globalOff).isGreaterThan(0.18f)
        assertThat(telemetry.globalOn).isGreaterThan(0.70f)

        // All-LOW must read 0x0, all-HIGH must read 0xF, mixed patterns must read exact masks
        assertThat(sampler.sample(buildPedestalFrame(0x0, ts), regions).laneMask).isEqualTo(0x0)
        ts += 16_666_667L
        assertThat(sampler.sample(buildPedestalFrame(0xF, ts), regions).laneMask).isEqualTo(0xF)
        ts += 16_666_667L
        assertThat(sampler.sample(buildPedestalFrame(0xA, ts), regions).laneMask).isEqualTo(0xA)
        ts += 16_666_667L
        assertThat(sampler.sample(buildPedestalFrame(0x5, ts), regions).laneMask).isEqualTo(0x5)
    }

    @Test
    fun sample_pwmStripedRollingShutterLed_coreMeanSuppressesPeakRipple() {
        val width = 200
        val height = 200
        val yPlane = ByteArray(width * height) { 10 }

        // Paint a large LED circle with horizontal PWM rolling-shutter stripes (alternating 200
        // PWM-ON scanlines and 110 PWM-OFF scanlines). Top-3 peak sampling would report 200/255
        // (~0.784); bright-core spatial averaging must report the true band mean (~0.61).
        val cx = 100
        val cy = 100
        val radius = 24
        val r2 = radius * radius
        for (y in (cy - radius)..(cy + radius)) {
            val bandVal = if ((y / 3) % 2 == 0) 200 else 110
            for (x in (cx - radius)..(cx + radius)) {
                val dx = x - cx
                val dy = y - cy
                if (dx * dx + dy * dy <= r2) {
                    yPlane[y * width + x] = bandVal.toByte()
                }
            }
        }

        val frame = LuminanceFrame(
            width = width,
            height = height,
            rowStride = width,
            pixelStride = 1,
            rotationDegrees = 0,
            timestampNs = 5_000L,
            yPlane = yPlane,
        )
        val region = listOf(BlobRegion(BlobRole.LANE_0, NormalizedPoint(0.5f, 0.5f), radius = 0.14f))
        val sampler = RoiBlobSampler(autoAdaptive = false)

        val rawLum = sampler.sample(frame, region).channelFor(BlobRole.LANE_0).rawLuminance
        assertThat(rawLum).isGreaterThan(0.52f)
        assertThat(rawLum).isLessThan(0.68f)
    }

    @Test
    fun sample_autoAdaptive_bareLedBloomedHighVsPinpointLow_preservesLargeFluxContrast() {
        val width = 200
        val height = 200
        val region = listOf(BlobRegion(BlobRole.LANE_0, NormalizedPoint(0.5f, 0.5f), radius = 0.08f))
        val sampler = RoiBlobSampler(autoAdaptive = true)

        // HIGH cell: bloomed LED (r = 9 px, peak = 220) filling a substantial fraction of the r=16 ROI.
        val highPlane = ByteArray(width * height) { 0 }
        paintCircle(highPlane, width, height, cx = 100, cy = 100, radius = 9, value = 220)
        val highLum = sampler.sample(
            LuminanceFrame(width, height, width, 1, 0, 1_000L, highPlane),
            region,
        ).channelFor(BlobRole.LANE_0).luminance

        // LOW cell: tiny pinpoint die (r = 2 px) whose center pixel is still fairly bright (175).
        // Without an area floor, normalizing by coreCount (~2) would report ~0.69 vs 0.86 (collapsed!).
        val lowPlane = ByteArray(width * height) { 0 }
        paintCircle(lowPlane, width, height, cx = 100, cy = 100, radius = 2, value = 175)
        val lowLum = sampler.sample(
            LuminanceFrame(width, height, width, 1, 0, 17_666_667L, lowPlane),
            region,
        ).channelFor(BlobRole.LANE_0).luminance

        assertThat(highLum).isGreaterThan(0.75f)
        assertThat(lowLum).isLessThan(0.20f)
        assertThat(highLum - lowLum).isGreaterThan(0.55f)
    }

    @Test
    fun sample_autoAdaptive_wideDiffuserHaloDoesNotSelfCancelAfterLowCalibration() {
        val width = 200
        val height = 200
        val region = listOf(BlobRegion(BlobRole.LANE_0, NormalizedPoint(0.5f, 0.5f), radius = 0.08f))
        val sampler = RoiBlobSampler(autoAdaptive = true)

        // LOW discovery frame: dim room background = 20 everywhere, faint LED pedestal = 35.
        val lowPlane = ByteArray(width * height) { 20.toByte() }
        paintCircle(lowPlane, width, height, cx = 100, cy = 100, radius = 10, value = 35)
        val lowSnap = sampler.sample(
            LuminanceFrame(width, height, width, 1, 0, 1_000L, lowPlane),
            region,
        )
        sampler.calibrateFromDiscovery(isAllOn = false, snapshot = lowSnap)

        // HIGH frame behind a wide frosted diffuser / wall-wash: the lamp's own diffused glow raises
        // even the surrounding perpendicular wall (1.65r..2.85r away) to 130 while the core is 175!
        // Because perpBg is capped by the settled LOW-phase background (~20), the halo does NOT
        // self-cancel the HIGH signal.
        val highPlane = ByteArray(width * height) { 130.toByte() }
        paintCircle(highPlane, width, height, cx = 100, cy = 100, radius = 14, value = 175)
        val highSnap = sampler.sample(
            LuminanceFrame(width, height, width, 1, 0, 50_001_000L, highPlane),
            region,
        )

        val lowLum = lowSnap.channelFor(BlobRole.LANE_0).luminance
        val highLum = highSnap.channelFor(BlobRole.LANE_0).luminance
        assertThat(highLum).isGreaterThan(0.50f)
        assertThat(highLum - lowLum).isGreaterThan(0.45f)
    }

    @Test
    fun sample_yuv420PureBlueLed_recoversStrongBlueAndPeakLuminanceOverDarkBackground() {
        val region = listOf(BlobRegion(BlobRole.LANE_0, NormalizedPoint(0.5f, 0.5f), radius = 0.08f))
        val sampler = RoiBlobSampler(autoAdaptive = true)

        // Dark room (20, 20, 20) vs pure blue LED (0, 0, 255) whose BT.601 Y is only 29!
        val lowFrame = makeYuv420CircleFrame(
            timestampNs = 1_000L,
            bgRgb = Triple(20, 20, 20),
            circleRgb = Triple(20, 20, 20),
        )
        val blueFrame = makeYuv420CircleFrame(
            timestampNs = 17_666_667L,
            bgRgb = Triple(20, 20, 20),
            circleRgb = Triple(0, 0, 255),
        )

        val lowCh = sampler.sample(lowFrame, region).channelFor(BlobRole.LANE_0)
        val blueCh = sampler.sample(blueFrame, region).channelFor(BlobRole.LANE_0)

        // Peak-channel luminance keeps pure blue at full contrast instead of collapsing to BT.601 Y=29/255.
        assertThat(lowCh.luminance).isLessThan(0.08f)
        assertThat(blueCh.luminance).isGreaterThan(0.75f)
        assertThat(blueCh.blue).isGreaterThan(0.75f)
        assertThat(blueCh.red).isLessThan(0.10f)
        assertThat(blueCh.green).isLessThan(0.10f)
    }

    @Test
    fun sample_yuv420ColorStates_preserveDistinctRgbChannelsAfterPerpBackgroundSubtraction() {
        val region = listOf(BlobRegion(BlobRole.LANE_0, NormalizedPoint(0.5f, 0.5f), radius = 0.08f))
        val sampler = RoiBlobSampler(autoAdaptive = true)
        val bg = Triple(40, 35, 30)

        val redCh = sampler.sample(
            makeYuv420CircleFrame(1_000L, bg, Triple(240, 35, 30)),
            region,
        ).channelFor(BlobRole.LANE_0)
        val yellowCh = sampler.sample(
            makeYuv420CircleFrame(17_666_667L, bg, Triple(240, 240, 30)),
            region,
        ).channelFor(BlobRole.LANE_0)
        val whiteCh = sampler.sample(
            makeYuv420CircleFrame(34_333_333L, bg, Triple(240, 240, 240)),
            region,
        ).channelFor(BlobRole.LANE_0)

        assertThat(redCh.red).isGreaterThan(0.65f)
        assertThat(redCh.green).isLessThan(0.12f)
        assertThat(redCh.blue).isLessThan(0.12f)

        assertThat(yellowCh.red).isGreaterThan(0.65f)
        assertThat(yellowCh.green).isGreaterThan(0.65f)
        assertThat(yellowCh.blue).isLessThan(0.12f)

        assertThat(whiteCh.red).isGreaterThan(0.65f)
        assertThat(whiteCh.green).isGreaterThan(0.65f)
        assertThat(whiteCh.blue).isGreaterThan(0.65f)
    }

    private fun makeYuv420CircleFrame(
        timestampNs: Long,
        bgRgb: Triple<Int, Int, Int>,
        circleRgb: Triple<Int, Int, Int>,
    ): LuminanceFrame {
        val width = 200
        val height = 200
        val cx = 100
        val cy = 100
        val radius = 10
        val rPlane = IntArray(width * height) { bgRgb.first }
        val gPlane = IntArray(width * height) { bgRgb.second }
        val bPlane = IntArray(width * height) { bgRgb.third }
        val r2 = radius * radius
        for (y in (cy - radius).coerceAtLeast(0)..(cy + radius).coerceAtMost(height - 1)) {
            for (x in (cx - radius).coerceAtLeast(0)..(cx + radius).coerceAtMost(width - 1)) {
                val dx = x - cx
                val dy = y - cy
                if (dx * dx + dy * dy <= r2) {
                    val idx = y * width + x
                    rPlane[idx] = circleRgb.first
                    gPlane[idx] = circleRgb.second
                    bPlane[idx] = circleRgb.third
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
            yBytes[i] = ((77 * r + 150 * g + 29 * b + 128) shr 8).coerceIn(0, 255).toByte()
        }
        for (uy in 0 until uvH) {
            for (ux in 0 until uvW) {
                val px = (uy * 2) * width + (ux * 2)
                val r = (rPlane[px] + rPlane[px + 1] + rPlane[px + width] + rPlane[px + width + 1]) / 4
                val g = (gPlane[px] + gPlane[px + 1] + gPlane[px + width] + gPlane[px + width + 1]) / 4
                val b = (bPlane[px] + bPlane[px + 1] + bPlane[px + width] + bPlane[px + width + 1]) / 4
                val uvIdx = uy * uvW + ux
                uBytes[uvIdx] = (((-43 * r - 85 * g + 128 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
                vBytes[uvIdx] = (((128 * r - 107 * g - 21 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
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

    private fun paintCircle(
        buffer: ByteArray,
        width: Int,
        height: Int,
        cx: Int,
        cy: Int,
        radius: Int,
        value: Int,
    ) {
        val r2 = radius * radius
        for (y in (cy - radius).coerceAtLeast(0)..(cy + radius).coerceAtMost(height - 1)) {
            for (x in (cx - radius).coerceAtLeast(0)..(cx + radius).coerceAtMost(width - 1)) {
                val dx = x - cx
                val dy = y - cy
                if (dx * dx + dy * dy <= r2) {
                    buffer[y * width + x] = value.toByte()
                }
            }
        }
    }
}
