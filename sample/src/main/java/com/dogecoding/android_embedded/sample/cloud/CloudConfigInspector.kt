package com.dogecoding.android_embedded.sample.cloud

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Base64
import androidx.core.net.toUri
import java.security.MessageDigest
import java.util.Locale

enum class ConfigStatus(val badgeLabel: String) {
    CONFIGURED("CONFIGURED"),
    PLACEHOLDER("PLACEHOLDER"),
    MISSING("MISSING"),
    INVALID("INVALID"),
}

data class ProviderConfigReport(
    val providerName: String,
    val status: ConfigStatus,
    val summary: String,
    val detail: String,
    val targetFilePath: String,
) {
    val isReady: Boolean
        get() = status == ConfigStatus.CONFIGURED
}

data class CloudConfigDiagnostics(
    val packageName: String,
    val sha1Hex: String?,
    val msalSignatureBase64: String?,
    val googleDrive: ProviderConfigReport,
    val oneDrive: ProviderConfigReport,
    val oneDriveManifestReady: Boolean,
)

/**
 * Inspects runtime cloud configuration files (`assets/google-services.json`,
 * `res/raw/auth_config_single_account.json`, and merged MSAL `BrowserTabActivity` manifest
 * intent-filter) so the sample app can display clear, actionable on-app setup instructions
 * whenever credentials are missing or still set to library placeholders.
 */
object CloudConfigInspector {

    const val GOOGLE_ASSET_PATH = "sample/src/main/assets/google-services.json"
    const val ONEDRIVE_RAW_PATH = "sample/src/main/res/raw/auth_config_single_account.json"
    const val MANIFEST_PATH = "sample/src/main/AndroidManifest.xml"

