package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision

/**
 * Result of attempting to locate and track the optical light blobs on a 1D LED strip within a
 * camera frame.
 */
sealed interface BlobDetectionResult {
    data object NotDetected : BlobDetectionResult

    /**
     * Locked onto a 1D LED strip with perspective-corrected slot centers and a tight
     * rotated cutout quad.
     *
     * @property regions The tracked blob regions in viewport-normalized coordinates.
     * @property cutoutQuad Rotated cutout bounding quad around the strip in viewport coordinates.
     * @property axisDirX Unit vector X along the strip in upright image space.
     * @property axisDirY Unit vector Y along the strip in upright image space.
     * @property pitchUprightPx Estimated LED-to-LED pitch in upright image pixels.
     * @property perspectiveC 1D projective foreshortening parameter (`0f` = uniform spacing).
     * @property litSlotCount Number of LEDs that contributed visual re-anchor centroids this frame.
     */
    data class Locked(
        val regions: List<BlobRegion>,
        val cutoutQuad: StripCutoutQuad,
        val axisDirX: Float,
        val axisDirY: Float,
        val pitchUprightPx: Float,
        val perspectiveC: Float,
        val litSlotCount: Int,
        val slotOffBaselines: List<Float>? = null,
        val interSlotValleyRatio: Float = 0f,
    ) : BlobDetectionResult
}

/**
 * Extension point for automatic 1D strip discovery & frame-to-frame handheld tracking.
 */
interface BlobDetector {
    fun detect(frame: LuminanceFrame): BlobDetectionResult
    fun setExpectedLaneCount(laneCount: Int?) = Unit

    /**
     * Optional user-selected fixed lane count (`1, 2, 4, 8, 16, 32, 64`), or `null` for automatic
     * strip-count detection. Persists across [reset] and discovery retries until changed.
     */
    fun setManualLaneCount(laneCount: Int?) = Unit

    /**
     * Normalized (`0f..1f`) full-frame discovery brightness derived from actively modulating
     * lamp pixels anywhere in the viewport, or `null` when no compact modulating source is seen.
     */
    val globalDiscoveryBrightness: Float?
        get() = null

    /**
     * Enables/disables full-frame discovery modulation tracking. Should stay `true` whenever
     * the pipeline is listening for Discovery so discovery is never blind to off-center or
     * unlocked lamps, and `false` during locked payload decode to keep cutout tracking fast.
     */
    fun setDiscoveryListening(active: Boolean) = Unit

    /**
     * Called immediately when Discovery validates a checksum-checked descriptor (`laneCount` in
     * `{1, 2, 4, 8, 16, 32, 64}`). Uses the validated lane count together with the fresh
     * discovery modulation map to build or re-configure the strip lock right away.
     */
    fun onDiscoveryValidated(laneCount: Int, frame: LuminanceFrame): BlobDetectionResult? = null

    fun reset()
}

/**
 * No-op detector used in manual fixed-reticle mode or pure-protocol unit tests.
 */
class StubBlobDetector : BlobDetector {
    override fun detect(frame: LuminanceFrame): BlobDetectionResult = BlobDetectionResult.NotDetected
    override fun reset() = Unit
}
