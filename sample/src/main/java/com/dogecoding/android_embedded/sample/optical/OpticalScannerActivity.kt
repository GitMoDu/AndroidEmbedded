package com.dogecoding.android_embedded.sample.optical

import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import com.dogecoding.android_embedded.sample.R

/**
 * Standalone generic `Inertia::Components::OpticalOutput` receiver showcase.
 *
 * Hosts [SampleOpticalScannerFragment] (a thin subclass of
 * [com.dogecoding.android_embedded.inertia.components.optical_output.ui.OpticalScannerFragment])
 * edge-to-edge without any application-specific database or record schema coupling.
 */
class OpticalScannerActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_optical_scanner)
    }
}
