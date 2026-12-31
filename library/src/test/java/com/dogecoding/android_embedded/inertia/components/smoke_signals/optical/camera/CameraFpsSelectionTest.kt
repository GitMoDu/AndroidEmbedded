package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.camera

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class CameraFpsSelectionTest {

    @Test
    fun prefersFixedAbove60FpsWhenStreamSupportsIt() {
        val ranges = listOf(15 to 30, 30 to 30, 30 to 60, 60 to 60, 90 to 90, 120 to 120, 240 to 240)

        // Default preferredMaxFps = 120 -> picks fixed 120 fps over 60 fps and skips 240 fps
        assertThat(
            CameraCaptureController.chooseBestFpsBounds(
                availableRanges = ranges,
                minTargetFps = 60,
                preferredMaxFps = 120,
                maxStreamFps = 120,
            ),
        ).isEqualTo(120 to 120)

        // Stream capped at 90 fps -> picks fixed 90 fps
        assertThat(
            CameraCaptureController.chooseBestFpsBounds(
                availableRanges = ranges,
                minTargetFps = 60,
                preferredMaxFps = 120,
                maxStreamFps = 90,
            ),
        ).isEqualTo(90 to 90)
    }

    @Test
    fun prefersVariableHighFpsWithLowerAtLeast60WhenNoFixedHighFpsExists() {
        val ranges = listOf(15 to 30, 30 to 30, 60 to 60, 60 to 120)
        assertThat(
            CameraCaptureController.chooseBestFpsBounds(
                availableRanges = ranges,
                minTargetFps = 60,
                preferredMaxFps = 120,
                maxStreamFps = 120,
            ),
        ).isEqualTo(60 to 120)
    }

    @Test
    fun respectsStreamFpsCapAndFallsBackToFixed60Fps() {
        val ranges = listOf(15 to 30, 30 to 30, 60 to 60, 120 to 120)
        // Sensor lists [120, 120], but active YUV/Preview streams only support up to 60 fps
        assertThat(
            CameraCaptureController.chooseBestFpsBounds(
                availableRanges = ranges,
                minTargetFps = 60,
                preferredMaxFps = 120,
                maxStreamFps = 60,
            ),
        ).isEqualTo(60 to 60)
    }

    @Test
    fun fallsBackToVariable60OrHighestAvailableWhenDeviceHasNoFixed60Fps() {
        assertThat(
            CameraCaptureController.chooseBestFpsBounds(
                availableRanges = listOf(15 to 30, 30 to 30, 30 to 60),
                minTargetFps = 60,
                preferredMaxFps = 120,
                maxStreamFps = 60,
            ),
        ).isEqualTo(30 to 60)

        assertThat(
            CameraCaptureController.chooseBestFpsBounds(
                availableRanges = listOf(15 to 30, 30 to 30),
                minTargetFps = 60,
                preferredMaxFps = 120,
                maxStreamFps = 30,
            ),
        ).isEqualTo(30 to 30)
    }

    @Test
    fun rankAnalysisResolutions_prefersCompact16x9Or4x3OverHighRes() {
        val sizes = listOf(
            1920 to 1080,
            1280 to 720,
            640 to 480,
            640 to 360,
            320 to 240,
            176 to 144,
        )
        val ranked = CameraCaptureController.rankAnalysisResolutions(sizes)
        // 640x360 (16:9, exact 360p short side) wins first; 640x480 and 320x240 follow before 720p/1080p.
        assertThat(ranked.first()).isEqualTo(640 to 360)
        assertThat(ranked.indexOf(640 to 480)).isLessThan(ranked.indexOf(1280 to 720))
        assertThat(ranked.indexOf(320 to 240)).isLessThan(ranked.indexOf(1280 to 720))
        assertThat(ranked.last()).isEqualTo(176 to 144)
    }

    @Test
    fun rankAnalysisResolutions_fallsBackToSmallestAboveFloorWhenNoCompactExists() {
        val sizes = listOf(3840 to 2160, 1920 to 1080, 1280 to 720)
        val ranked = CameraCaptureController.rankAnalysisResolutions(sizes)
        assertThat(ranked).containsExactly(1280 to 720, 1920 to 1080, 3840 to 2160).inOrder()
    }

    @Test
    fun rankPreviewResolutionsForAspect_matches16x9AnalysisOver4x3Default() {
        val previewSizes = listOf(
            1440 to 1080, // 4:3 (CameraX default that mismatched 640x360 analysis!)
            960 to 720,   // 4:3
            1920 to 1080, // 16:9
            1280 to 720,  // 16:9
            640 to 360,   // 16:9
        )
        val ranked16x9 = CameraCaptureController.rankPreviewResolutionsForAspect(
            supportedSizes = previewSizes,
            targetAspectRatio = 640f / 360f,
        )
        assertThat(ranked16x9.first()).isEqualTo(1920 to 1080)
        assertThat(ranked16x9[1]).isEqualTo(1280 to 720)
        assertThat(ranked16x9.indexOf(640 to 360)).isLessThan(ranked16x9.indexOf(1440 to 1080))
    }

    @Test
    fun rankPreviewResolutionsForAspect_matches4x3AnalysisOver16x9() {
        val previewSizes = listOf(
            1920 to 1080, // 16:9
            1440 to 1080, // 4:3
            1280 to 720,  // 16:9
            960 to 720,   // 4:3
        )
        val ranked4x3 = CameraCaptureController.rankPreviewResolutionsForAspect(
            supportedSizes = previewSizes,
            targetAspectRatio = 640f / 480f,
        )
        assertThat(ranked4x3.first()).isEqualTo(1440 to 1080)
        assertThat(ranked4x3[1]).isEqualTo(960 to 720)
    }

    @Test
    fun buildFixedGammaCurvePoints_producesMonotonicUnitEndpointsCappedByMaxPoints() {
        val defaultPts = CameraCaptureController.buildFixedGammaCurvePoints(maxCurvePoints = 64)
        assertThat(defaultPts.size).isEqualTo(17 * 2)
        assertThat(defaultPts.first()).isEqualTo(0f)
        assertThat(defaultPts[1]).isEqualTo(0f)
        assertThat(defaultPts[defaultPts.size - 2]).isEqualTo(1f)
        assertThat(defaultPts.last()).isEqualTo(1f)
        for (i in 2 until defaultPts.size step 2) {
            assertThat(defaultPts[i]).isGreaterThan(defaultPts[i - 2])
            assertThat(defaultPts[i + 1]).isGreaterThan(defaultPts[i - 1])
        }

        val cappedPts = CameraCaptureController.buildFixedGammaCurvePoints(maxCurvePoints = 8)
        assertThat(cappedPts.size).isEqualTo(8 * 2)
        assertThat(cappedPts.first()).isEqualTo(0f)
        assertThat(cappedPts.last()).isEqualTo(1f)

        val minPts = CameraCaptureController.buildFixedGammaCurvePoints(maxCurvePoints = 1)
        assertThat(minPts.size).isEqualTo(2 * 2)
        assertThat(minPts.toList()).containsExactly(0f, 0f, 1f, 1f).inOrder()
    }

    @Test
    fun computeAvailableIntegerZooms_returnsCappedDiscreteIntegerSteps() {
        assertThat(
            CameraCaptureController.computeAvailableIntegerZooms(
                minZoomRatio = 0.6f,
                maxZoomRatio = 10.0f,
                maxCap = 4,
            ),
        ).containsExactly(1, 2, 3, 4).inOrder()

        assertThat(
            CameraCaptureController.computeAvailableIntegerZooms(
                minZoomRatio = 1.0f,
                maxZoomRatio = 2.8f,
                maxCap = 4,
            ),
        ).containsExactly(1, 2).inOrder()

        assertThat(
            CameraCaptureController.computeAvailableIntegerZooms(
                minZoomRatio = 1.0f,
                maxZoomRatio = 1.0f,
                maxCap = 4,
            ),
        ).containsExactly(1)
    }

    @Test
    fun nearestIntegerZoom_snapsFractionalPinchValuesToNearestIntegerScale() {
        val zooms = listOf(1, 2, 3, 4)
        assertThat(CameraCaptureController.nearestIntegerZoom(1.0f, zooms)).isEqualTo(1)
        assertThat(CameraCaptureController.nearestIntegerZoom(1.49f, zooms)).isEqualTo(1)
        assertThat(CameraCaptureController.nearestIntegerZoom(1.51f, zooms)).isEqualTo(2)
        assertThat(CameraCaptureController.nearestIntegerZoom(2.5f, zooms)).isEqualTo(3)
        assertThat(CameraCaptureController.nearestIntegerZoom(5.2f, zooms)).isEqualTo(4)
        assertThat(CameraCaptureController.nearestIntegerZoom(0.5f, zooms)).isEqualTo(1)
    }

    @Test
    fun effectiveFovForZoom_scalesPinholeFovInverselyWithZoomRatio() {
        val baseFov = Math.toRadians(60.0).toFloat()
        assertThat(GyroMotionTracker.effectiveFovForZoom(baseFov, 1f)).isWithin(1e-5f).of(baseFov)
        val expected2x = (2.0 * kotlin.math.atan(kotlin.math.tan(baseFov * 0.5) / 2.0)).toFloat()
        assertThat(GyroMotionTracker.effectiveFovForZoom(baseFov, 2f)).isWithin(1e-5f).of(expected2x)
        assertThat(GyroMotionTracker.effectiveFovForZoom(baseFov, 4f))
            .isLessThan(GyroMotionTracker.effectiveFovForZoom(baseFov, 2f))
    }

    @Test
    fun chooseNextAutoExposureStep_stepsUpForDimDiffuserHoldsForBareLedStepsDownInDaylight() {
        val start = CameraCaptureController.DEFAULT_AUTO_EXPOSURE_STEP_INDEX
        // Dim diffused scene (< 0.22 peak) -> step UP exposure
        assertThat(
            CameraCaptureController.chooseNextAutoExposureStep(
                currentIndex = start,
                framePeakNorm = 0.12f,
                frameMedianNorm = 0.02f,
            ),
        ).isEqualTo(start + 1)

        // Normal bare LED strip in dark room -> hold at default 2.5 ms @ min ISO
        assertThat(
            CameraCaptureController.chooseNextAutoExposureStep(
                currentIndex = start,
                framePeakNorm = 0.90f,
                frameMedianNorm = 0.04f,
            ),
        ).isEqualTo(start)

        // Bright daylight clipping (high peak AND high median) -> step DOWN exposure
        assertThat(
            CameraCaptureController.chooseNextAutoExposureStep(
                currentIndex = start,
                framePeakNorm = 0.98f,
                frameMedianNorm = 0.48f,
            ),
        ).isEqualTo(0)
    }

    @Test
    fun resolveExposureStep_clampsShutterToFrameBudgetAndIsoToHardwareRange() {
        // 120 fps frame budget = 8.33 ms -> step 3 (10 ms) must clamp shutter <= 8.33 ms
        val (expNs120, iso120) = CameraCaptureController.resolveExposureStep(
            stepIndex = 3,
            minIso = 25,
            maxIso = 3200,
            minExpNs = 100_000L,
            maxExpNs = 100_000_000L,
            targetFrameDurationNs = 8_333_333L,
        )
        assertThat(expNs120).isEqualTo(8_333_333L)
        assertThat(iso120).isEqualTo(25)

        // Step 5 (heavy diffuser) at 60 fps -> 10 ms @ ISO 200
        val (expNs60, iso60) = CameraCaptureController.resolveExposureStep(
            stepIndex = 5,
            minIso = 25,
            maxIso = 3200,
            minExpNs = 100_000L,
            maxExpNs = 100_000_000L,
            targetFrameDurationNs = 16_666_667L,
        )
        assertThat(expNs60).isEqualTo(10_000_000L)
        assertThat(iso60).isEqualTo(200)
    }

    @Test
    fun manualExposurePresets_increaseMonotonicallyAndCompensateIsoAt120Fps() {
        var prevEffectiveExposure = 0.0
        for (i in CameraConfig.EXPOSURE_PRESETS.indices) {
            val (expNs, iso) = CameraConfig.resolveManualExposurePreset(
                presetIndex = i,
                minIso = 50,
                maxIso = 6400,
                minExpNs = 100_000L,
                maxExpNs = 100_000_000L,
                targetFrameDurationNs = 8_333_333L, // 120 fps cap
            )
            assertThat(expNs).isAtMost(8_333_333L)
            assertThat(iso).isAtLeast(50)
            assertThat(iso).isAtMost(6400)
            val effective = (expNs / 1_000.0) * iso.toDouble()
            assertThat(effective).isGreaterThan(prevEffectiveExposure)
            prevEffectiveExposure = effective
        }

        // Brightest preset reaches high ISO while preserving 60 fps frame budget
        val (maxExp60, maxIso60) = CameraConfig.resolveManualExposurePreset(
            presetIndex = CameraConfig.EXPOSURE_PRESETS.lastIndex,
            minIso = 50,
            maxIso = 3200,
            minExpNs = 100_000L,
            maxExpNs = 100_000_000L,
            targetFrameDurationNs = 16_666_667L,
        )
        assertThat(maxExp60).isEqualTo(16_000_000L)
        assertThat(maxIso60).isEqualTo(3200)

        // nearestExposurePresetIndex tracks both shutter and boosted ISO
        assertThat(
            CameraConfig.nearestExposurePresetIndex(
                exposureTimeNs = 16_000_000L,
                iso = 1600,
                minIso = 50,
            ),
        ).isEqualTo(CameraConfig.EXPOSURE_PRESETS.lastIndex - 1)
    }

    @Test
    fun supportsFrameRate_distinguishes60FpsFrom30FpsStreamDurations() {
        assertThat(CameraStreamSelector.supportsFrameRate(16_666_667L, 60)).isTrue()
        assertThat(CameraStreamSelector.supportsFrameRate(33_333_333L, 60)).isFalse()
        assertThat(CameraStreamSelector.supportsFrameRate(0L, 60)).isTrue()
        assertThat(CameraStreamSelector.supportsFrameRate(8_333_333L, 120)).isTrue()
        assertThat(CameraStreamSelector.supportsFrameRate(16_666_667L, 120)).isFalse()
    }

    @Test
    fun lowFpsGuard_ignoresWarmupAndTransientDipsButTripsOnSustainedLowFps() {
        val guard = LowFpsGuard(
            minUsableFps = 54f,
            warmupNs = 2_000_000_000L,
            sustainedLowNs = 2_500_000_000L,
        )
        val s = 1_000_000_000L

        // During warmup (0..2s), low FPS must not trip
        assertThat(guard.recordSample(29.5f, 1 * s)).isFalse()
        assertThat(guard.recordSample(29.5f, 2 * s)).isFalse()
        assertThat(guard.recordSample(29.5f, (2.5 * s).toLong())).isFalse()

        // After warmup (t = 3.0s): starts low streak, recovers at t = 4.5s (< 2.5s) -> no trip
        assertThat(guard.recordSample(30.0f, 3 * s)).isFalse()
        assertThat(guard.recordSample(30.0f, (4.5 * s).toLong())).isFalse()
        assertThat(guard.recordSample(60.0f, 5 * s)).isFalse()

        // Sustained low FPS starting at t = 6.0s -> still false at 8.0s, trips at 8.5s
        assertThat(guard.recordSample(30.0f, 6 * s)).isFalse()
        assertThat(guard.recordSample(30.0f, 8 * s)).isFalse()
        assertThat(guard.recordSample(30.0f, (8.5 * s).toLong())).isTrue()
        // Stays tripped until reset
        assertThat(guard.recordSample(120.0f, 9 * s)).isTrue()

        guard.reset()
        assertThat(guard.recordSample(120.0f, 10 * s)).isFalse()
    }

    @Test
    fun lowFpsGuard_tripsOnSustainedFrameDropGapsEvenWhenAverageFpsLooksHigh() {
        val guard = LowFpsGuard(
            minUsableFps = 54f,
            maxUsableFrameDtNs = 28_000_000L,
            warmupNs = 2_000_000_000L,
            sustainedLowNs = 2_500_000_000L,
        )
        val s = 1_000_000_000L

        assertThat(guard.recordSample(60.0f, 1 * s, maxFrameDtNs = 16_700_000L)).isFalse()
        assertThat(guard.recordSample(60.0f, 3 * s, maxFrameDtNs = 16_700_000L)).isFalse()

        // Single transient 33ms hiccup followed by clean 16.7ms window must NOT trip
        assertThat(guard.recordSample(58.0f, 4 * s, maxFrameDtNs = 33_300_000L)).isFalse()
        assertThat(guard.recordSample(60.0f, 5 * s, maxFrameDtNs = 16_700_000L)).isFalse()

        // Persistent 33.3ms frame-drop gaps across 2.5s straight MUST trip
        assertThat(guard.recordSample(58.0f, 6 * s, maxFrameDtNs = 33_300_000L)).isFalse()
        assertThat(guard.recordSample(58.0f, 7 * s, maxFrameDtNs = 33_300_000L)).isFalse()
        assertThat(guard.recordSample(58.0f, 8 * s, maxFrameDtNs = 33_300_000L)).isFalse()
        assertThat(guard.recordSample(58.0f, (8.5 * s).toLong(), maxFrameDtNs = 33_300_000L)).isTrue()
    }

    @Test
    fun lowFpsGuard_resetsWarmupAfterPauseResumeGap() {
        val guard = LowFpsGuard(
            minUsableFps = 54f,
            warmupNs = 2_000_000_000L,
            sustainedLowNs = 2_500_000_000L,
            maxSampleGapNs = 2_000_000_000L,
        )
        val s = 1_000_000_000L

        // Warmed up, single low dip right before app pauses
        assertThat(guard.recordSample(60.0f, 1 * s)).isFalse()
        assertThat(guard.recordSample(60.0f, 3 * s)).isFalse()
        assertThat(guard.recordSample(30.0f, 4 * s)).isFalse()

        // 10s gap (app paused and resumed): warmup restarts, must not immediately trip
        assertThat(guard.recordSample(25.0f, 14 * s)).isFalse()
        assertThat(guard.recordSample(25.0f, 15 * s)).isFalse()
        assertThat(guard.recordSample(60.0f, 16 * s)).isFalse()
    }
}
