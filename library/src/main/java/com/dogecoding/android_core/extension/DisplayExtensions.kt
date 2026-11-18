package com.dogecoding.android_core.extension

import android.app.Activity
import android.content.Context
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.LayoutRes
import androidx.fragment.app.Fragment

/**
 * Checks whether the current display window is in a landscape (wider than tall) aspect ratio.
 * Bypasses hardcoded display panel orientation flags (such as Samsung Galaxy Z Fold unfolded inner screen defaults).
 */
fun Context.isLandscapeOrientation(): Boolean {
    val config = resources.configuration
    return if (config.screenWidthDp > 0 && config.screenHeightDp > 0) {
        config.screenWidthDp > config.screenHeightDp
    } else if (this is Activity && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val bounds = windowManager.currentWindowMetrics.bounds
        bounds.width() > bounds.height()
    } else {
        val displayMetrics = resources.displayMetrics
        displayMetrics.widthPixels > displayMetrics.heightPixels
    }
}

/**
 * Helper extension for Fragments to inflate an adaptive layout depending on current display aspect ratio.
 */
fun Fragment.inflateAdaptiveLayout(
    inflater: LayoutInflater,
    container: ViewGroup?,
    @LayoutRes portraitLayoutRes: Int,
    @LayoutRes landscapeLayoutRes: Int
): View {
    val isLandscape = requireContext().isLandscapeOrientation()
    val layoutRes = if (isLandscape) landscapeLayoutRes else portraitLayoutRes
    return inflater.inflate(layoutRes, container, false)
}
