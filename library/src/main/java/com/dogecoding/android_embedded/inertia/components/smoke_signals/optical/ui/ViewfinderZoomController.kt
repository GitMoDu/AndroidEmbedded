package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.graphics.Typeface
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleCoroutineScope
import com.dogecoding.android_embedded.R
import com.dogecoding.android_embedded.databinding.FragmentOpticalScannerBinding
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.camera.CameraCaptureController
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.camera.CameraConfig
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

/**
 * Manages discrete integer zoom pill selection, pinch-to-zoom gestures, smooth viewfinder scale
 * animations, confirmed sensor zoom synchronization, and zoom toast feedback for
 * [OpticalScannerFragment].
 */
internal class ViewfinderZoomController(
    private val binding: FragmentOpticalScannerBinding,
    private val lifecycleScope: LifecycleCoroutineScope,
    private val currentZoomFactor: () -> Int,
    private val confirmedZoomRatio: () -> Float,
    private val onRequestZoomFactor: (Int) -> Int,
) {
    private val fastOutSlowIn = PathInterpolator(0.4f, 0f, 0.2f, 1f)
    private val decelerate = DecelerateInterpolator()

    private var availableZoomFactors: List<Int> = emptyList()
    private val zoomButtons = ArrayList<TextView>(4)
    private var highlightedZoomFactor: Int = CameraConfig.DEFAULT_ZOOM_FACTOR
    private var zoomIndicatorPositioned = false
    private var isPinchingZoom = false
    private var pinchEffectiveZoom = 1f
    private var viewfinderZoomAnimator: ValueAnimator? = null
    private var zoomToastDismissJob: Job? = null
    private var pendingZoomSyncJob: Job? = null
    private var pendingZoomInTarget: Int? = null
    private var pendingZoomOutTarget: Int? = null
    private var pendingZoomOutStartScale: Float = 1f
    private var destroyed = false

    @SuppressLint("ClickableViewAccessibility")
    fun attachPinchGesture() {
        val scaleDetector = ScaleGestureDetector(
            binding.root.context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    if (destroyed || availableZoomFactors.size <= 1) return false
                    cancelPendingZoomTransitions()
                    isPinchingZoom = true
                    val minZ = availableZoomFactors.first().toFloat()
                    val maxZ = availableZoomFactors.last().toFloat()
                    val confirmed = confirmedZoomRatio().coerceAtLeast(minZ)
                    val curScale = binding.viewfinderContainer.scaleX.coerceAtLeast(1f)
                    pinchEffectiveZoom = (confirmed * curScale).coerceIn(minZ, maxZ)
                    showZoomToast(String.format(Locale.US, "%.1f×", pinchEffectiveZoom), autoDismiss = false)
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (destroyed || !isPinchingZoom || availableZoomFactors.size <= 1) return false
                    val minZ = availableZoomFactors.first().toFloat()
                    val maxZ = availableZoomFactors.last().toFloat()
                    pinchEffectiveZoom = (pinchEffectiveZoom * detector.scaleFactor).coerceIn(minZ, maxZ)

                    val floorInt = availableZoomFactors.lastOrNull { it <= pinchEffectiveZoom + 1e-3f }
                        ?: availableZoomFactors.first()
                    if (floorInt != currentZoomFactor()) {
                        onRequestZoomFactor(floorInt)
                        performTickHaptic()
                    }

                    val confirmed = confirmedZoomRatio().coerceAtLeast(minZ)
                    applyViewfinderScale((pinchEffectiveZoom / confirmed).coerceIn(1f, maxZ))

                    val nearestInt = CameraCaptureController.nearestIntegerZoom(pinchEffectiveZoom, availableZoomFactors)
                    updateZoomPillHighlight(nearestInt, animate = true)
                    showZoomToast(String.format(Locale.US, "%.1f×", pinchEffectiveZoom), autoDismiss = false)
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    if (destroyed || !isPinchingZoom) return
                    isPinchingZoom = false
                    if (availableZoomFactors.size <= 1) {
                        applyViewfinderScale(1f)
                        return
                    }
                    val finalInt = CameraCaptureController.nearestIntegerZoom(pinchEffectiveZoom, availableZoomFactors)
                    val committedInt = currentZoomFactor()
                    updateZoomPillHighlight(finalInt, animate = true)
                    showZoomToast("${finalInt}×", autoDismiss = true)

                    when {
                        finalInt == committedInt -> {
                            animateViewfinderScale(
                                fromScale = binding.viewfinderContainer.scaleX.coerceAtLeast(1f),
                                toScale = 1f,
                                durationMs = ZOOM_SETTLE_DURATION_MS,
                                interpolator = decelerate,
                            )
                        }
                        finalInt > committedInt -> {
                            val currentScale = binding.viewfinderContainer.scaleX.coerceAtLeast(1f)
                            val targetScale = (finalInt.toFloat() / committedInt.toFloat()).coerceAtLeast(1f)
                            animateViewfinderScale(
                                fromScale = currentScale,
                                toScale = targetScale,
                                durationMs = ZOOM_IN_SNAP_DURATION_MS,
                                interpolator = fastOutSlowIn,
                                onEnd = { commitZoomInAndAwaitConfirmation(finalInt) },
                            )
                        }
                        else -> {
                            val visualNow = committedInt.toFloat() * binding.viewfinderContainer.scaleX.coerceAtLeast(1f)
                            val startScale = (visualNow / finalInt.toFloat()).coerceAtLeast(1f)
                            commitZoomOutAndAwaitConfirmation(finalInt, startScale)
                        }
                    }
                }
            },
        )
        binding.viewfinderContainer.setOnTouchListener { _, event ->
            if (availableZoomFactors.size > 1) {
                scaleDetector.onTouchEvent(event)
                true
            } else {
                false
            }
        }
    }

    fun render(
        zoomFactors: List<Int>,
        activeZoom: Int,
        confirmedRatio: Float,
    ) {
        if (destroyed) return
        buildZoomSelectorButtons(zoomFactors, activeZoom)
        if (!isPinchingZoom && pendingZoomInTarget == null && pendingZoomOutTarget == null) {
            updateZoomPillHighlight(activeZoom, animate = true)
        }
        handleConfirmedZoomRatioUpdate(confirmedRatio)
    }

    fun performTickHaptic() {
        if (destroyed) return
        binding.root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    fun destroy() {
        destroyed = true
        cancelPendingZoomTransitions()
        zoomToastDismissJob?.cancel()
        zoomToastDismissJob = null
        binding.tvZoomToast.animate().cancel()
        binding.viewZoomIndicator.animate().cancel()
        availableZoomFactors = emptyList()
        zoomButtons.clear()
        zoomIndicatorPositioned = false
        isPinchingZoom = false
    }

    private fun buildZoomSelectorButtons(zoomFactors: List<Int>, activeZoom: Int) {
        if (zoomFactors == availableZoomFactors) return
        availableZoomFactors = zoomFactors
        zoomIndicatorPositioned = false

        val container = binding.layoutZoomButtons
        container.removeAllViews()
        zoomButtons.clear()

        if (zoomFactors.size <= 1) {
            binding.cardZoomSelector.visibility = View.GONE
            return
        }

        val ctx = binding.root.context
        val density = ctx.resources.displayMetrics.density
        val btnWidthPx = (44 * density).toInt()
        val activeColor = ContextCompat.getColor(ctx, R.color.optical_scanner_accent_cyan_on)
        val inactiveColor = ContextCompat.getColor(ctx, R.color.optical_scanner_text_secondary)

        for (z in zoomFactors) {
            val tv = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(btnWidthPx, ViewGroup.LayoutParams.MATCH_PARENT)
                gravity = Gravity.CENTER
                text = "${z}×"
                textSize = 11.5f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(if (z == activeZoom) activeColor else inactiveColor)
                contentDescription = "Zoom ${z}x"
                setOnClickListener { onZoomPillSelected(z) }
            }
            container.addView(tv)
            zoomButtons.add(tv)
        }

        binding.cardZoomSelector.visibility = View.VISIBLE
        highlightedZoomFactor = activeZoom
        binding.layoutZoomButtons.post {
            if (!destroyed) {
                updateZoomPillHighlight(highlightedZoomFactor, animate = false)
            }
        }
    }

    private fun onZoomPillSelected(targetZoom: Int) {
        if (destroyed || isPinchingZoom) return
        val currentInt = currentZoomFactor()
        if (targetZoom == currentInt) {
            cancelPendingZoomTransitions()
            if (abs(binding.viewfinderContainer.scaleX - 1f) > 0.01f) {
                animateViewfinderScale(
                    fromScale = binding.viewfinderContainer.scaleX.coerceAtLeast(1f),
                    toScale = 1f,
                    durationMs = ZOOM_SETTLE_DURATION_MS,
                    interpolator = decelerate,
                )
            }
            return
        }

        cancelPendingZoomTransitions()
        performTickHaptic()
        updateZoomPillHighlight(targetZoom, animate = true)
        showZoomToast("${targetZoom}×", autoDismiss = true)

        if (targetZoom > currentInt) {
            val fromScale = binding.viewfinderContainer.scaleX.coerceAtLeast(1f)
            val toScale = (targetZoom.toFloat() / currentInt.toFloat()).coerceAtLeast(1f)
            animateViewfinderScale(
                fromScale = fromScale,
                toScale = toScale,
                durationMs = ZOOM_IN_TAP_DURATION_MS,
                interpolator = fastOutSlowIn,
                onEnd = { commitZoomInAndAwaitConfirmation(targetZoom) },
            )
        } else {
            val visualNow = currentInt.toFloat() * binding.viewfinderContainer.scaleX.coerceAtLeast(1f)
            val startScale = (visualNow / targetZoom.toFloat()).coerceAtLeast(1f)
            commitZoomOutAndAwaitConfirmation(targetZoom, startScale)
        }
    }

    private fun commitZoomInAndAwaitConfirmation(targetZoom: Int) {
        if (destroyed) return
        val applied = onRequestZoomFactor(targetZoom)
        val confirmed = confirmedZoomRatio()
        if (abs(confirmed - applied.toFloat()) <= ZOOM_CONFIRM_TOLERANCE) {
            pendingZoomInTarget = null
            applyViewfinderScale(1f)
            return
        }
        pendingZoomInTarget = applied
        pendingZoomSyncJob?.cancel()
        pendingZoomSyncJob = lifecycleScope.launch {
            delay(ZOOM_CONFIRM_TIMEOUT_MS)
            if (pendingZoomInTarget == applied && !destroyed) {
                pendingZoomInTarget = null
                binding.viewfinderContainer.scaleX = 1f
                binding.viewfinderContainer.scaleY = 1f
            }
        }
    }

    private fun commitZoomOutAndAwaitConfirmation(targetZoom: Int, startScale: Float) {
        if (destroyed) return
        val applied = onRequestZoomFactor(targetZoom)
        val confirmed = confirmedZoomRatio()
        if (abs(confirmed - applied.toFloat()) <= ZOOM_CONFIRM_TOLERANCE) {
            pendingZoomOutTarget = null
            applyViewfinderScale(startScale)
            animateViewfinderScale(
                fromScale = startScale,
                toScale = 1f,
                durationMs = ZOOM_OUT_TAP_DURATION_MS,
                interpolator = decelerate,
            )
            return
        }
        pendingZoomOutTarget = applied
        pendingZoomOutStartScale = startScale
        pendingZoomSyncJob?.cancel()
        pendingZoomSyncJob = lifecycleScope.launch {
            delay(ZOOM_CONFIRM_TIMEOUT_MS)
            if (pendingZoomOutTarget == applied && !destroyed) {
                val scale = pendingZoomOutStartScale
                pendingZoomOutTarget = null
                applyViewfinderScale(scale)
                animateViewfinderScale(
                    fromScale = scale,
                    toScale = 1f,
                    durationMs = ZOOM_OUT_TAP_DURATION_MS,
                    interpolator = decelerate,
                )
            }
        }
    }

    private fun handleConfirmedZoomRatioUpdate(confirmedRatio: Float) {
        val inTarget = pendingZoomInTarget
        if (inTarget != null && abs(confirmedRatio - inTarget.toFloat()) <= ZOOM_CONFIRM_TOLERANCE) {
            pendingZoomInTarget = null
            pendingZoomSyncJob?.cancel()
            applyViewfinderScale(1f)
        }

        val outTarget = pendingZoomOutTarget
        if (outTarget != null && abs(confirmedRatio - outTarget.toFloat()) <= ZOOM_CONFIRM_TOLERANCE) {
            val startScale = pendingZoomOutStartScale
            pendingZoomOutTarget = null
            pendingZoomSyncJob?.cancel()
            applyViewfinderScale(startScale)
            animateViewfinderScale(
                fromScale = startScale,
                toScale = 1f,
                durationMs = ZOOM_OUT_TAP_DURATION_MS,
                interpolator = decelerate,
            )
        }

        if (isPinchingZoom && availableZoomFactors.size > 1) {
            val minZ = availableZoomFactors.first().toFloat()
            val maxZ = availableZoomFactors.last().toFloat()
            val safeConfirmed = confirmedRatio.coerceAtLeast(minZ)
            applyViewfinderScale((pinchEffectiveZoom / safeConfirmed).coerceIn(1f, maxZ))
        }
    }

    private fun updateZoomPillHighlight(targetZoom: Int, animate: Boolean) {
        if (destroyed) return
        val idx = availableZoomFactors.indexOf(targetZoom)
        if (idx < 0 || idx >= zoomButtons.size) return
        if (highlightedZoomFactor == targetZoom && zoomIndicatorPositioned) return

        highlightedZoomFactor = targetZoom
        val ctx = binding.root.context
        val activeColor = ContextCompat.getColor(ctx, R.color.optical_scanner_accent_cyan_on)
        val inactiveColor = ContextCompat.getColor(ctx, R.color.optical_scanner_text_secondary)
        for (i in zoomButtons.indices) {
            zoomButtons[i].setTextColor(if (i == idx) activeColor else inactiveColor)
        }

        val targetBtn = zoomButtons[idx]
        val targetX = targetBtn.left.toFloat()
        val btnW = targetBtn.width
        if (btnW > 0 && binding.viewZoomIndicator.layoutParams.width != btnW) {
            binding.viewZoomIndicator.layoutParams = binding.viewZoomIndicator.layoutParams.apply {
                width = btnW
            }
        }

        binding.viewZoomIndicator.animate().cancel()
        if (animate && zoomIndicatorPositioned) {
            binding.viewZoomIndicator.animate()
                .translationX(targetX)
                .setDuration(ZOOM_PILL_SLIDE_MS)
                .setInterpolator(fastOutSlowIn)
                .start()
        } else {
            binding.viewZoomIndicator.translationX = targetX
            if (btnW > 0) {
                zoomIndicatorPositioned = true
            }
        }
    }

    private fun showZoomToast(label: String, autoDismiss: Boolean) {
        if (destroyed) return
        binding.tvZoomToast.text = label
        binding.tvZoomToast.animate().cancel()
        if (binding.tvZoomToast.visibility != View.VISIBLE || binding.tvZoomToast.alpha < 0.99f) {
            binding.tvZoomToast.visibility = View.VISIBLE
            binding.tvZoomToast.animate()
                .alpha(1f)
                .setDuration(120L)
                .setInterpolator(decelerate)
                .start()
        }
        zoomToastDismissJob?.cancel()
        if (autoDismiss) {
            zoomToastDismissJob = lifecycleScope.launch {
                delay(ZOOM_TOAST_HOLD_MS)
                if (destroyed) return@launch
                binding.tvZoomToast.animate()
                    .alpha(0f)
                    .setDuration(220L)
                    .withEndAction {
                        if (!destroyed) {
                            binding.tvZoomToast.visibility = View.GONE
                        }
                    }
                    .start()
            }
        }
    }

    private fun applyViewfinderScale(scale: Float) {
        if (destroyed) return
        val s = scale.coerceAtLeast(1f)
        binding.viewfinderContainer.scaleX = s
        binding.viewfinderContainer.scaleY = s
    }

    private fun animateViewfinderScale(
        fromScale: Float,
        toScale: Float,
        durationMs: Long,
        interpolator: TimeInterpolator,
        onEnd: (() -> Unit)? = null,
    ) {
        viewfinderZoomAnimator?.cancel()
        val start = fromScale.coerceAtLeast(1f)
        val end = toScale.coerceAtLeast(1f)
        if (abs(start - end) < 0.005f) {
            applyViewfinderScale(end)
            onEnd?.invoke()
            return
        }
        var cancelled = false
        viewfinderZoomAnimator = ValueAnimator.ofFloat(start, end).apply {
            duration = durationMs
            this.interpolator = interpolator
            addUpdateListener { anim ->
                applyViewfinderScale(anim.animatedValue as Float)
            }
            addListener(
                object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (!cancelled && !destroyed) {
                            onEnd?.invoke()
                        }
                    }
                },
            )
            start()
        }
    }

    private fun cancelPendingZoomTransitions() {
        viewfinderZoomAnimator?.cancel()
        viewfinderZoomAnimator = null
        pendingZoomSyncJob?.cancel()
        pendingZoomSyncJob = null
        pendingZoomInTarget = null
        pendingZoomOutTarget = null
    }

    companion object {
        private const val ZOOM_IN_TAP_DURATION_MS = 140L
        private const val ZOOM_IN_SNAP_DURATION_MS = 110L
        private const val ZOOM_OUT_TAP_DURATION_MS = 180L
        private const val ZOOM_SETTLE_DURATION_MS = 160L
        private const val ZOOM_PILL_SLIDE_MS = 190L
        private const val ZOOM_TOAST_HOLD_MS = 550L
        private const val ZOOM_CONFIRM_TIMEOUT_MS = 140L
        private const val ZOOM_CONFIRM_TOLERANCE = 0.12f
    }
}
