package com.dogecoding.android_embedded.sample.cloud

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.dogecoding.android_components.cloud.preferences.CloudPreferences
import com.dogecoding.android_components.cloud.storage.CloudStorageUsage
import com.dogecoding.android_components.cloud.view.CloudStatusView
import com.dogecoding.android_embedded.sample.R
import com.dogecoding.android_embedded.sample.databinding.ActivityCloudDemoBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Cloud Sync Status (`GDrive` / `OneDrive`) & Configuration Assistant demo.
 *
 * Includes:
 * 1. Out-of-the-box interactive [CloudStatusView] state & animation preview (`DISABLED`,
 *    `ENABLED`, `UPLOADING`, sync count badge).
 * 2. Live runtime configuration diagnostics for `google-services.json`,
 *    `auth_config_single_account.json`, and MSAL `BrowserTabActivity` manifest entries,
 *    plus automatic on-app signing fingerprints (SHA-1 & Base64) and copyable config templates.
 * 3. Live Google Drive / OneDrive sign-in & quota inspection via [SampleCloudViewModel].
 */
class CloudDemoActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCloudDemoBinding
    private val viewModel: SampleCloudViewModel by viewModels()

    private lateinit var diagnostics: CloudConfigDiagnostics
    private var previewCount: Int = 0
    private var previewSimJob: Job? = null
    private var isSetupGuideExpanded: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityCloudDemoBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val baseLeft = binding.rootLayout.paddingLeft
        val baseTop = binding.rootLayout.paddingTop
        val baseRight = binding.rootLayout.paddingRight
        val baseBottom = binding.rootLayout.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootLayout) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom,
            )
            insets
        }

        diagnostics = CloudConfigInspector.inspect(this)
        isSetupGuideExpanded = !diagnostics.googleDrive.isReady || !diagnostics.oneDrive.isReady

        setupStatusPreview()
        populateDiagnosticsAndGuide()
        setupLiveAccountControls()
        observeViewModel()
    }

    override fun onDestroy() {
        super.onDestroy()
        previewSimJob?.cancel()
    }

    private fun setupStatusPreview() {
        binding.backButton.setOnClickListener { finish() }

        updatePreviewState(CloudStatusView.CloudStatus.DISABLED, 0)

        binding.btnStateDisabled.setOnClickListener {
            previewSimJob?.cancel()
            updatePreviewState(CloudStatusView.CloudStatus.DISABLED, 0)
        }
        binding.btnStateSynced.setOnClickListener {
            previewSimJob?.cancel()
            updatePreviewState(CloudStatusView.CloudStatus.ENABLED, 0)
        }
        binding.btnStateUnsynced.setOnClickListener {
            previewSimJob?.cancel()
            val count = if (previewCount <= 0) 3 else previewCount
            updatePreviewState(CloudStatusView.CloudStatus.ENABLED, count)
        }
        binding.btnStateUploading.setOnClickListener {
            previewSimJob?.cancel()
            val count = if (previewCount <= 0) 5 else previewCount
            updatePreviewState(CloudStatusView.CloudStatus.UPLOADING, count)
        }

        binding.btnCountMinus.setOnClickListener {
            previewSimJob?.cancel()
            previewCount = (previewCount - 1).coerceAtLeast(0)
            binding.cloudStatusPreview.setSyncCount(previewCount)
            binding.previewCountLabel.text = getString(R.string.cloud_pending_count, previewCount)
        }
        binding.btnCountPlus.setOnClickListener {
            previewSimJob?.cancel()
            previewCount = (previewCount + 1).coerceAtMost(1200)
            binding.cloudStatusPreview.setSyncCount(previewCount)
            binding.previewCountLabel.text = getString(R.string.cloud_pending_count, previewCount)
        }

        binding.btnSimulateBatch.setOnClickListener {
            previewSimJob?.cancel()
            previewSimJob = lifecycleScope.launch {
                var remaining = 5
                updatePreviewState(CloudStatusView.CloudStatus.UPLOADING, remaining)
                while (remaining > 0) {
                    delay(650L)
                    remaining--
                    previewCount = remaining
                    binding.cloudStatusPreview.setSyncCount(remaining)
                    binding.previewCountLabel.text = getString(R.string.cloud_pending_count, remaining)
                }
                delay(250L)
                updatePreviewState(CloudStatusView.CloudStatus.ENABLED, 0)
            }
        }
    }

    private fun updatePreviewState(status: CloudStatusView.CloudStatus, count: Int) {
        previewCount = count
        binding.cloudStatusPreview.setStatus(status, animate = true)
        binding.cloudStatusPreview.setSyncCount(count)
        binding.previewCountLabel.text = getString(R.string.cloud_pending_count, count)
        binding.previewStatusLabel.text = when {
            status == CloudStatusView.CloudStatus.DISABLED -> "DISABLED (pulsing forbidden)"
            status == CloudStatusView.CloudStatus.UPLOADING -> "UPLOADING ($count pending)"
            count > 0 -> "ENABLED • UNSYNCED ($count pending)"
            else -> "ENABLED • SYNCED (checkmark)"
        }
    }

    private fun populateDiagnosticsAndGuide() {
        applyBadge(binding.googleConfigBadge, diagnostics.googleDrive.status)
        binding.googleConfigSummary.text = diagnostics.googleDrive.summary
        binding.googleConfigDetail.text = diagnostics.googleDrive.detail

        applyBadge(binding.oneDriveConfigBadge, diagnostics.oneDrive.status)
        binding.oneDriveConfigSummary.text = diagnostics.oneDrive.summary
        binding.oneDriveConfigDetail.text = diagnostics.oneDrive.detail

        val sha1 = diagnostics.sha1Hex ?: "(unavailable)"
        val b64 = diagnostics.msalSignatureBase64 ?: "(unavailable)"
        binding.signingInfoText.text = String.format(
            Locale.US,
            "Package: %s\nSHA-1 (Google Cloud): %s\nMSAL Base64 Hash: %s",
            diagnostics.packageName,
            sha1,
            b64,
        )

        binding.copySha1Button.isEnabled = diagnostics.sha1Hex != null
        binding.copySha1Button.setOnClickListener {
            diagnostics.sha1Hex?.let { copyToClipboard("App SHA-1", it) }
        }
        binding.copyBase64Button.isEnabled = diagnostics.msalSignatureBase64 != null
        binding.copyBase64Button.setOnClickListener {
            diagnostics.msalSignatureBase64?.let { copyToClipboard("MSAL Base64 Hash", it) }
        }

        // Populate copyable on-app setup guide text
        val googleTemplate = CloudConfigInspector.buildGoogleTemplate()
        val oneDriveTemplate = CloudConfigInspector.buildOneDriveTemplate(
            diagnostics.packageName,
            diagnostics.msalSignatureBase64,
        )
        val manifestSnippet = CloudConfigInspector.buildMsalManifestSnippet(
            diagnostics.packageName,
            diagnostics.msalSignatureBase64,
        )

        binding.googleGuideText.text = getString(
            R.string.cloud_guide_google_body,
            CloudConfigInspector.GOOGLE_ASSET_PATH,
            diagnostics.packageName,
            sha1,
            googleTemplate,
        )
        binding.oneDriveGuideText.text = getString(
            R.string.cloud_guide_onedrive_body,
            CloudConfigInspector.ONEDRIVE_RAW_PATH,
            CloudConfigInspector.MANIFEST_PATH,
            diagnostics.packageName,
            b64,
            oneDriveTemplate,
            manifestSnippet,
        )

        binding.copyGoogleTemplateButton.setOnClickListener {
            copyToClipboard("google-services.json", googleTemplate)
        }
        binding.copyOneDriveTemplateButton.setOnClickListener {
            copyToClipboard("auth_config_single_account.json", oneDriveTemplate)
        }
        binding.copyManifestSnippetButton.setOnClickListener {
            copyToClipboard("MSAL BrowserTabActivity", manifestSnippet)
        }

        updateSetupGuideVisibility()
        binding.toggleGuideButton.setOnClickListener {
            isSetupGuideExpanded = !isSetupGuideExpanded
            updateSetupGuideVisibility()
        }
    }

    private fun updateSetupGuideVisibility() {
        binding.setupGuideContainer.visibility = if (isSetupGuideExpanded) View.VISIBLE else View.GONE
        binding.toggleGuideButton.text = getString(
            if (isSetupGuideExpanded) R.string.cloud_hide_setup_guide else R.string.cloud_show_setup_guide,
        )
    }

    private fun applyBadge(view: TextView, status: ConfigStatus) {
        view.text = status.badgeLabel
        val colorRes = when (status) {
            ConfigStatus.CONFIGURED -> R.color.sample_accent_ok
            ConfigStatus.PLACEHOLDER -> R.color.sample_accent_warn
            ConfigStatus.MISSING, ConfigStatus.INVALID -> R.color.sample_accent_err
        }
        view.setTextColor(getColor(colorRes))
    }

    private fun setupLiveAccountControls() {
        binding.btnSignInGoogle.setOnClickListener {
            if (!diagnostics.googleDrive.isReady) {
                showMissingConfigDialog(diagnostics.googleDrive) {
                    viewModel.loginGoogle(this)
                }
            } else {
                viewModel.loginGoogle(this)
            }
        }

        binding.btnSignInOneDrive.setOnClickListener {
            if (!diagnostics.oneDrive.isReady) {
                showMissingConfigDialog(diagnostics.oneDrive) {
                    viewModel.loginOneDrive(this)
                }
            } else {
                viewModel.loginOneDrive(this)
            }
        }

        binding.btnRefreshStorage.setOnClickListener {
            viewModel.refreshStorageUsage()
        }

        binding.btnSignOut.setOnClickListener {
            viewModel.logoutCloud(this)
        }
    }

    private fun showMissingConfigDialog(report: ProviderConfigReport, onProceedAnyway: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.cloud_missing_config_dialog_title, report.providerName))
            .setMessage(
                "${report.summary}\n\n${report.detail}\n\n" +
                    "Target file:\n${report.targetFilePath}\n\n" +
                    "Expand the Setup Guide card below for ready-to-copy JSON templates and your app's signing hash.",
            )
            .setPositiveButton(R.string.cloud_open_setup_guide) { _, _ ->
                isSetupGuideExpanded = true
                updateSetupGuideVisibility()
            }
            .setNeutralButton(R.string.cloud_try_anyway) { _, _ ->
                onProceedAnyway()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun observeViewModel() {
        viewModel.cloudProvider.onEach { updateAccountSummary() }.launchIn(lifecycleScope)
        viewModel.cloudUsername.onEach { updateAccountSummary() }.launchIn(lifecycleScope)
        viewModel.cloudPath.onEach { updateAccountSummary() }.launchIn(lifecycleScope)
        viewModel.isLoggingIn.onEach { loggingIn ->
            binding.btnSignInGoogle.isEnabled = !loggingIn
            binding.btnSignInOneDrive.isEnabled = !loggingIn
        }.launchIn(lifecycleScope)

        viewModel.storageUsage.onEach { usage ->
            renderStorageUsage(usage)
        }.launchIn(lifecycleScope)

        viewModel.isLoadingStorage.onEach { loading ->
            binding.btnRefreshStorage.isEnabled = !loading &&
                viewModel.cloudProvider.value != CloudPreferences.PROVIDER_NONE
        }.launchIn(lifecycleScope)

        viewModel.errorEvents.onEach { msg ->
            binding.cloudEventLogText.text = getString(R.string.cloud_event_error, msg)
            binding.cloudEventLogText.setTextColor(getColor(R.color.sample_accent_err))
        }.launchIn(lifecycleScope)

        viewModel.successEvents.onEach { msg ->
            binding.cloudEventLogText.text = getString(R.string.cloud_event_ok, msg)
            binding.cloudEventLogText.setTextColor(getColor(R.color.sample_accent_ok))
        }.launchIn(lifecycleScope)
    }

    private fun updateAccountSummary() {
        val provider = viewModel.cloudProvider.value
        val user = viewModel.cloudUsername.value
        val path = viewModel.cloudPath.value
        val signedIn = provider != CloudPreferences.PROVIDER_NONE

        binding.btnSignOut.isEnabled = signedIn
        binding.btnRefreshStorage.isEnabled = signedIn && !viewModel.isLoadingStorage.value

        binding.liveAccountText.text = if (!signedIn) {
            getString(R.string.cloud_not_signed_in)
        } else {
            String.format(
                Locale.US,
                "Provider: %s\nAccount: %s\nRemote Folder: %s",
                provider,
                user ?: "(unknown)",
                path ?: viewModel.getRootName(),
            )
        }
    }

    private fun renderStorageUsage(usage: CloudStorageUsage?) {
        if (usage == null) {
            binding.storageUsageText.text = getString(R.string.cloud_storage_empty)
            return
        }
        val sb = StringBuilder()
        sb.append(
            String.format(
                Locale.US,
                "App Folders: %d files (%.1f KB)",
                usage.fileCount,
                usage.usedBytes / 1024.0,
            ),
        )
        for (folder in usage.folderBreakdown) {
            sb.append(
                String.format(
                    Locale.US,
                    "\n  • %s: %d files (%.1f KB)",
                    folder.name,
                    folder.fileCount,
                    folder.usedBytes / 1024.0,
                ),
            )
        }
        val acctUsed = usage.totalAccountUsedBytes
        val acctLimit = usage.totalAccountLimitBytes
        if (acctUsed != null && acctLimit != null && acctLimit > 0L) {
            sb.append(
                String.format(
                    Locale.US,
                    "\nAccount Quota: %.2f GB / %.2f GB",
                    acctUsed / 1_073_741_824.0,
                    acctLimit / 1_073_741_824.0,
                ),
            )
        }
        binding.storageUsageText.text = sb.toString()
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, getString(R.string.cloud_copied_toast, label), Toast.LENGTH_SHORT).show()
    }
}
