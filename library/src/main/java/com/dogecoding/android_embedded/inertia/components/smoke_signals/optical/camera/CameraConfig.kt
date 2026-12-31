package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.camera

import android.util.Range

/**
 * Target camera configuration for 40 Hz (`25,000 µs/cell`) optical capture (minimum 60 fps target
 * = 1.5 frames/cell):
 * - Requests fixed `> 60 fps` (up to [preferredMaxFps], default `120 fps`) when hardware supports
 *   it on both Preview and YUV `ImageAnalysis` streams, falling back cleanly to fixed `[60, 60]`
 *   fps or the highest supported frame rate.
 * - Compact analysis resolution (`640x360` target short side, aspect-agnostic) to keep Y-plane
 *   transfer & processing well under 2 ms.
 * - Dampened manual-sensor capture (`CONTROL_AE_MODE_OFF`, minimum hardware ISO, short 2.5 ms
 *   shutter = 1 full 400 Hz PWM cycle) so even diffused/low-power LEDs stay crisp and unclipped
 *   while room surfaces and angle-shift reflections drop near black.
 * - Automatic full-minimum EV bias fallback when hardware lacks `MANUAL_SENSOR`.
 */
data class CameraConfig(
    val targetFps: Int = DEFAULT_MIN_REQUIRED_FPS,
    val preferredMaxFps: Int = DEFAULT_PREFERRED_MAX_FPS,
    val minRequiredFps: Int = DEFAULT_MIN_REQUIRED_FPS,
    val analysisWidth: Int = 640,
    val analysisHeight: Int = 360,
    val manualExposureEnabled: Boolean = true,
    val manualExposureTimeNs: Long = DEFAULT_MANUAL_EXPOSURE_NS,
    val autoNegativeEvBias: Boolean = true,
    val exposureCompensationIndex: Int = 0,
    val zoomFactor: Int = DEFAULT_ZOOM_FACTOR,
) {
    companion object {
        /**
         * Minimum capture frame rate required to sample the 40 Hz (`25 ms/cell`) SmokeSignals
         * Optical clock reliably (`>= 1.5 frames/cell`). 30 fps capture is rejected.
         */
        const val DEFAULT_MIN_REQUIRED_FPS: Int = 60
        const val MIN_USABLE_MEASURED_FPS: Float = 54f
        const val MAX_USABLE_FRAME_DT_NS: Long = 28_000_000L
        const val DEFAULT_PREFERRED_MAX_FPS: Int = 120
        const val DEFAULT_ZOOM_FACTOR: Int = 1
        const val MAX_INTEGER_ZOOM: Int = 4

        /**
         * Single manual exposure preset combining shutter duration and ISO gain floor/multiplier.
         */
        data class ManualExposurePreset(
            val shutterUs: Long,
            val isoMultiplier: Int = 1,
            val minIsoFloor: Int = 0,
        )

        /**
         * Log-spaced shutter duration presets in microseconds (`0.25 ms .. 16.0 ms`).
         * Retained for backwards compatibility; prefer [EXPOSURE_PRESETS] for full shutter + ISO range.
         */
        val SHUTTER_PRESETS_US: LongArray = longArrayOf(
            250L,
            500L,
            750L,
            1_000L,
            1_500L,
            2_000L,
            2_500L,
            3_000L,
            4_000L,
            5_000L,
            6_000L,
            8_000L,
            10_000L,
            12_000L,
            16_000L,
        )
        const val DEFAULT_SHUTTER_PRESET_INDEX: Int = 6 // 2.5 ms
        const val DEFAULT_MANUAL_EXPOSURE_NS: Long = 2_500_000L

        /**
         * Wide-range (~13-stop) manual exposure ladder for the scanner slider:
         * - Left end (`0..10`): short-to-full-frame shutter (`0.25 ms .. 16 ms`) at minimum ISO for
         *   bright rear flashes and bare high-intensity LEDs.
         * - Right end (`11..16`): full frame-budget shutter with progressive ISO boost (`2×..64×`,
         *   up to ISO 3200) so dimmer phone OLED screens and heavy diffusers lock cleanly without
         *   dropping frame rate.
         */
        val EXPOSURE_PRESETS: List<ManualExposurePreset> = listOf(
            ManualExposurePreset(shutterUs = 250L),
            ManualExposurePreset(shutterUs = 500L),
            ManualExposurePreset(shutterUs = 750L),
            ManualExposurePreset(shutterUs = 1_000L),
            ManualExposurePreset(shutterUs = 1_500L),
            ManualExposurePreset(shutterUs = 2_500L),
            ManualExposurePreset(shutterUs = 4_000L),
            ManualExposurePreset(shutterUs = 6_000L),
            ManualExposurePreset(shutterUs = 8_000L),
            ManualExposurePreset(shutterUs = 12_000L),
            ManualExposurePreset(shutterUs = 16_000L),
            ManualExposurePreset(shutterUs = 16_000L, isoMultiplier = 2, minIsoFloor = 100),
            ManualExposurePreset(shutterUs = 16_000L, isoMultiplier = 4, minIsoFloor = 200),
            ManualExposurePreset(shutterUs = 16_000L, isoMultiplier = 8, minIsoFloor = 400),
            ManualExposurePreset(shutterUs = 16_000L, isoMultiplier = 16, minIsoFloor = 800),
            ManualExposurePreset(shutterUs = 16_000L, isoMultiplier = 32, minIsoFloor = 1600),
            ManualExposurePreset(shutterUs = 16_000L, isoMultiplier = 64, minIsoFloor = 3200),
        )
        const val DEFAULT_EXPOSURE_PRESET_INDEX: Int = 5 // 2.5 ms @ min ISO

        /**
         * Resolves [EXPOSURE_PRESETS] entry [presetIndex] against hardware shutter/ISO limits and
         * the active [targetFrameDurationNs] budget. When high-FPS capture (e.g. 120 fps = 8.33 ms)
         * caps the shutter shorter than the preset's nominal duration, ISO is proportionally
         * compensated so every slider step remains monotonically brighter without dropping FPS.
         */
        fun resolveManualExposurePreset(
            presetIndex: Int,
            minIso: Int,
            maxIso: Int,
            minExpNs: Long,
            maxExpNs: Long,
            targetFrameDurationNs: Long,
        ): Pair<Long, Int> {
            val preset = EXPOSURE_PRESETS[presetIndex.coerceIn(EXPOSURE_PRESETS.indices)]
            val safeMinIso = minIso.coerceAtLeast(1)
            val safeMaxIso = maxOf(safeMinIso, maxIso)
            val maxSafeShutterNs = minOf(maxExpNs, targetFrameDurationNs)
            val requestedExpNs = preset.shutterUs * 1_000L
            val expNs = requestedExpNs.coerceIn(
                minExpNs,
                maxOf(minExpNs, maxSafeShutterNs),
            )
            val nominalIso = maxOf(safeMinIso * preset.isoMultiplier, preset.minIsoFloor)
            val compensatedIso = if (expNs in 1L until requestedExpNs) {
                kotlin.math.ceil(nominalIso.toDouble() * (requestedExpNs.toDouble() / expNs.toDouble()))
                    .toLong()
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt()
            } else {
                nominalIso
            }
            val iso = compensatedIso.coerceIn(safeMinIso, safeMaxIso)
            return expNs to iso
        }

        fun nearestExposurePresetIndex(
            exposureTimeNs: Long,
            iso: Int,
            minIso: Int,
        ): Int {
            val safeMinIso = minIso.coerceAtLeast(1)
            val actualIso = iso.coerceAtLeast(safeMinIso).toDouble()
            val actualExpUs = (exposureTimeNs / 1_000.0).coerceAtLeast(1.0)
            val actualLogEv = kotlin.math.ln(actualExpUs * actualIso)

            var bestIdx = DEFAULT_EXPOSURE_PRESET_INDEX
            var bestDist = Double.POSITIVE_INFINITY
            for (i in EXPOSURE_PRESETS.indices) {
                val p = EXPOSURE_PRESETS[i]
                val nominalIso = maxOf(safeMinIso * p.isoMultiplier, p.minIsoFloor).toDouble()
                val presetLogEv = kotlin.math.ln(p.shutterUs.toDouble() * nominalIso)
                val dist = kotlin.math.abs(presetLogEv - actualLogEv)
                if (dist < bestDist) {
                    bestDist = dist
                    bestIdx = i
                }
            }
            return bestIdx
        }

        fun nearestShutterPresetIndex(exposureTimeNs: Long): Int {
            val targetUs = exposureTimeNs / 1_000L
            var bestIdx = DEFAULT_SHUTTER_PRESET_INDEX
            var bestDist = Long.MAX_VALUE
            for (i in SHUTTER_PRESETS_US.indices) {
                val dist = kotlin.math.abs(SHUTTER_PRESETS_US[i] - targetUs)
                if (dist < bestDist) {
                    bestDist = dist
                    bestIdx = i
                }
            }
            return bestIdx
        }
    }
}

