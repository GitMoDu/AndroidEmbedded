package com.dogecoding.android_embedded.sample.optical

import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.dogecoding.android_embedded.inertia.components.date_time.TextDate
import com.dogecoding.android_embedded.sample.R
import com.dogecoding.android_embedded.sample.databinding.ActivityOpticalTransmitterBinding
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.Locale

/**
 * Showcases transmitting generic `Inertia::Components::OpticalOutput` v1 Layer 1 frames using
 * the phone's rear camera flash (Camera2 Torch API) in 1-Lane monochrome (`0x00`, 16 bps)
 * Discovery v1 Direct-NRZ 4B/5B mode.
 *
 * Pair with a second phone running [OpticalScannerActivity] to verify end-to-end phone-to-phone
 * optical packet transfer without external embedded LED hardware.
 */
class OpticalTransmitterActivity : AppCompatActivity() {

    private enum class PayloadMode {
        TEXT,
        ODOMETRY,
        HEX,
    }

    private lateinit var binding: ActivityOpticalTransmitterBinding
    private lateinit var transmitter: OpticalFlashTransmitter

    private var payloadMode: PayloadMode = PayloadMode.TEXT
    private var currentWaveform: OpticalBurstWaveform? = null
    private var lastLampHigh: Boolean? = null
    private var isUpdatingStrengthBar: Boolean = false
    private var suppressTextWatcher: Boolean = false
    private var isFullscreen: Boolean = false
    private var autoStartedForFullscreen: Boolean = false
    private var savedBrightness: Float = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE

    private val fullscreenBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            exitFullscreen()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        savedBrightness = window.attributes.screenBrightness
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        binding = ActivityOpticalTransmitterBinding.inflate(layoutInflater)
        setContentView(binding.root)

        onBackPressedDispatcher.addCallback(this, fullscreenBackCallback)

        transmitter = OpticalFlashTransmitter(this)

        applyInsets()
        setupControls()
        observeState()