    private val CLIENT_ID_REGEX = Regex(""""client_id"\s*:\s*"([^"]*)"""")
    private val REDIRECT_URI_REGEX = Regex(""""redirect_uri"\s*:\s*"([^"]*)"""")

    @SuppressLint("DiscouragedApi")
    fun inspect(context: Context): CloudConfigDiagnostics {
        val pkg = context.packageName
        val (sha1Hex, base64Hash) = readSigningFingerprints(context)

        val googleJson = runCatching {
            context.assets.open("google-services.json").bufferedReader().use { it.readText() }
        }.getOrNull()
        val googleReport = inspectGoogleServicesJson(googleJson)

        val rawResId = context.resources.getIdentifier("auth_config_single_account", "raw", pkg)
        val oneDriveJson = if (rawResId != 0) {
            runCatching {
                context.resources.openRawResource(rawResId).bufferedReader().use { it.readText() }
            }.getOrNull()
        } else {
            null
        }
        val manifestReady = isMsalBrowserTabActivityRegistered(context, pkg, base64Hash)
        val oneDriveReport = inspectOneDriveAuthJson(
            rawJson = oneDriveJson,
            packageName = pkg,
            manifestReady = manifestReady,
        )

        return CloudConfigDiagnostics(
            packageName = pkg,
            sha1Hex = sha1Hex,
            msalSignatureBase64 = base64Hash,
            googleDrive = googleReport,
            oneDrive = oneDriveReport,
            oneDriveManifestReady = manifestReady,
        )
    }

    /**
     * Pure-Kotlin validator for `assets/google-services.json`.
     */
    fun inspectGoogleServicesJson(rawJson: String?): ProviderConfigReport {
        if (rawJson.isNullOrBlank()) {
            return ProviderConfigReport(
                providerName = "Google Drive",
                status = ConfigStatus.MISSING,
                summary = "Missing assets/google-services.json",
                detail = "Create $GOOGLE_ASSET_PATH with your Web OAuth 2.0 client_id from Google Cloud Console.",
                targetFilePath = GOOGLE_ASSET_PATH,
            )
        }
        val clientId = CLIENT_ID_REGEX.find(rawJson)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (clientId.isEmpty()) {
            return ProviderConfigReport(
                providerName = "Google Drive",
                status = ConfigStatus.INVALID,
                summary = "Missing client_id field in google-services.json",
                detail = "Expected {\"web\":{\"client_id\":\"...apps.googleusercontent.com\"}} in $GOOGLE_ASSET_PATH.",
                targetFilePath = GOOGLE_ASSET_PATH,
            )
        }
        if (clientId.contains("YOUR_GOOGLE_CLIENT_ID", ignoreCase = true) ||
            clientId.contains("YOUR_CLIENT_ID", ignoreCase = true)
        ) {
            return ProviderConfigReport(
                providerName = "Google Drive",
                status = ConfigStatus.PLACEHOLDER,
                summary = "Library placeholder client_id detected",
                detail = "The library ships a template google-services.json with \"$clientId\". " +
                    "Override it by creating $GOOGLE_ASSET_PATH with your real Web Client ID.",
                targetFilePath = GOOGLE_ASSET_PATH,
            )
        }
        return ProviderConfigReport(
            providerName = "Google Drive",
            status = ConfigStatus.CONFIGURED,
            summary = "Configured (${ellipsize(clientId, 34)})",
            detail = "OAuth client_id found in assets/google-services.json. Ensure Google Drive API is enabled " +
                "and an Android OAuth client matching this app's package + SHA-1 exists in the same GCP project.",
            targetFilePath = GOOGLE_ASSET_PATH,
        )
    }

    /**
     * Pure-Kotlin validator for `res/raw/auth_config_single_account.json`.
     */
    fun inspectOneDriveAuthJson(
        rawJson: String?,
        packageName: String,
        manifestReady: Boolean = true,
    ): ProviderConfigReport {
        if (rawJson.isNullOrBlank()) {
            return ProviderConfigReport(
                providerName = "Microsoft OneDrive (MSAL)",
                status = ConfigStatus.MISSING,
                summary = "Missing res/raw/auth_config_single_account.json",
                detail = "Create $ONEDRIVE_RAW_PATH from Microsoft Entra App Registration.",
                targetFilePath = ONEDRIVE_RAW_PATH,
            )
        }

        val clientId = CLIENT_ID_REGEX.find(rawJson)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val redirectUri = REDIRECT_URI_REGEX.find(rawJson)?.groupValues?.getOrNull(1)?.trim().orEmpty()

        if (clientId.isEmpty() || redirectUri.isEmpty()) {
            return ProviderConfigReport(
                providerName = "Microsoft OneDrive (MSAL)",
                status = ConfigStatus.INVALID,
                summary = "Missing client_id or redirect_uri",
                detail = "Check JSON syntax in $ONEDRIVE_RAW_PATH.",
                targetFilePath = ONEDRIVE_RAW_PATH,
            )
        }

        if (clientId.contains("YOUR_CLIENT_ID", ignoreCase = true) ||
            redirectUri.contains("YOUR_BASE64_HASH", ignoreCase = true) ||
            redirectUri.contains("com.domain.app", ignoreCase = true)
        ) {
            return ProviderConfigReport(
                providerName = "Microsoft OneDrive (MSAL)",
                status = ConfigStatus.PLACEHOLDER,
                summary = "Library placeholder MSAL config detected",
                detail = "The library ships a placeholder auth_config_single_account.json " +
                    "(client_id=\"$clientId\", redirect_uri=\"$redirectUri\"). " +
                    "Override it in $ONEDRIVE_RAW_PATH and add BrowserTabActivity to $MANIFEST_PATH.",
                targetFilePath = ONEDRIVE_RAW_PATH,
            )
        }

        val expectedPrefix = "msauth://$packageName/"
        if (!redirectUri.startsWith(expectedPrefix)) {
            return ProviderConfigReport(
                providerName = "Microsoft OneDrive (MSAL)",
                status = ConfigStatus.INVALID,
                summary = "redirect_uri package mismatch",
                detail = "redirect_uri is \"$redirectUri\" but this app's package is \"$packageName\". " +
                    "Expected \"$expectedPrefix<BASE64_HASH>\".",
                targetFilePath = ONEDRIVE_RAW_PATH,
            )
        }

        if (!manifestReady) {
            return ProviderConfigReport(
                providerName = "Microsoft OneDrive (MSAL)",
                status = ConfigStatus.INVALID,
                summary = "Missing BrowserTabActivity in AndroidManifest.xml",
                detail = "auth_config_single_account.json looks populated, but com.microsoft.identity.client.BrowserTabActivity " +
                    "with scheme=\"msauth\" and host=\"$packageName\" is not registered in $MANIFEST_PATH.",
                targetFilePath = MANIFEST_PATH,
            )
        }

        return ProviderConfigReport(
            providerName = "Microsoft OneDrive (MSAL)",
            status = ConfigStatus.CONFIGURED,
            summary = "Configured (${ellipsize(clientId, 28)})",
            detail = "MSAL JSON and BrowserTabActivity redirect intent-filter are ready for $packageName.",
            targetFilePath = ONEDRIVE_RAW_PATH,
        )
    }

    fun buildGoogleTemplate(): String = """
        {
          "web": {
            "client_id": "PASTE_YOUR_WEB_OAUTH_CLIENT_ID.apps.googleusercontent.com"
          }
        }
    """.trimIndent()

    fun buildOneDriveTemplate(packageName: String, base64Hash: String?): String {
        val hash = base64Hash ?: "YOUR_BASE64_SIGNATURE_HASH"
        return """
            {
              "client_id": "PASTE_YOUR_ENTRA_APPLICATION_CLIENT_ID",
              "authorization_user_agent": "DEFAULT",
              "account_mode": "SINGLE",
              "redirect_uri": "msauth://$packageName/$hash",
              "authorities": [
                {
                  "type": "AAD",
                  "audience": {
                    "type": "AzureADandPersonalMicrosoftAccount",
                    "tenant_id": "common"
                  },
                  "default": true
                }
              ]
            }
        """.trimIndent()
    }

    fun buildMsalManifestSnippet(packageName: String, base64Hash: String?): String {
        val hash = base64Hash ?: "YOUR_BASE64_SIGNATURE_HASH"
        return """
            <activity
                android:name="com.microsoft.identity.client.BrowserTabActivity"
                android:exported="true">
                <intent-filter>
                    <action android:name="android.intent.action.VIEW" />
                    <category android:name="android.intent.category.DEFAULT" />
                    <category android:name="android.intent.category.BROWSABLE" />
                    <data
                        android:scheme="msauth"
                        android:host="$packageName"
                        android:path="/$hash" />
                </intent-filter>
            </activity>
        """.trimIndent()
    }

    @Suppress("DEPRECATION")
    private fun readSigningFingerprints(context: Context): Pair<String?, String?> {
        return try {
            val pkgInfo = context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES,
            )
            val signingInfo = pkgInfo.signingInfo ?: return null to null
            val signatures = if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
            val cert = signatures?.firstOrNull() ?: return null to null
            val digest = MessageDigest.getInstance("SHA-1").digest(cert.toByteArray())
            val hex = digest.joinToString(":") { b -> String.format(Locale.US, "%02X", b.toInt() and 0xFF) }
            val b64 = Base64.encodeToString(digest, Base64.NO_WRAP)
            hex to b64
        } catch (_: Exception) {
            null to null
        }
    }

    @Suppress("DEPRECATION")
    private fun isMsalBrowserTabActivityRegistered(
        context: Context,
        packageName: String,
        base64Hash: String?,
    ): Boolean {
        val path = if (base64Hash != null) "/$base64Hash" else "/test"
        val intent = Intent(Intent.ACTION_VIEW, "msauth://$packageName$path".toUri())
        val resolved = context.packageManager.queryIntentActivities(intent, 0)
        return resolved.any { info ->
            info.activityInfo?.packageName == packageName &&
                info.activityInfo?.name == "com.microsoft.identity.client.BrowserTabActivity"
        }
    }

    private fun ellipsize(value: String, maxLen: Int): String =
        if (value.length <= maxLen) value else value.take(maxLen - 1) + "…"
}