/**
 * Live telemetry reported by the active CameraX pipeline.
 */
data class CameraTelemetry(
    val isBound: Boolean = false,
    val measuredFps: Float = 0f,
    val appliedFpsRange: Range<Int>? = null,
    val supports60Fps: Boolean = false,
    val supportsHighFps: Boolean = false,
    val unsupportedFps: Boolean = false,
    val maxSupportedFps: Int = 0,
    val supportsManualExposure: Boolean = false,
    val manualExposureActive: Boolean = false,
    val autoExposureRangingActive: Boolean = false,
    val currentExposureTimeNs: Long = 0L,
    val exposureTimeRangeNs: Range<Long> = Range(0L, 0L),
    val currentIso: Int = 0,
    val isoRange: Range<Int> = Range(0, 0),
    val exposureCompensationRange: Range<Int> = Range(0, 0),
    val currentExposureCompensationIndex: Int = 0,
    val exposureLocked: Boolean = false,
    val zoomFactor: Int = CameraConfig.DEFAULT_ZOOM_FACTOR,
    val availableZoomFactors: List<Int> = listOf(CameraConfig.DEFAULT_ZOOM_FACTOR),
    val confirmedZoomRatio: Float = 1f,
    val gyroActive: Boolean = false,
    val analysisResolution: String = "",
    val errorMessage: String? = null,
)