        // Start on Quick Ping so the first transmission is snappy (~3.85 s).
        applyQuickPingPreset()
    }

    override fun onStop() {
        // Never leave the flashlight blinking or stuck ON when backgrounded.
        exitFullscreen(stopIfAutoStarted = false)
        transmitter.stop()
        super.onStop()
    }

    override fun onDestroy() {
        transmitter.shutdown()
        super.onDestroy()
    }

    private fun applyInsets() {
        val topPad = binding.topBar.paddingTop
        val scrollBottomPad = binding.scrollView.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.normalContent) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomInset = maxOf(bars.bottom, ime.bottom)
            binding.topBar.setPadding(
                binding.topBar.paddingLeft,
                topPad + bars.top,
                binding.topBar.paddingRight,
                binding.topBar.paddingBottom,
            )
            binding.scrollView.setPadding(
                binding.scrollView.paddingLeft,
                binding.scrollView.paddingTop,
                binding.scrollView.paddingRight,
                scrollBottomPad + bottomInset,
            )
            insets
        }
    }

    private fun setupControls() {
        binding.backButton.setOnClickListener { finish() }

        binding.transmitButton.setOnClickListener {
            if (transmitter.state.value.isTransmitting) {
                transmitter.stop()
            } else {
                startTransmissionFromUi()
            }
        }

        binding.fullscreenButton.setOnClickListener { enterFullscreenMode() }
        binding.fullscreenOverlay.setOnClickListener { exitFullscreen() }

        binding.loopSwitch.setOnCheckedChangeListener { _, isChecked ->
            transmitter.setLooping(isChecked)
        }

        binding.physicalFlashSwitch.setOnCheckedChangeListener { _, isChecked ->
            transmitter.setUsePhysicalFlash(isChecked)
        }

        binding.strengthSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || isUpdatingStrengthBar) return
                transmitter.setTorchStrengthLevel(progress + 1)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.presetPingButton.setOnClickListener { applyQuickPingPreset() }
        binding.presetOdometryButton.setOnClickListener { applyOdometryPreset() }
        binding.presetHexButton.setOnClickListener { applyHexPreset() }

        binding.payloadModeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            payloadMode = when (checkedId) {
                R.id.modeTextButton -> PayloadMode.TEXT
                R.id.modeOdometryButton -> PayloadMode.ODOMETRY
                R.id.modeHexButton -> PayloadMode.HEX
                else -> PayloadMode.TEXT
            }
            updatePayloadFieldVisibility()
            rebuildWaveformAndPreview()
        }

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!suppressTextWatcher) {
                    rebuildWaveformAndPreview()
                }
            }
        }

        listOf(
            binding.bootCountInput,
            binding.uptimeInput,
            binding.customPayloadInput,
        ).forEach { it.addTextChangedListener(watcher) }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                transmitter.state.collect { state ->
                    renderTransmitterState(state)
                }
            }
        }
    }

    private fun startTransmissionFromUi(): Boolean {
        val waveform = rebuildWaveformAndPreview() ?: return false
        val haptic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.KEYBOARD_TAP
        }
        binding.root.performHapticFeedback(haptic)
        transmitter.start(
            waveform = waveform,
            loop = binding.loopSwitch.isChecked,
        )
        return true
    }

    private fun enterFullscreenMode() {
        if (isFullscreen) return
        if (!transmitter.state.value.isTransmitting) {
            if (!startTransmissionFromUi()) return
            autoStartedForFullscreen = true
        } else {
            autoStartedForFullscreen = false
        }

        isFullscreen = true
        fullscreenBackCallback.isEnabled = true
        binding.normalContent.visibility = View.GONE
        binding.fullscreenOverlay.visibility = View.VISIBLE
        updateFullscreenLamp(transmitter.state.value.lampHigh)

        setScreenBrightness(1.0f)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        Toast.makeText(this, R.string.tx_fullscreen_exit_hint, Toast.LENGTH_SHORT).show()
    }

    private fun exitFullscreen(stopIfAutoStarted: Boolean = true) {
        if (!isFullscreen) return
        isFullscreen = false
        fullscreenBackCallback.isEnabled = false
        binding.fullscreenOverlay.visibility = View.GONE
        binding.normalContent.visibility = View.VISIBLE

        setScreenBrightness(savedBrightness)
        WindowCompat.getInsetsController(window, window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())

        if (stopIfAutoStarted && autoStartedForFullscreen && transmitter.state.value.isTransmitting) {
            transmitter.stop()
        }
        autoStartedForFullscreen = false
    }

    private fun updateFullscreenLamp(lampHigh: Boolean) {
        if (lampHigh) {
            binding.fullscreenLampView.setBackgroundResource(R.drawable.bg_optical_lamp_pure_on)
        } else {
            binding.fullscreenLampView.background = null
        }
    }

    private fun setScreenBrightness(value: Float) {
        val params = window.attributes
        params.screenBrightness = value
        window.attributes = params
    }

    private fun renderTransmitterState(s: FlashTransmitterState) {
        if (lastLampHigh != s.lampHigh) {
            lastLampHigh = s.lampHigh
            binding.lampIndicator.setBackgroundResource(
                if (s.lampHigh) R.drawable.bg_optical_lamp_on else R.drawable.bg_optical_lamp_off,
            )
            updateFullscreenLamp(s.lampHigh)
        }

        binding.phaseStatusText.text = if (s.isTransmitting) {
            val secElapsed = s.elapsedMs / 1000f
            val secTotal = s.totalDurationMs / 1000f
            String.format(
                Locale.US,
                "%s • %.1fs / %.1fs • bursts=%d",
                s.phase.label,
                secElapsed,
                secTotal,
                s.burstsCompleted,
            )
        } else if (s.burstsCompleted > 0) {
            String.format(Locale.US, "IDLE • Completed %d burst(s)", s.burstsCompleted)
        } else {
            getString(R.string.tx_status_idle)
        }

        binding.hardwareStatusText.text = when {
            !s.hasPhysicalFlash -> "No flash hardware detected — on-screen lamp preview only"
            !s.usePhysicalFlash -> "Rear Flash muted — on-screen lamp preview only"
            !s.torchAvailable -> "Rear Flash (cam ${s.flashCameraId}) • Unavailable"
            s.torchStrengthSupported -> String.format(
                Locale.US,
                "Rear Flash (cam %s) • Strength %d/%d",
                s.flashCameraId,
                s.torchStrengthLevel,
                s.torchStrengthMaxLevel,
            )
            else -> "Rear Flash (cam ${s.flashCameraId}) • Ready"
        }

        binding.timingTelemetryText.text = if (s.isTransmitting || s.burstsCompleted > 0) {
            String.format(
                Locale.US,
                "cell %d/%d • jitter %.2f ms (max %.2f ms) • HAL %.1f ms",
                s.currentCellIndex,
                s.totalCells,
                s.lastTransitionErrorMs,
                s.maxTransitionJitterMs,
                s.lastHalCallMs,
            )
        } else {
            "20 Hz (50 ms/cell) • Discovery v1 (12 cells) + 100 ms guard + Direct-NRZ 4B/5B + T"
        }

        binding.burstProgressBar.progress = (s.progressFraction * 1000f).toInt().coerceIn(0, 1000)

        if (s.errorMessage != null) {
            binding.errorBannerText.visibility = View.VISIBLE
            binding.errorBannerText.text = s.errorMessage
        } else {
            binding.errorBannerText.visibility = View.GONE
        }

        binding.physicalFlashSwitch.isEnabled = s.hasPhysicalFlash
        if (binding.physicalFlashSwitch.isChecked != s.usePhysicalFlash) {
            binding.physicalFlashSwitch.isChecked = s.usePhysicalFlash
        }

        if (s.torchStrengthSupported && s.hasPhysicalFlash) {
            binding.strengthRow.visibility = View.VISIBLE
            binding.strengthLabelText.text = String.format(
                Locale.US,
                "Flash %d/%d",
                s.torchStrengthLevel,
                s.torchStrengthMaxLevel,
            )
            val maxProgress = (s.torchStrengthMaxLevel - 1).coerceAtLeast(0)
            if (binding.strengthSeekBar.max != maxProgress) {
                binding.strengthSeekBar.max = maxProgress
            }
            val desiredProgress = (s.torchStrengthLevel - 1).coerceIn(0, maxProgress)
            if (binding.strengthSeekBar.progress != desiredProgress) {
                isUpdatingStrengthBar = true
                binding.strengthSeekBar.progress = desiredProgress
                isUpdatingStrengthBar = false
            }
        } else {
            binding.strengthRow.visibility = View.GONE
        }

        binding.transmitButton.text = getString(
            if (s.isTransmitting) R.string.tx_stop else R.string.tx_start,
        )
        val canStartOrActive = s.isTransmitting || currentWaveform != null
        binding.transmitButton.isEnabled = canStartOrActive
        binding.fullscreenButton.isEnabled = canStartOrActive

        setComposerInputsEnabled(!s.isTransmitting)
    }

    private fun setComposerInputsEnabled(enabled: Boolean) {
        binding.presetPingButton.isEnabled = enabled
        binding.presetOdometryButton.isEnabled = enabled
        binding.presetHexButton.isEnabled = enabled
        binding.payloadModeGroup.isEnabled = enabled
        binding.modeTextButton.isEnabled = enabled
        binding.modeOdometryButton.isEnabled = enabled
        binding.modeHexButton.isEnabled = enabled
        binding.bootCountInput.isEnabled = enabled
        binding.uptimeInput.isEnabled = enabled
        binding.customPayloadInput.isEnabled = enabled
    }

    private fun applyQuickPingPreset() {
        populateFields(
            mode = PayloadMode.TEXT,
            customPayload = "PING",
        )
    }

    private fun applyOdometryPreset() {
        populateFields(
            mode = PayloadMode.ODOMETRY,
            bootCount = "42",
            uptimeSec = "3600",
        )
    }

    private fun applyHexPreset() {
        populateFields(
            mode = PayloadMode.HEX,
            customPayload = "DE AD BE EF CA FE 12 34",
        )
    }

    private fun populateFields(
        mode: PayloadMode,
        bootCount: String = "1",
        uptimeSec: String = "120",
        customPayload: String = "",
    ) {
        suppressTextWatcher = true
        binding.bootCountInput.setText(bootCount)
        binding.uptimeInput.setText(uptimeSec)
        binding.customPayloadInput.setText(customPayload)
        payloadMode = mode
        binding.payloadModeGroup.check(
            when (mode) {
                PayloadMode.TEXT -> R.id.modeTextButton
                PayloadMode.ODOMETRY -> R.id.modeOdometryButton
                PayloadMode.HEX -> R.id.modeHexButton
            },
        )
        updatePayloadFieldVisibility()
        suppressTextWatcher = false
        rebuildWaveformAndPreview()
    }

    private fun updatePayloadFieldVisibility() {
        binding.odometryFieldsRow.visibility =
            if (payloadMode == PayloadMode.ODOMETRY) View.VISIBLE else View.GONE
        binding.customPayloadLayout.visibility =
            if (payloadMode == PayloadMode.TEXT || payloadMode == PayloadMode.HEX) View.VISIBLE else View.GONE
        if (payloadMode == PayloadMode.TEXT) {
            binding.customPayloadLayout.hint = getString(R.string.tx_field_payload_text)
        } else if (payloadMode == PayloadMode.HEX) {
            binding.customPayloadLayout.hint = getString(R.string.tx_field_payload_hex)
        }
    }

    private fun rebuildWaveformAndPreview(): OpticalBurstWaveform? {
        val result = tryBuildWaveform()
        return result.fold(
            onSuccess = { waveform ->
                currentWaveform = waveform
                binding.validationErrorText.visibility = View.GONE
                val transitions = waveform.coalescedTransitions().size
                binding.wireSummaryText.text = String.format(
                    Locale.US,
                    "Wire: %d B (%d B payload + 2 B F16) • %d cells (%d edges) • %.2fs/burst",
                    waveform.wireBytes.size,
                    (waveform.wireBytes.size - 2).coerceAtLeast(0),
                    waveform.totalCells,
                    transitions,
                    waveform.totalDurationMs / 1000f,
                )
                binding.wireHexText.text = OpticalBurstEncoder.formatHex(waveform.wireBytes)
                binding.transmitButton.isEnabled = true
                binding.fullscreenButton.isEnabled = true
                waveform
            },
            onFailure = { error ->
                currentWaveform = null
                binding.validationErrorText.visibility = View.VISIBLE
                binding.validationErrorText.text = error.message ?: "Invalid payload"
                binding.wireSummaryText.text = getString(R.string.tx_invalid_packet)
                binding.wireHexText.text = ""
                if (!transmitter.state.value.isTransmitting) {
                    binding.transmitButton.isEnabled = false
                    binding.fullscreenButton.isEnabled = false
                }
                null
            },
        )
    }

    private fun tryBuildWaveform(): Result<OpticalBurstWaveform> = runCatching {
        val payloadBytes = when (payloadMode) {
            PayloadMode.TEXT -> {
                binding.customPayloadInput.text?.toString().orEmpty().toByteArray(Charsets.UTF_8)
            }
            PayloadMode.ODOMETRY -> {
                val bootCount = binding.bootCountInput.text?.toString().orEmpty().trim()
                    .toULongOrNull()
                    ?: throw IllegalArgumentException("Boot Counter must be an unsigned integer")
                val uptimeSec = binding.uptimeInput.text?.toString().orEmpty().trim()
                    .toULongOrNull()
                    ?: throw IllegalArgumentException("Uptime must be an unsigned integer")
                val cal = Calendar.getInstance()
                val today = TextDate(
                    year = cal.get(Calendar.YEAR),
                    month = cal.get(Calendar.MONTH) + 1,
                    day = cal.get(Calendar.DAY_OF_MONTH),
                )
                OpticalBurstEncoder.buildOdometryRecordBytes(
                    startDate = today,
                    bootCounter = bootCount,
                    upTimeSeconds = uptimeSec,
                )
            }
            PayloadMode.HEX -> {
                OpticalBurstEncoder.parseHexBytes(binding.customPayloadInput.text?.toString().orEmpty())
                    ?: throw IllegalArgumentException("Payload hex must contain an even number of valid hex digits")
            }
        }

        val wireBytes = OpticalBurstEncoder.buildValidatedFrame(payloadBytes)
        OpticalBurstEncoder.encodeMonochromeBurst(wireBytes)
    }
}
