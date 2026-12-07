package com.dogecoding.android_embedded.sample.cloud

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class CloudConfigInspectorTest {

    @Test
    fun googleServices_detectsMissingPlaceholderAndConfigured() {
        assertThat(CloudConfigInspector.inspectGoogleServicesJson(null).status)
            .isEqualTo(ConfigStatus.MISSING)

        val placeholder = """{"web":{"client_id":"YOUR_GOOGLE_CLIENT_ID_HERE.apps.googleusercontent.com"}}"""
        assertThat(CloudConfigInspector.inspectGoogleServicesJson(placeholder).status)
            .isEqualTo(ConfigStatus.PLACEHOLDER)

        val valid = """{"web":{"client_id":"1234567890-abcdefg.apps.googleusercontent.com"}}"""
        val report = CloudConfigInspector.inspectGoogleServicesJson(valid)
        assertThat(report.status).isEqualTo(ConfigStatus.CONFIGURED)
        assertThat(report.isReady).isTrue()
    }

    @Test
    fun oneDriveAuth_detectsPlaceholderMismatchManifestAndConfigured() {
        val pkg = "com.dogecoding.android_embedded.sample"

        assertThat(CloudConfigInspector.inspectOneDriveAuthJson(null, pkg).status)
            .isEqualTo(ConfigStatus.MISSING)

        val placeholder = """
            {
              "client_id": "YOUR_CLIENT_ID_FROM_ENTRA",
              "redirect_uri": "msauth://com.domain.app/YOUR_BASE64_HASH"
            }
        """.trimIndent()
        assertThat(CloudConfigInspector.inspectOneDriveAuthJson(placeholder, pkg).status)
            .isEqualTo(ConfigStatus.PLACEHOLDER)

        val wrongPkg = """
            {
              "client_id": "11111111-2222-3333-4444-555555555555",
              "redirect_uri": "msauth://com.other.app/AbCdEfGhIjKlMnOpQrStUvWxYz0="
            }
        """.trimIndent()
        assertThat(CloudConfigInspector.inspectOneDriveAuthJson(wrongPkg, pkg, manifestReady = true).status)
            .isEqualTo(ConfigStatus.INVALID)

        val validJson = """
            {
              "client_id": "11111111-2222-3333-4444-555555555555",
              "redirect_uri": "msauth://$pkg/AbCdEfGhIjKlMnOpQrStUvWxYz0="
            }
        """.trimIndent()
        assertThat(CloudConfigInspector.inspectOneDriveAuthJson(validJson, pkg, manifestReady = false).status)
            .isEqualTo(ConfigStatus.INVALID)
        assertThat(CloudConfigInspector.inspectOneDriveAuthJson(validJson, pkg, manifestReady = true).status)
            .isEqualTo(ConfigStatus.CONFIGURED)
    }
}
