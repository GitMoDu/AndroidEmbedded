package com.dogecoding.android_components.cloud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudConfigCheckerTest {

    private val samplePackage = "com.example.app"

    private val sampleFingerprint = SigningFingerprint(
        sha1ColonHex = "00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33",
        msalSignatureHash = "ABEiM0RVZneImaq7zN3u/wARIjM=",
        msalSignatureHashUrlEncoded = "ABEiM0RVZneImaq7zN3u%2FwARIjM%3D",
    )

    @Test
    fun googleConfigAcceptsRealWebClientIdAndRejectsMissingPlaceholderOrInstalled() {
        assertFalse(CloudConfigChecker.isValidGoogleConfigJson(null))
        assertFalse(CloudConfigChecker.isValidGoogleConfigJson(""))
        assertFalse(CloudConfigChecker.isValidGoogleConfigJson("{not json"))
        assertFalse(
            CloudConfigChecker.isValidGoogleConfigJson(
                """{"web":{"client_id":"YOUR_GOOGLE_WEB_CLIENT_ID.apps.googleusercontent.com"}}""",
            ),
        )

        // Common pitfall: pasting downloaded Android ("installed") JSON instead of Web client JSON
        val installedCheck = CloudConfigChecker.inspectGoogleConfig(
            rawJson = """{"installed":{"client_id":"1234567890-android.apps.googleusercontent.com"}}""",
            packageName = samplePackage,
            fingerprint = sampleFingerprint,
        )
        assertFalse(installedCheck.isConfigured)
        assertTrue(installedCheck.issues.single().contains("\"installed\""))
        assertTrue(installedCheck.issues.single().contains("Web OAuth 2.0 Client ID"))
        assertTrue(installedCheck.issues.single().contains(sampleFingerprint.sha1ColonHex))

        val validCheck = CloudConfigChecker.inspectGoogleConfig(
            rawJson = """{"web":{"client_id":"1234567890-abcdef.apps.googleusercontent.com"}}""",
            packageName = samplePackage,
        )
        assertTrue(validCheck.isConfigured)
        assertTrue(validCheck.issues.isEmpty())
    }

    @Test
    fun oneDriveConfigRequiresSingleAccountModeMatchingPackageHashAndManifest() {
        assertFalse(CloudConfigChecker.isValidOneDriveConfigJson(null))

        // Placeholder values rejected
        assertFalse(
            CloudConfigChecker.isValidOneDriveConfigJson(
                rawJson = """{
                    "client_id": "YOUR_MICROSOFT_ENTRA_APPLICATION_CLIENT_ID",
                    "account_mode": "SINGLE",
                    "redirect_uri": "msauth://$samplePackage/YOUR_URL_ENCODED_SIGNATURE_HASH"
                }""",
                expectedPackageName = samplePackage,
            ),
        )

        // Common pitfall: Azure Portal snippet omits "account_mode": "SINGLE"
        val missingAccountMode = CloudConfigChecker.inspectOneDriveConfig(
            rawJson = """{
                "client_id": "11111111-2222-3333-4444-555555555555",
                "redirect_uri": "msauth://$samplePackage/ABEiM0RVZneImaq7zN3u%2FwARIjM%3D"
            }""",
            expectedPackageName = samplePackage,
            fingerprint = sampleFingerprint,
            manifestHandlesRedirectUri = true,
        )
        assertFalse(missingAccountMode.isConfigured)
        assertTrue(missingAccountMode.issues.any { it.contains("account_mode") && it.contains("SINGLE") })

        // Wrong package in redirect_uri rejected
        val wrongPackage = CloudConfigChecker.inspectOneDriveConfig(
            rawJson = """{
                "client_id": "11111111-2222-3333-4444-555555555555",
                "account_mode": "SINGLE",
                "redirect_uri": "msauth://com.example.other/ABEiM0RVZneImaq7zN3u%2FwARIjM%3D"
            }""",
            expectedPackageName = samplePackage,
            fingerprint = sampleFingerprint,
        )
        assertFalse(wrongPackage.isConfigured)
        assertTrue(wrongPackage.issues.any { it.contains("package/scheme mismatch") })

        // Signature hash mismatch against running APK detected
        val wrongHash = CloudConfigChecker.inspectOneDriveConfig(
            rawJson = """{
                "client_id": "11111111-2222-3333-4444-555555555555",
                "account_mode": "SINGLE",
                "redirect_uri": "msauth://$samplePackage/DifferentHash123%3D"
            }""",
            expectedPackageName = samplePackage,
            fingerprint = sampleFingerprint,
            manifestHandlesRedirectUri = true,
        )
        assertFalse(wrongHash.isConfigured)
        assertTrue(wrongHash.issues.any { it.contains("signature hash does not match") })
        assertTrue(wrongHash.issues.any { it.contains(sampleFingerprint.expectedLocalPropertiesLine()) })

        // Manifest BrowserTabActivity mismatch (local.properties msal.path) detected
        val manifestMismatch = CloudConfigChecker.inspectOneDriveConfig(
            rawJson = """{
                "client_id": "11111111-2222-3333-4444-555555555555",
                "account_mode": "SINGLE",
                "redirect_uri": "msauth://$samplePackage/ABEiM0RVZneImaq7zN3u%2FwARIjM%3D"
            }""",
            expectedPackageName = samplePackage,
            fingerprint = sampleFingerprint,
            manifestHandlesRedirectUri = false,
        )
        assertFalse(manifestMismatch.isConfigured)
        assertTrue(manifestMismatch.issues.any { it.contains("BrowserTabActivity") })

        // Completely valid config passes
        val valid = CloudConfigChecker.inspectOneDriveConfig(
            rawJson = """{
                "client_id": "11111111-2222-3333-4444-555555555555",
                "account_mode": "SINGLE",
                "redirect_uri": "msauth://$samplePackage/ABEiM0RVZneImaq7zN3u%2FwARIjM%3D",
                "authorities": [{"type": "AAD", "default": true}]
            }""",
            expectedPackageName = samplePackage,
            fingerprint = sampleFingerprint,
            manifestHandlesRedirectUri = true,
        )
        assertTrue(valid.isConfigured)
        assertTrue(valid.issues.isEmpty())
        assertTrue(valid.warnings.isEmpty())
    }

    @Test
    fun formatAuthErrorProducesActionableHintsAndFingerprintValues() {
        val status = CloudConfigStatus(
            google = ProviderConfigCheck(isConfigured = true),
            oneDrive = ProviderConfigCheck(isConfigured = true),
            packageName = samplePackage,
            signingFingerprint = sampleFingerprint,
        )

        val googleHint = CloudConfigChecker.formatAuthError(
            provider = "google",
            rawError = "Sign-in failed: No credentials available",
            status = status,
        )
        assertTrue(googleHint.contains("WEB OAuth Client ID"))
        assertTrue(googleHint.contains(sampleFingerprint.sha1ColonHex))
        assertTrue(googleHint.contains(samplePackage))

        val oneDriveHint = CloudConfigChecker.formatAuthError(
            provider = "onedrive",
            rawError = "OneDrive sign-in failed: invalid_request",
            status = status,
        )
        assertTrue(oneDriveHint.contains("account_mode"))
        assertTrue(oneDriveHint.contains(sampleFingerprint.expectedMsalRedirectUri(samplePackage)))
        assertTrue(oneDriveHint.contains(sampleFingerprint.expectedLocalPropertiesLine()))

        val cancelHint = CloudConfigChecker.formatAuthError(
            provider = "google",
            rawError = "User cancelled sign in",
            status = status,
        )
        assertFalse(cancelHint.contains("SHA-1"))
    }

    @Test
    fun signingFingerprintFromCertBytesComputesSha1AndBase64() {
        val fp = CloudConfigChecker.signingFingerprintFromCertBytes("test-cert".toByteArray())
        assertTrue(fp.sha1ColonHex.split(":").size == 20)
        assertTrue(fp.msalSignatureHash.isNotBlank())
        assertTrue(fp.expectedMsalRedirectUri(samplePackage).startsWith("msauth://$samplePackage/"))
    }
}
