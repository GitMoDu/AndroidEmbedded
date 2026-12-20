package com.dogecoding.android_embedded.sample

import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment

/**
 * Single-Activity host contract exposed by [MainActivity] to sample demo fragments.
 */
interface SampleHost {
    fun openDemo(fragment: Fragment)
    fun navigateBack()
}

/**
 * Optional contract implemented by fragments that intercept hardware HID key or motion events
 * (for example, physical Bluetooth/USB gamepads in VirtualPadDemoFragment).
 */
interface InputEventInterceptor {
    fun onDispatchKeyEvent(event: KeyEvent): Boolean = false
    fun onDispatchGenericMotionEvent(event: MotionEvent): Boolean = false
}

fun Fragment.openDemo(fragment: Fragment) {
    (activity as? SampleHost)?.openDemo(fragment)
}

fun Fragment.navigateBack() {
    val host = activity as? SampleHost
    if (host != null) {
        host.navigateBack()
    } else {
        parentFragmentManager.popBackStack()
    }
}

/**
 * Applies system bar (and optionally IME) window insets as additive padding on top of the view's
 * initial XML padding, and ensures insets are dispatched cleanly when a fragment view is attached.
 */
fun View.applySystemBarInsets(
    applyTop: Boolean = true,
    applyBottom: Boolean = true,
    applyHorizontal: Boolean = true,
    includeIme: Boolean = false,
) {
    val baseLeft = paddingLeft
    val baseTop = paddingTop
    val baseRight = paddingRight
    val baseBottom = paddingBottom

    ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
        val ime = if (includeIme) insets.getInsets(WindowInsetsCompat.Type.ime()) else null
        val bottomInset = if (ime != null) maxOf(bars.bottom, ime.bottom) else bars.bottom
        view.setPadding(
            baseLeft + if (applyHorizontal) bars.left else 0,
            baseTop + if (applyTop) bars.top else 0,
            baseRight + if (applyHorizontal) bars.right else 0,
            baseBottom + if (applyBottom) bottomInset else 0,
        )
        insets
    }

    if (isAttachedToWindow) {
        ViewCompat.requestApplyInsets(this)
    } else {
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                ViewCompat.requestApplyInsets(v)
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        })
    }
}
