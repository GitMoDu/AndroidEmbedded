package com.dogecoding.android_embedded.sample

import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import com.dogecoding.android_embedded.inertia.components.log.InertiaLogFormatter

/**
 * Single-Activity host for the AndroidEmbedded sample showcase.
 *
 * Hosts [DemoCatalogFragment] at the root and pushes individual component demo fragments onto the
 * back stack via [SampleHost], forwarding hardware HID input events to any active
 * [InputEventInterceptor] fragment.
 */
class MainActivity : AppCompatActivity(), SampleHost {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        InertiaLogFormatter.registerAll()
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        setContentView(R.layout.activity_main)

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .setReorderingAllowed(true)
                .replace(R.id.fragmentContainer, DemoCatalogFragment())
                .commit()
        }
    }

    override fun openDemo(fragment: Fragment) {
        supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .setCustomAnimations(
                android.R.anim.fade_in,
                android.R.anim.fade_out,
                android.R.anim.fade_in,
                android.R.anim.fade_out,
            )
            .replace(R.id.fragmentContainer, fragment)
            .addToBackStack(fragment::class.java.simpleName)
            .commit()
    }

    override fun navigateBack() {
        onBackPressedDispatcher.onBackPressed()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val current = supportFragmentManager.findFragmentById(R.id.fragmentContainer)
        if (current is InputEventInterceptor && current.onDispatchKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        val current = supportFragmentManager.findFragmentById(R.id.fragmentContainer)
        if (current is InputEventInterceptor && current.onDispatchGenericMotionEvent(ev)) {
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }
}
