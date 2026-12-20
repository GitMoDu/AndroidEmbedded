package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.camera

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.LuminanceFrame

/**
 * High-throughput CameraX [ImageAnalysis.Analyzer] that extracts Y (luminance) and U/V (chroma)
 * planes from `YUV_420_888` frames into reused byte buffers, measures achieved FPS, attaches the
 * active `PreviewView` viewport dimensions & gyroscope motion delta, and dispatches frames
 * to [onLuminanceFrame].
 *
 * Designed for a single-threaded executor at 60 fps (16.6 ms budget per frame).
 */
class OpticalFrameAnalyzer(
    private val onLuminanceFrame: (LuminanceFrame) -> Unit,
    private val onFrameMetrics: (fps: Float, width: Int, height: Int) -> Unit,
    private val viewportSizeProvider: () -> Pair<Int, Int> = { 0 to 0 },
    private val gyroDeltaProvider: (rotationDegrees: Int) -> GyroMotionTracker.FrameMotionDelta = {
        GyroMotionTracker.FrameMotionDelta()
    },
) : ImageAnalysis.Analyzer {

    private var reusableYBuffer = ByteArray(0)
    private var reusableUBuffer = ByteArray(0)
    private var reusableVBuffer = ByteArray(0)
    private var windowStartNs = 0L
    private var framesInWindow = 0

    override fun analyze(imageProxy: ImageProxy) {
        val timestampNs: Long
        val width: Int
        val height: Int
        val rotationDegrees: Int
        val rowStride: Int
        val pixelStride: Int
        var hasChroma = false
        var uvRowStride = 0
        var uvPixelStride = 0
        try {
            timestampNs = imageProxy.imageInfo.timestamp
            width = imageProxy.width
            height = imageProxy.height
            rotationDegrees = imageProxy.imageInfo.rotationDegrees

            val planes = imageProxy.planes
            val yPlane = planes[0]
            rowStride = yPlane.rowStride
            pixelStride = yPlane.pixelStride
            val yBuf = yPlane.buffer
            val yRemaining = yBuf.remaining()
            if (reusableYBuffer.size < yRemaining) {
                reusableYBuffer = ByteArray(yRemaining)
            }
            yBuf.get(reusableYBuffer, 0, yRemaining)

            if (planes.size >= 3) {
                val uPlane = planes[1]
                val vPlane = planes[2]
                if (uPlane.rowStride == vPlane.rowStride && uPlane.pixelStride == vPlane.pixelStride) {
                    uvRowStride = uPlane.rowStride
                    uvPixelStride = uPlane.pixelStride
                    val uBuf = uPlane.buffer
                    val uRemaining = uBuf.remaining()
                    if (reusableUBuffer.size < uRemaining) {
                        reusableUBuffer = ByteArray(uRemaining)
                    }
                    uBuf.get(reusableUBuffer, 0, uRemaining)

                    val vBuf = vPlane.buffer
                    val vRemaining = vBuf.remaining()
                    if (reusableVBuffer.size < vRemaining) {
                        reusableVBuffer = ByteArray(vRemaining)
                    }
                    vBuf.get(reusableVBuffer, 0, vRemaining)
                    hasChroma = uvRowStride > 0 && uvPixelStride > 0
                }
            }
        } finally {
            // Release the Camera2 ImageReader buffer immediately after copying planes so
            // 60 fps hardware delivery is never stalled while tracking/decoding runs.
            imageProxy.close()
        }

        val (viewW, viewH) = viewportSizeProvider()
        val gyro = gyroDeltaProvider(rotationDegrees)

        val frame = LuminanceFrame(
            width = width,
            height = height,
            rowStride = rowStride,
            pixelStride = pixelStride,
            rotationDegrees = rotationDegrees,
            timestampNs = timestampNs,
            yPlane = reusableYBuffer,
            viewportWidth = viewW,
            viewportHeight = viewH,
            gyroShiftNormX = gyro.shiftNormX,
            gyroShiftNormY = gyro.shiftNormY,
            gyroDeltaRollRad = gyro.deltaRollRad,
            uPlane = if (hasChroma) reusableUBuffer else null,
            vPlane = if (hasChroma) reusableVBuffer else null,
            uvRowStride = if (hasChroma) uvRowStride else 0,
            uvPixelStride = if (hasChroma) uvPixelStride else 0,
        )

        onLuminanceFrame(frame)
        updateFpsCounter(timestampNs, width, height)
    }

    private fun updateFpsCounter(timestampNs: Long, width: Int, height: Int) {
        if (windowStartNs == 0L) {
            windowStartNs = timestampNs
            framesInWindow = 0
            return
        }

        framesInWindow++
        val elapsedNs = timestampNs - windowStartNs
        if (elapsedNs >= FPS_REPORT_INTERVAL_NS) {
            val fps = framesInWindow * 1_000_000_000f / elapsedNs.toFloat()
            onFrameMetrics(fps, width, height)
            windowStartNs = timestampNs
            framesInWindow = 0
        }
    }

    companion object {
        private const val FPS_REPORT_INTERVAL_NS = 500_000_000L // Update telemetry twice per second
    }
}
