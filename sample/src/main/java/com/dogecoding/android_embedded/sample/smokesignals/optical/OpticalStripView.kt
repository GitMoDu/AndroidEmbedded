package com.dogecoding.android_embedded.sample.smokesignals.optical

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * High-contrast black-surround LED strip renderer for SmokeSignals Optical v1 transmission.
 *
 * Renders `regionCount` evenly spaced horizontal tiles (1..64) using pure 3-bit RGB colors
 * (`maskToColorInt`) so a second phone running [SampleOpticalScannerFragment] locks cleanly onto
 * the strip axis and color primaries.
 */
class OpticalStripView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var regionCount: Int = 4
    private var regionMasks: IntArray = IntArray(4)
    private var showIdleGuides: Boolean = true

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(90, 90, 110, 130)
        strokeWidth = 2f
    }
    private val tileRect = RectF()

    fun setStripConfiguration(regions: Int, showIdleGuides: Boolean = true) {
        this.regionCount = regions.coerceIn(1, 64)
        this.showIdleGuides = showIdleGuides
        if (regionMasks.size != this.regionCount) {
            regionMasks = IntArray(this.regionCount)
        }
        invalidate()
    }

    fun setRegionMasks(masks: IntArray, showIdleGuides: Boolean = false) {
        this.showIdleGuides = showIdleGuides
        if (masks.size != regionCount) {
            regionCount = masks.size.coerceIn(1, 64)
        }
        regionMasks = masks
        invalidate()
    }

    fun clearStrip(showIdleGuides: Boolean = true) {
        this.showIdleGuides = showIdleGuides
        regionMasks = IntArray(regionCount)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || regionCount <= 0) return

        // Generous black border around the strip helps the optical tracker isolate the strip ROI.
        // In tall portrait fullscreen containers, orient multi-lane strips along the longer axis
        // so high-lane strips (16/32/64) keep generous pixel pitch and a clean elongated aspect ratio.
        val density = resources.displayMetrics.density
        if (regionCount == 1) {
            val maxSingleSize = 180f * density
            val size = minOf(w * 0.44f, h * 0.65f, maxSingleSize).coerceAtLeast(24f)
            val left = (w - size) / 2f
            val top = (h - size) / 2f
            tileRect.set(left, top, left + size, top + size)
            val cornerRadius = (size * 0.12f).coerceAtMost(14f * density)
            drawTile(canvas, tileRect, if (regionMasks.isNotEmpty()) regionMasks[0] else 0, cornerRadius)
            return
        }

        val vertical = h > w * 1.25f
        val longDim = if (vertical) h else w
        val shortDim = if (vertical) w else h

        val padLong = (longDim * 0.07f).coerceAtLeast(16f * density)
        val usableLong = (longDim - padLong * 2f).coerceAtLeast(regionCount.toFloat())
        val gap = when {
            regionCount <= 4 -> (usableLong * 0.03f).coerceIn(5f * density, 22f * density)
            regionCount <= 16 -> (usableLong * 0.014f).coerceIn(2.5f * density, 10f * density)
            else -> (usableLong * 0.004f).coerceIn(1.5f * density, 4f * density)
        }
        val tileLong = ((usableLong - gap * (regionCount - 1)) / regionCount).coerceAtLeast(1f)

        val maxCrossFromShort = shortDim * if (shortDim < 220f * density) 0.56f else 0.32f
        val maxCrossFromStrip = usableLong * if (regionCount <= 8) 0.24f else 0.14f
        val tileCross = minOf(maxCrossFromShort, maxCrossFromStrip).coerceAtLeast(20f * density)
        val crossStart = (shortDim - tileCross) / 2f
        val crossEnd = crossStart + tileCross
        val cornerRadius = if (regionCount <= 16) (tileLong * 0.12f).coerceAtMost(10f * density) else 0f

        for (i in 0 until regionCount) {
            val alongStart = padLong + i * (tileLong + gap)
            val alongEnd = alongStart + tileLong
            if (vertical) {
                tileRect.set(crossStart, alongStart, crossEnd, alongEnd)
            } else {
                tileRect.set(alongStart, crossStart, alongEnd, crossEnd)
            }

            val mask = if (i < regionMasks.size) regionMasks[i] else 0
            drawTile(canvas, tileRect, mask, cornerRadius)
        }
    }

    private fun drawTile(canvas: Canvas, rect: RectF, mask: Int, cornerRadius: Float) {
        if (mask != 0) {
            fillPaint.color = OpticalScreenStripEncoder.maskToColorInt(mask)
            if (cornerRadius > 0f) {
                canvas.drawRoundRect(rect, cornerRadius, cornerRadius, fillPaint)
            } else {
                canvas.drawRect(rect, fillPaint)
            }
        } else if (showIdleGuides) {
            if (cornerRadius > 0f) {
                canvas.drawRoundRect(rect, cornerRadius, cornerRadius, guidePaint)
            } else {
                canvas.drawRect(rect, guidePaint)
            }
        }
    }
}
