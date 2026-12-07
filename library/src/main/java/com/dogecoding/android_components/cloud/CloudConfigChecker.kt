package com.dogecoding.android_components.cloud

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.core.net.toUri
import com.google.gson.JsonParser
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * Runtime validation and OAuth diagnostics for optional cloud credential files used by
 * [CloudManager].
 *
 * Apps using `AndroidEmbedded` cloud sync supply:
 *  - Google Drive: `app/src/main/assets/google-services.json` (must contain the **Web** Client ID
 *                  under `"web"`, while the Android OAuth client only needs to exist in Google
 *                  Cloud Console for the app's package + SHA-1)
 *  - OneDrive:     `app/src/main/res/raw/auth_config_single_account.json` (must include
 *                  `"account_mode": "SINGLE"`) plus `msal.path=/<base64-signature-hash>` in
 *                  `local.properties`
 */
data class SigningFingerprint(
    val sha1ColonHex: String,
    val msalSignatureHash: String,
    val msalSignatureHashUrlEncoded: String,
) {
    fun expectedMsalRedirectUri(packageName: String): String =
        "msauth://$packageName/$msalSignatureHashUrlEncoded"

    fun expectedLocalPropertiesLine(): String =
        "msal.path=/$msalSignatureHash"
}

data class ProviderConfigCheck(
    val isConfigured: Boolean,
    val issues: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val summary: String = "",
)

data class CloudConfigStatus(
    val google: ProviderConfigCheck,
    val oneDrive: ProviderConfigCheck,
    val packageName: String,
    val signingFingerprint: SigningFingerprint? = null,
) {
    val googleDriveConfigured: Boolean
        get() = google.isConfigured

    val oneDriveConfigured: Boolean
        get() = oneDrive.isConfigured

    val anyMissing: Boolean
        get() = !googleDriveConfigured || !oneDriveConfigured

    val hasAnyWarnings: Boolean
        get() = google.warnings.isNotEmpty() || oneDrive.warnings.isNotEmpty()
}

object CloudConfigChecker {
    const val DEFAULT_LOG_TAG = "CloudConfigDiag"
    const val GOOGLE_CONFIG_ASSET_PATH = "app/src/main/assets/google-services.json"
    const val ONEDRIVE_CONFIG_RES_PATH = "app/src/main/res/raw/auth_config_single_account.json"
    const val LOCAL_PROPERTIES_PATH = "local.properties (msal.path)"

    fun inspect(context: Context): CloudConfigStatus {
        val packageName = context.packageName
        val fingerprint = readSigningFingerprint(context)

        val googleJson = runCatching {
            context.assets.open("google-services.json").bufferedReader().use { it.readText() }
        }.getOrNull()

        val oneDriveJson = readMsalConfigRawResource(context)
        val parsedRedirectUri = extractOneDriveRedirectUri(oneDriveJson)
        val manifestHandlesRedirect = parsedRedirectUri?.let {
            isMsalRedirectDeclaredInManifest(context, it)
        }

        val googleCheck = inspectGoogleConfig(
            rawJson = googleJson,
            packageName = packageName,
            fingerprint = fingerprint,
        )
        val oneDriveCheck = inspectOneDriveConfig(
            rawJson = oneDriveJson,
            expectedPackageName = packageName,
            fingerprint = fingerprint,
            manifestHandlesRedirectUri = manifestHandlesRedirect,
        )

        return CloudConfigStatus(
            google = googleCheck,
            oneDrive = oneDriveCheck,
            packageName = packageName,
            signingFingerprint = fingerprint,
        )
    }

    internal fun isValidGoogleConfigJson(
        rawJson: String?,
        packageName: String = "com.example.app",
    ): Boolean = inspectGoogleConfig(rawJson = rawJson, packageName = packageName).isConfigured

    internal fun isValidOneDriveConfigJson(
        rawJson: String?,
        expectedPackageName: String = "com.example.app",
        fingerprint: SigningFingerprint? = null,
        manifestHandlesRedirectUri: Boolean? = null,
    ): Boolean = inspectOneDriveConfig(
        rawJson = rawJson,
        expectedPackageName = expectedPackageName,
        fingerprint = fingerprint,
        manifestHandlesRedirectUri = manifestHandlesRedirectUri,
    ).isConfigured

    internal fun inspectGoogleConfig(
        rawJson: String?,
        packageName: String = "com.example.app",
        fingerprint: SigningFingerprint? = null,
    ): ProviderConfigCheck {
        if (rawJson.isNullOrBlank()) {
            return ProviderConfigCheck(
                isConfigured = false,
                issues = listOf(
                    "Missing $GOOGLE_CONFIG_ASSET_PATH. Provide a google-services.json containing your Google Web OAuth Client ID.",
                ),
                summary = "not found",
            )
        }

        val root = runCatching { JsonParser.parseString(rawJson).asJsonObject }.getOrElse { err ->
            return ProviderConfigCheck(
                isConfigured = false,
                issues = listOf("Invalid JSON in $GOOGLE_CONFIG_ASSET_PATH: ${err.message}"),
                summary = "invalid JSON",
            )
        }

        val webObj = root.getAsJsonObject("web")
        val installedObj = root.getAsJsonObject("installed")

        if (webObj == null && installedObj != null) {
            val shaLine = fingerprint?.let { " (package=$packageName, SHA-1=${it.sha1ColonHex})" }.orEmpty()
            return ProviderConfigCheck(
                isConfigured = false,
                issues = listOf(
                    "$GOOGLE_CONFIG_ASSET_PATH contains an \"installed\" (Android/Desktop) OAuth client instead of \"web\". " +
                        "Android Credential Manager requires the Web OAuth 2.0 Client ID inside this file " +
                        "({\"web\":{\"client_id\":\"...apps.googleusercontent.com\"}}). " +
                        "The Android OAuth client only needs to exist in the same Google Cloud project$shaLine.",
                ),
                summary = "wrong client type (\"installed\" instead of \"web\")",
            )
        }

        val clientId = webObj?.get("client_id")?.asString?.trim().orEmpty()
        if (!isConcreteCredentialValue(clientId)) {
            return ProviderConfigCheck(
                isConfigured = false,
                issues = listOf(
                    "$GOOGLE_CONFIG_ASSET_PATH is missing a real \"web.client_id\" value (found placeholder or empty string).",
                ),
                summary = "missing web.client_id",
            )
        }

        val warnings = mutableListOf<String>()
        if (!clientId.endsWith(".apps.googleusercontent.com")) {
            warnings += "Google Web client_id does not end with .apps.googleusercontent.com — double-check you copied the Web OAuth Client ID."
        }

        return ProviderConfigCheck(
            isConfigured = true,
            warnings = warnings,
            summary = "web client_id=${abbreviateClientId(clientId)}",
        )
    }

    internal fun inspectOneDriveConfig(
        rawJson: String?,
        expectedPackageName: String = "com.example.app",
        fingerprint: SigningFingerprint? = null,
        manifestHandlesRedirectUri: Boolean? = null,
    ): ProviderConfigCheck {
        if (rawJson.isNullOrBlank()) {
            return ProviderConfigCheck(
                isConfigured = false,
                issues = listOf(
                    "Missing $ONEDRIVE_CONFIG_RES_PATH. Provide an MSAL config with your Azure Entra client_id & redirect_uri.",
                ),
                summary = "not found",
            )
        }

        val root = runCatching { JsonParser.parseString(rawJson).asJsonObject }.getOrElse { err ->
            return ProviderConfigCheck(
                isConfigured = false,
                issues = listOf("Invalid JSON in $ONEDRIVE_CONFIG_RES_PATH: ${err.message}"),
                summary = "invalid JSON",
            )
        }

        val issues = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        val clientId = root.get("client_id")?.asString?.trim().orEmpty()
        if (!isConcreteCredentialValue(clientId)) {
            issues += "$ONEDRIVE_CONFIG_RES_PATH is missing a real \"client_id\" (Application ID from Azure Entra ID)."
        }

        val accountMode = root.get("account_mode")?.asString?.trim()
        if (accountMode == null) {
            issues += "$ONEDRIVE_CONFIG_RES_PATH is missing \"account_mode\": \"SINGLE\". " +
                "Azure Portal's default Android snippet omits this field, causing MSAL SingleAccount initialization to fail."
        } else if (!accountMode.equals("SINGLE", ignoreCase = true)) {
            issues += "$ONEDRIVE_CONFIG_RES_PATH has \"account_mode\": \"$accountMode\", but CloudManager requires \"account_mode\": \"SINGLE\"."
        }

        val redirectUri = root.get("redirect_uri")?.asString?.trim().orEmpty()
        val expectedPrefix = "msauth://$expectedPackageName/"
        if (!isConcreteCredentialValue(redirectUri)) {
            issues += "$ONEDRIVE_CONFIG_RES_PATH is missing a concrete \"redirect_uri\"."
        } else if (!redirectUri.startsWith(expectedPrefix)) {
            val expectedHint = fingerprint?.expectedMsalRedirectUri(expectedPackageName)
                ?: "${expectedPrefix}<URL_ENCODED_SIGNATURE_HASH>"
            issues += "OneDrive redirect_uri package/scheme mismatch: found \"$redirectUri\", expected \"$expectedHint\"."
        } else if (fingerprint != null) {
            val configuredHashSegment = redirectUri.removePrefix(expectedPrefix)
            val decodedConfiguredHash = runCatching {
                URLDecoder.decode(configuredHashSegment, Charsets.UTF_8.name())
            }.getOrDefault(configuredHashSegment)

            if (decodedConfiguredHash != fingerprint.msalSignatureHash) {
                issues += "OneDrive redirect_uri signature hash does not match this APK's signing key!\n" +
                    "  Configured: $redirectUri\n" +
                    "  Expected:   ${fingerprint.expectedMsalRedirectUri(expectedPackageName)}\n" +
                    "  Update Azure Portal -> Authentication -> Android, $ONEDRIVE_CONFIG_RES_PATH, and ${fingerprint.expectedLocalPropertiesLine()} in local.properties."
            } else if (configuredHashSegment != fingerprint.msalSignatureHashUrlEncoded) {
                warnings += "redirect_uri hash is not URL-encoded (expected ${fingerprint.expectedMsalRedirectUri(expectedPackageName)})."
            }
        }

        if (manifestHandlesRedirectUri == false && redirectUri.startsWith(expectedPrefix)) {
            val localPropsHint = fingerprint?.expectedLocalPropertiesLine()
                ?: "msal.path=/<BASE64_SIGNATURE_HASH>"
            issues += "AndroidManifest BrowserTabActivity intent-filter does not match redirect_uri \"$redirectUri\". " +
                "Set `$localPropsHint` in local.properties and rebuild the APK."
        }

        val authorities = root.getAsJsonArray("authorities")
        if (authorities == null || authorities.size() == 0) {
            warnings += "$ONEDRIVE_CONFIG_RES_PATH has no \"authorities\" entry configured."
        }

        return ProviderConfigCheck(
            isConfigured = issues.isEmpty(),
            issues = issues,
            warnings = warnings,
            summary = "client_id=${abbreviateClientId(clientId)}, account_mode=${accountMode ?: "MISSING"}, redirect_uri=$redirectUri",
        )
    }

    /**
     * Converts a raw OAuth/MSAL/CredentialManager error message into an actionable troubleshooting
     * message that includes the running APK's actual package name, SHA-1, and MSAL redirect URI.
     */
    fun formatAuthError(
        provider: String?,
        rawError: String,
        status: CloudConfigStatus,
        logTag: String = DEFAULT_LOG_TAG,
    ): String {
        val lower = rawError.lowercase()

        if (lower.contains("cancel") || lower.contains("user_cancel") || lower.contains("aborted")) {
            return "Sign-in cancelled."
        }

        val isGoogle = provider.equals("google", ignoreCase = true) ||
            lower.contains("credential") ||
            lower.contains("28444") ||
            lower.contains("google")
        val isOneDrive = provider.equals("onedrive", ignoreCase = true) ||
            lower.contains("onedrive") ||
            lower.contains("msal") ||
            lower.contains("aadsts") ||
            lower.contains("invalid_request") ||
            lower.contains("redirect_uri")

        val fp = status.signingFingerprint
        val pkg = status.packageName

        return buildString {
            append(rawError.trim())

            if (isGoogle) {
                if (status.google.issues.isNotEmpty()) {
                    append("\n\nConfig issue detected:")
                    status.google.issues.forEach { append("\n• ").append(it) }
                }
                if (lower.contains("no credential") ||
                    lower.contains("28444") ||
                    lower.contains("developer console") ||
                    lower.contains("sign-in failed") ||
                    lower.contains("getcredential")
                ) {
                    append("\n\nGoogle Drive OAuth checklist:")
                    append("\n1. assets/google-services.json must use the WEB OAuth Client ID ({\"web\":{\"client_id\":\"...\"}}), NOT the Android \"installed\" JSON.")
                    append("\n2. In the SAME Google Cloud project, create an Android OAuth 2.0 client with:")
                    append("\n   Package: $pkg")
                    if (fp != null) {
                        append("\n   SHA-1:   ${fp.sha1ColonHex}")
                    }
                    append("\n3. Enable Google Drive API, configure OAuth consent screen, and add your Google account to Test Users (if Testing).")
                    append("\n4. Ensure a Google account is signed in on this device.")
                } else if (lower.contains("403") || lower.contains("access_denied") || lower.contains("insufficient")) {
                    append("\n\nGoogle Drive API permission checklist:")
                    append("\n• Verify Google Drive API is enabled in Google Cloud Console.")
                    append("\n• Verify your Google account is listed under OAuth Consent Screen -> Test Users.")
                }
            } else if (isOneDrive) {
                if (status.oneDrive.issues.isNotEmpty()) {
                    append("\n\nConfig issue detected:")
                    status.oneDrive.issues.forEach { append("\n• ").append(it) }
                }
                append("\n\nOneDrive / Azure Entra ID checklist:")
                append("\n1. auth_config_single_account.json MUST include \"account_mode\": \"SINGLE\".")
                append("\n2. Azure App Registration -> Authentication -> Android must match:")
                append("\n   Package:      $pkg")
                if (fp != null) {
                    append("\n   Sig hash:     ${fp.msalSignatureHash}")
                    append("\n   Redirect URI: ${fp.expectedMsalRedirectUri(pkg)}")
                    append("\n3. local.properties must have:")
                    append("\n   ${fp.expectedLocalPropertiesLine()}")
                }
                append("\n4. Supported account types: Personal + Organizational (common tenant) and delegated Files.ReadWrite permission.")
            }

            append("\n\nTip: Check Logcat tag '$logTag' for full diagnostics.")
        }
    }

    /**
     * Emits structured, secret-free OAuth diagnostics to Logcat so any Google Cloud Console /
     * Azure Entra ID mismatch can be fixed immediately.
     */
    fun logDiagnostics(
        status: CloudConfigStatus,
        reason: String,
        rawError: String? = null,
        logTag: String = DEFAULT_LOG_TAG,
    ) {
        val fp = status.signingFingerprint
        val report = buildString {
            appendLine("=== Cloud OAuth Diagnostics ($reason) ===")
            appendLine("Package: ${status.packageName}")
            if (fp != null) {
                appendLine("APK Signing SHA-1 (Google Cloud Android OAuth): ${fp.sha1ColonHex}")
                appendLine("APK MSAL Signature Hash (Azure Portal):         ${fp.msalSignatureHash}")
                appendLine("Expected MSAL Redirect URI:                     ${fp.expectedMsalRedirectUri(status.packageName)}")
                appendLine("Expected local.properties entry:                ${fp.expectedLocalPropertiesLine()}")
            } else {
                appendLine("APK Signing Fingerprint: unavailable")
            }
            appendLine("Google Drive config: configured=${status.google.isConfigured} (${status.google.summary})")
            status.google.issues.forEach { appendLine("  [GOOGLE ISSUE] $it") }
            status.google.warnings.forEach { appendLine("  [GOOGLE WARN]  $it") }

            appendLine("OneDrive config:     configured=${status.oneDrive.isConfigured} (${status.oneDrive.summary})")
            status.oneDrive.issues.forEach { appendLine("  [ONEDRIVE ISSUE] $it") }
            status.oneDrive.warnings.forEach { appendLine("  [ONEDRIVE WARN]  $it") }

            if (!rawError.isNullOrBlank()) {
                appendLine("Runtime Error: $rawError")
            }
            append("=========================================")
        }

        when {
            !rawError.isNullOrBlank() -> Log.e(logTag, report)
            status.anyMissing || status.hasAnyWarnings -> Log.w(logTag, report)
            else -> Log.i(logTag, report)
        }
    }

    fun formatSigningDetails(status: CloudConfigStatus): String {
        val fp = status.signingFingerprint ?: return "Package: ${status.packageName}"
        return buildString {
            append("App signing values (for OAuth portals):\n")
            append("Package:  ${status.packageName}\n")
            append("SHA-1:    ${fp.sha1ColonHex}\n")
            append("MSAL URI: ${fp.expectedMsalRedirectUri(status.packageName)}\n")
            append("local.properties: ${fp.expectedLocalPropertiesLine()}")
        }
    }

    internal fun signingFingerprintFromCertBytes(certBytes: ByteArray): SigningFingerprint {
        val sha1 = MessageDigest.getInstance("SHA-1").digest(certBytes)
        val colonHex = sha1.joinToString(":") { "%02X".format(it) }
        val base64 = java.util.Base64.getEncoder().encodeToString(sha1)
        val urlEncoded = URLEncoder.encode(base64, Charsets.UTF_8.name())
        return SigningFingerprint(
            sha1ColonHex = colonHex,
            msalSignatureHash = base64,
            msalSignatureHashUrlEncoded = urlEncoded,
        )
    }

    private fun readSigningFingerprint(context: Context): SigningFingerprint? {
        return runCatching {
            val pm = context.packageManager
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            }
            val signingInfo = pkgInfo.signingInfo ?: return null
            val sig = if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners.firstOrNull()
            } else {
                signingInfo.signingCertificateHistory.firstOrNull()
            } ?: return null

            val sha1 = MessageDigest.getInstance("SHA-1").digest(sig.toByteArray())
            val colonHex = sha1.joinToString(":") { "%02X".format(it) }
            val base64 = Base64.encodeToString(sha1, Base64.NO_WRAP)
            val urlEncoded = URLEncoder.encode(base64, Charsets.UTF_8.name())
            SigningFingerprint(
                sha1ColonHex = colonHex,
                msalSignatureHash = base64,
                msalSignatureHashUrlEncoded = urlEncoded,
            )
        }.onFailure {
            Log.w(DEFAULT_LOG_TAG, "Unable to read APK signing certificate: ${it.message}")
        }.getOrNull()
    }

    private fun extractOneDriveRedirectUri(rawJson: String?): String? {
        if (rawJson.isNullOrBlank()) return null
        return runCatching {
            JsonParser.parseString(rawJson).asJsonObject
                .get("redirect_uri")?.asString?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    private fun isMsalRedirectDeclaredInManifest(context: Context, redirectUri: String): Boolean {
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, redirectUri.toUri()).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addCategory(Intent.CATEGORY_BROWSABLE)
                `package` = context.packageName
            }
            val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
            matches.any { it.activityInfo?.name?.contains("BrowserTabActivity") == true }
        }.getOrDefault(true)
    }

    private fun isConcreteCredentialValue(value: String): Boolean {
        if (value.isBlank()) return false
        val upper = value.uppercase()
        return !upper.contains("YOUR_") &&
            !upper.contains("PLACEHOLDER") &&
            !upper.contains("REPLACE_ME") &&
            !upper.contains("CHANGEME")
    }

    private fun abbreviateClientId(clientId: String): String {
        if (clientId.length <= 16) return clientId.ifBlank { "<empty>" }
        return "${clientId.take(10)}...${clientId.takeLast(8)}"
    }

    @SuppressLint("DiscouragedApi")
    private fun readMsalConfigRawResource(context: Context): String? {
        val resId = context.resources.getIdentifier(
            "auth_config_single_account",
            "raw",
            context.packageName,
        )
        if (resId == 0) return null
        return runCatching {
            context.resources.openRawResource(resId).bufferedReader().use { it.readText() }
        }.getOrNull()
    }
}
