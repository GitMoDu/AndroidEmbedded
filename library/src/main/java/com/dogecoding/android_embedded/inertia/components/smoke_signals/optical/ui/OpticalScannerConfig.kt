package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.ui

/**
 * Host-app customization options for [OpticalScannerFragment].
 */
data class OpticalScannerConfig(
    val title: String = "Optical Scanner",
    val targetLabel: String = "LEDs",
    val targetLabelShort: String = "device",
    val debugReportTitle: String = "Optical Debug",
    val debugLogTag: String = "OpticalScannerDbg",
    val permissionRationale: String =
        "This app uses the rear camera at 60 fps to automatically detect and decode optical output packets.",
    val showBackButton: Boolean = true,
)
