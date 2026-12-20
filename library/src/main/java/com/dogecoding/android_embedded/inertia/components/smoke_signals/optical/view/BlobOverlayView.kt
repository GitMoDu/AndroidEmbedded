package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import androidx.annotation.ColorInt
import com.dogecoding.android_embedded.inertia.components.smoke_signals.ReceiverStatus
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.OpticalProfile
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BitOrderMode
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobRegion
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.DetectedBitDirection
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.FrameBlobSnapshot
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.StripCutoutQuad
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.TrackingStatus
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Custom View drawing the QR-scanner-style viewfinder brackets (when searching), the live
 * rotated strip cutout ROI quad (when locked by `OpticalStripTracker`), and the optical
 * lane sampling reticles directly on Canvas over the CameraX viewfinder.
 */
class BlobOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    data class Palette(
        @param:ColorInt val armedColor: Int = DEFAULT_ARMED_COLOR,
        @param:ColorInt val receivingColor: Int = DEFAULT_RECEIVING_COLOR,
        @param:ColorInt val activeColor: Int = DEFAULT_ACTIVE_COLOR,
        @param:ColorInt val errorColor: Int = DEFAULT_ERROR_COLOR,
        @param:ColorInt val mutedColor: Int = DEFAULT_MUTED_COLOR,
        @param:ColorInt val idleColor: Int = DEFAULT_IDLE_COLOR,
    )

    private val density = resources.displayMetrics.density
    private var palette = Palette()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val bracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 3.5f * density
    }
    private val cutoutStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 2.5f * density
    }
    private val cutoutFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val cutoutPath = Path()
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 11f * resources.displayMetrics.scaledDensity
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val trackTagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        textSize = 10f * resources.displayMetrics.scaledDensity
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        setShadowLayer(2f * density, 0f, 1f, Color.BLACK)
    }
    private val debugTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 9.5f * resources.displayMetrics.scaledDensity
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        setShadowLayer(2f * density, 0f, 1f, Color.BLACK)
    }

    private var regions: List<BlobRegion> = emptyList()
    private var snapshot: FrameBlobSnapshot? = null
    private var status: ReceiverStatus = ReceiverStatus.ARMED
    private var bitOrderMode: BitOrderMode = BitOrderMode.AUTO
    private var activeDirection: DetectedBitDirection? = null
    private var cutoutQuad: StripCutoutQuad? = null
    private var trackingStatus: TrackingStatus = TrackingStatus.SEARCHING
    private var activeProfile: OpticalProfile? = null
    private var debugMode: Boolean = false

    fun setPalette(newPalette: Palette) {
        palette = newPalette
        invalidate()
    }

    fun updateState(
        newRegions: List<BlobRegion>,
        newSnapshot: FrameBlobSnapshot?,
        newStatus: ReceiverStatus = ReceiverStatus.ARMED,
        newBitOrderMode: BitOrderMode = BitOrderMode.AUTO,
        newActiveDirection: DetectedBitDirection? = null,
        newCutoutQuad: StripCutoutQuad? = null,
        newTrackingStatus: TrackingStatus = TrackingStatus.SEARCHING,
        newActiveProfile: OpticalProfile? = null,
        newDebugMode: Boolean = false,
    ) {
        regions = newRegions
        snapshot = newSnapshot
        status = newStatus
        bitOrderMode = newBitOrderMode
        activeDirection = newActiveDirection
        cutoutQuad = newCutoutQuad
        trackingStatus = newTrackingStatus
        activeProfile = newActiveProfile
        debugMode = newDebugMode
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (regions.isEmpty() || width == 0 || height == 0) return

        val w = width.toFloat()
        val h = height.toFloat()
        val minDim = min(w, h)
        val denseLanes = regions.size > 8
        val veryDenseLanes = regions.size > 16
        val baseStroke = if (veryDenseLanes) 1.25f * density else 2f * density
        val minRadius = when {
            veryDenseLanes -> 2.5f * density
            denseLanes -> 4f * density
            cutoutQuad != null -> 7f * density
            else -> 11f * density
        }
        val dotRadius = if (veryDenseLanes) 1f * density else 2f * density
        val labelOffset = 5f * density

        val quad = cutoutQuad
        if (quad != null && trackingStatus == TrackingStatus.LOCKED) {
            drawTrackedCutoutQuad(canvas, quad, w, h)
        } else {
            var minX = Float.MAX_VALUE
            var maxX = Float.MIN_VALUE
            var minY = Float.MAX_VALUE
            var maxY = Float.MIN_VALUE
            var maxBlobRadius = minRadius

            for (region in regions) {
                val cx = region.center.x * w
                val cy = region.center.y * h
                val r = (region.radius * minDim).coerceAtLeast(minRadius)
                minX = min(minX, cx - r)
                maxX = max(maxX, cx + r)
                minY = min(minY, cy - r)
                maxY = max(maxY, cy + r)
                maxBlobRadius = max(maxBlobRadius, r)
            }

            val padX = 16f * density
            val padY = max(28f * density, maxBlobRadius * 1.4f)
            val left = (minX - padX).coerceAtLeast(12f * density)
            val right = (maxX + padX).coerceAtMost(w - 12f * density)
            val top = (minY - padY).coerceAtLeast(12f * density)
            val bottom = (maxY + padY).coerceAtMost(h - 12f * density)

            drawCornerBrackets(canvas, left, top, right, bottom)
        }

        val effectiveDir = activeDirection ?: when (bitOrderMode) {
            BitOrderMode.FORWARD -> DetectedBitDirection.FORWARD
            BitOrderMode.REVERSED -> DetectedBitDirection.REVERSED
            BitOrderMode.AUTO -> null
        }

        val lastSlot = regions.lastIndex
        val logicalLaneCount = ((regions.maxOfOrNull { it.laneIndex } ?: lastSlot) + 1).coerceAtLeast(1)
        val isGrouped = logicalLaneCount < regions.size
        if (isGrouped) {
            val laneLabelStride = when {
                logicalLaneCount > 32 -> 8
                logicalLaneCount > 16 -> 4
                logicalLaneCount > 8 -> 2
                else -> 1
            }
            for (laneIdx in 0 until logicalLaneCount) {
                var sumX = 0f
                var sumY = 0f
                var sumR = 0f
                var sumLum = 0f
                var highCount = 0
                var count = 0
                var firstX = 0f
                var firstY = 0f
                var lastX = 0f
                var lastY = 0f

                for (slotIndex in regions.indices) {
                    val region = regions[slotIndex]
                    if (region.laneIndex != laneIdx) continue
                    val sx = region.center.x * w
                    val sy = region.center.y * h
                    val sr = (region.radius * minDim).coerceAtLeast(minRadius)
                    if (count == 0) {
                        firstX = sx
                        firstY = sy
                    }
                    lastX = sx
                    lastY = sy
                    sumX += sx
                    sumY += sy
                    sumR += sr
                    val sample = snapshot?.channels?.getOrNull(slotIndex)
                    if (sample?.isHigh == true) highCount++
                    sumLum += sample?.luminance ?: 0f
                    count++
                }
                if (count == 0) continue

                val cx = sumX / count
                val cy = sumY / count
                val meanSlotR = sumR / count
                val spanPx = hypot((lastX - firstX).toDouble(), (lastY - firstY).toDouble()).toFloat()
                val radius = if (logicalLaneCount == 1) {
                    max(meanSlotR, 14f * density).coerceAtMost(minDim * 0.08f)
                } else {
                    max(meanSlotR, spanPx * 0.5f + meanSlotR * 0.35f).coerceAtMost(minDim * 0.095f)
                }
                val luminance = sumLum / count
                val isHigh = highCount * 2 >= count

                val label = when {
                    logicalLaneCount == 1 -> if (activeProfile?.isRgb == true) "RGB" else "1L"
                    effectiveDir == DetectedBitDirection.REVERSED -> "L${(logicalLaneCount - 1) - laneIdx}"
                    else -> "L$laneIdx"
                }

                val accent = if (isHigh) palette.activeColor else palette.idleColor
                val alpha = if (isHigh) {
                    95
                } else {
                    (luminance * 52f).toInt().coerceIn(0, 95)
                }
                fillPaint.color = Color.argb(alpha, Color.red(accent), Color.green(accent), Color.blue(accent))
                canvas.drawCircle(cx, cy, radius, fillPaint)

                ringPaint.color = accent
                ringPaint.strokeWidth = baseStroke
                canvas.drawCircle(cx, cy, radius, ringPaint)

                dotPaint.color = accent
                canvas.drawCircle(cx, cy, dotRadius, dotPaint)

                val drawLabel = laneIdx == 0 || laneIdx == logicalLaneCount - 1 || (laneIdx % laneLabelStride == 0)
                if (drawLabel) {
                    labelPaint.color = accent
                    val textY = (cy - radius - labelOffset).coerceAtLeast(labelPaint.textSize)
                    canvas.drawText(label, cx, textY, labelPaint)
                }

                if (debugMode && drawLabel) {
                    val lum255 = (luminance * 255f).toInt().coerceIn(0, 255)
                    debugTextPaint.color = if (isHigh) palette.activeColor else Color.WHITE
                    val dbgY = (cy + radius + debugTextPaint.textSize + 2f * density).coerceAtMost(h - 4f)
                    canvas.drawText("$lum255", cx, dbgY, debugTextPaint)
                }
            }

            if (debugMode) {
                for (slotIndex in regions.indices) {
                    val region = regions[slotIndex]
                    val sx = region.center.x * w
                    val sy = region.center.y * h
                    val isHigh = snapshot?.channels?.getOrNull(slotIndex)?.isHigh == true
                    dotPaint.color = if (isHigh) palette.activeColor else palette.idleColor
                    canvas.drawCircle(sx, sy, 2f * density, dotPaint)
                }
            }
        } else {
            val labelStride = when {
                regions.size > 32 -> 8
                regions.size > 16 -> 4
                regions.size > 8 -> 2
                else -> 1
            }
            regions.forEachIndexed { slotIndex, region ->
                val sample = snapshot?.channels?.getOrNull(slotIndex)
                val isHigh = sample?.isHigh == true
                val luminance = sample?.luminance ?: 0f

                val cx = region.center.x * w
                val cy = region.center.y * h
                val radius = (region.radius * minDim).coerceAtLeast(minRadius)

                val logicalIdx = region.laneIndex.coerceIn(0, logicalLaneCount - 1)
                val label = when {
                    logicalLaneCount == 1 -> if (activeProfile?.isRgb == true) "RGB" else "1L"
                    effectiveDir == DetectedBitDirection.FORWARD -> "L$logicalIdx"
                    effectiveDir == DetectedBitDirection.REVERSED -> "L${(logicalLaneCount - 1) - logicalIdx}"
                    else -> "$slotIndex"
                }

                val accent = if (isHigh) palette.activeColor else palette.idleColor

                val alpha = if (isHigh) {
                    95
                } else {
                    (luminance * 52f).toInt().coerceIn(0, 95)
                }
                fillPaint.color = Color.argb(alpha, Color.red(accent), Color.green(accent), Color.blue(accent))
                canvas.drawCircle(cx, cy, radius, fillPaint)

                ringPaint.color = accent
                ringPaint.strokeWidth = baseStroke
                canvas.drawCircle(cx, cy, radius, ringPaint)

                dotPaint.color = accent
                canvas.drawCircle(cx, cy, dotRadius, dotPaint)

                val drawLabel = activeProfile != null &&
                    (slotIndex == 0 || slotIndex == lastSlot || (slotIndex % labelStride == 0))
                if (drawLabel) {
                    labelPaint.color = accent
                    val textY = (cy - radius - labelOffset).coerceAtLeast(labelPaint.textSize)
                    canvas.drawText(label, cx, textY, labelPaint)
                }

                val drawDebug = debugMode &&
                    (slotIndex == 0 || slotIndex == lastSlot || (slotIndex % labelStride == 0))
                if (drawDebug) {
                    debugTextPaint.color = if (isHigh) palette.activeColor else Color.WHITE
                    val dbgY = (cy + radius + debugTextPaint.textSize + 2f * density).coerceAtMost(h - 4f)
                    val dbgText = if (activeProfile?.isRgb == true && regions.size <= 4 && sample != null) {
                        val r = (sample.red * 255f).toInt().coerceIn(0, 255)
                        val g = (sample.green * 255f).toInt().coerceIn(0, 255)
                        val b = (sample.blue * 255f).toInt().coerceIn(0, 255)
                        "$r,$g,$b"
                    } else {
                        "${(luminance * 255f).toInt().coerceIn(0, 255)}"
                    }
                    canvas.drawText(dbgText, cx, dbgY, debugTextPaint)
                }
            }
        }
    }

    private fun drawTrackedCutoutQuad(
        canvas: Canvas,
        quad: StripCutoutQuad,
        w: Float,
        h: Float,
    ) {
        val color = when (status) {
            ReceiverStatus.CAPTURED -> palette.activeColor
            ReceiverStatus.SIGNAL_DETECTED, ReceiverStatus.RECEIVING -> palette.receivingColor
            ReceiverStatus.ERROR -> palette.errorColor
            else -> palette.activeColor
        }

        val x0 = quad.p0.x * w
        val y0 = quad.p0.y * h
        val x1 = quad.p1.x * w
        val y1 = quad.p1.y * h
        val x2 = quad.p2.x * w
        val y2 = quad.p2.y * h
        val x3 = quad.p3.x * w
        val y3 = quad.p3.y * h

        cutoutPath.reset()
        cutoutPath.moveTo(x0, y0)
        cutoutPath.lineTo(x1, y1)
        cutoutPath.lineTo(x2, y2)
        cutoutPath.lineTo(x3, y3)
        cutoutPath.close()

        cutoutFillPaint.color = Color.argb(24, Color.red(color), Color.green(color), Color.blue(color))
        canvas.drawPath(cutoutPath, cutoutFillPaint)

        cutoutStrokePaint.color = color
        canvas.drawPath(cutoutPath, cutoutStrokePaint)

        val tagX = min(min(x0, x1), min(x2, x3)).coerceIn(12f * density, w - 120f * density)
        val tagY = (min(min(y0, y1), min(y2, y3)) - 6f * density).coerceAtLeast(trackTagPaint.textSize + 4f)
        trackTagPaint.color = color
        val profile = activeProfile
        val tag = if (profile != null) {
            String.format(Locale.US, "%s LOCK %.0f°", profile.label.uppercase(Locale.US), quad.angleDegrees)
        } else {
            String.format(Locale.US, "SCANNING %.0f°", quad.angleDegrees)
        }
        canvas.drawText(tag, tagX, tagY, trackTagPaint)
    }

    private fun drawCornerBrackets(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
    ) {
        val frameColor = when (status) {
            ReceiverStatus.ARMED -> palette.armedColor
            ReceiverStatus.SIGNAL_DETECTED, ReceiverStatus.RECEIVING -> palette.receivingColor
            ReceiverStatus.CAPTURED -> palette.activeColor
            ReceiverStatus.ERROR -> palette.errorColor
            ReceiverStatus.DISARMED -> palette.mutedColor
        }
        bracketPaint.color = frameColor
        val arm = min(28f * density, min(right - left, bottom - top) * 0.35f)

        canvas.drawLine(left, top + arm, left, top, bracketPaint)
        canvas.drawLine(left, top, left + arm, top, bracketPaint)

        canvas.drawLine(right - arm, top, right, top, bracketPaint)
        canvas.drawLine(right, top, right, top + arm, bracketPaint)

        canvas.drawLine(left, bottom - arm, left, bottom, bracketPaint)
        canvas.drawLine(left, bottom, left + arm, bottom, bracketPaint)

        canvas.drawLine(right - arm, bottom, right, bottom, bracketPaint)
        canvas.drawLine(right, bottom, right, bottom - arm, bracketPaint)
    }

    companion object {
        const val DEFAULT_ARMED_COLOR: Int = 0xFF29B6F6.toInt()
        const val DEFAULT_RECEIVING_COLOR: Int = 0xFFFFB300.toInt()
        const val DEFAULT_ACTIVE_COLOR: Int = 0xFF00E676.toInt()
        const val DEFAULT_ERROR_COLOR: Int = 0xFFFF5252.toInt()
        const val DEFAULT_MUTED_COLOR: Int = 0xFF748496.toInt()
        val DEFAULT_IDLE_COLOR: Int = Color.argb(178, 255, 255, 255)
    }
}
