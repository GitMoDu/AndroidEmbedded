package com.dogecoding.android_embedded.sample.cloud

import android.app.Application
import com.dogecoding.android_components.cloud.CloudStorageViewModel

/**
 * Sample-app concrete subclass of [CloudStorageViewModel] targeting a dedicated
 * `AndroidEmbeddedSample` cloud folder with `Log` and `Replays` subfolders.
 */
class SampleCloudViewModel(application: Application) : CloudStorageViewModel(application) {
    override fun getRootName(): String = "AndroidEmbeddedSample"
    override fun getSubPaths(): List<String> = listOf("Log", "Replays")
}
