package com.dogecoding.android_embedded.sample.smokesignals.optical

import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.OpticalProfile
import com.dogecoding.android_embedded.sample.R
import com.dogecoding.android_embedded.sample.applySystemBarInsets
import com.dogecoding.android_embedded.sample.databinding.FragmentOpticalTransmitterBinding
import com.dogecoding.android_embedded.sample.navigateBack
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Unified `Inertia::Components::SmokeSignals::Optical` v1 Layer 1 transmitter (`0x00..0x0E`).
 *
 * Supports:
 * - **1-Lane Monochrome (`0x00`, 32 bps)** via rear Camera2 torch (with live on-screen mirror) or
 *   screen-only output.
 * - **Multi-Lane Monochrome (`0x00..0x06`, 1–64 lanes)** and **RGB Color-Laned (`0x08..0x0E`,
 *   1–64 regions, up to 6,144 bps)** driven directly on [OpticalStripView] via [Choreographer].
 *
 * Toggling RGB mode or selecting more than 1 region automatically disables physical rear flash
 * output since the camera torch is a single monochrome emitter.
 */
class OpticalTransmitterFragment : Fragment() {

    private enum class PayloadMode {
        TEXT,
        HEX,
    }

    private var _binding: FragmentOpticalTransmitterBinding? = null
    private val binding: FragmentOpticalTransmitterBinding
        get() = checkNotNull(_binding)

    private var flashTransmitter: OpticalFlashTransmitter? = null
    private val choreographer: Choreographer by lazy { Choreographer.getInstance() }

    private var selectedRgb: Boolean = false
    private var selectedRegions: Int = 1
    private var userWantsPhysicalFlash: Boolean = true
    private var payloadMode: PayloadMode = PayloadMode.HEX

    private var currentStripWaveform: OpticalScreenStripWaveform? = null
    private var currentFlashWaveform: OpticalBurstWaveform? = null

    private var isScreenTransmitting: Boolean = false
    private var activeScreenWaveform: OpticalScreenStripWaveform? = null
    private var screenBurstStartNs: Long = 0L
    private var screenCompletedBursts: Int = 0

    private var suppressTextWatcher: Boolean = false
    private var suppressFlashSwitchListener: Boolean = false
    private var isUpdatingStrengthBar: Boolean = false
    private var isFullscreen: Boolean = false
    private var autoStartedForFullscreen: Boolean = false
    private var savedBrightness: Float = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE

    private val fullscreenBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            exitFullscreen()
        }
    }

    private val screenFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isScreenTransmitting || _binding == null) return
            val waveform = activeScreenWaveform ?: return
            val elapsedNs = System.nanoTime() - screenBurstStartNs

            if (elapsedNs >= waveform.totalDurationNs) {
                if (binding.loopSwitch.isChecked) {
                    val cycleNs = waveform.totalDurationNs + INTER_BURST_PAUSE_NS
                    if (elapsedNs >= cycleNs) {
                        screenCompletedBursts++
                        screenBurstStartNs = System.nanoTime()
                        renderScreenFrame(waveform, 0L)
                    } else {
                        activeStripView().clearStrip(showIdleGuides = false)
                        binding.txPhaseText.text = getString(
                            R.string.tx_status_pause,
                            screenCompletedBursts + 1,
                        )
                        binding.txProgressBar.progress = 1000
                    }
                    choreographer.postFrameCallback(this)
                } else {
                    screenCompletedBursts++
                    stopActiveTransmission(completed = true)
                }
                return
            }

            renderScreenFrame(waveform, elapsedNs)
            choreographer.postFrameCallback(this)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val b = FragmentOpticalTransmitterBinding.inflate(inflater, container, false)
        _binding = b
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        savedBrightness = requireActivity().window.attributes.screenBrightness
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, fullscreenBackCallback)

        flashTransmitter = OpticalFlashTransmitter(requireContext())

        binding.topBar.applySystemBarInsets(applyBottom = false)
        binding.scrollView.applySystemBarInsets(applyTop = false, includeIme = true)

        setupControls()
        observeFlashState()

        // Default to 1-lane Monochrome with CFS telemetry preset so both flash & RGB toggle are ready.
        applyCfsPreset()
        updateProfileUi()
    }

    override fun onStop() {
        // Never leave the flashlight blinking or stuck ON when backgrounded or navigated away.
        exitFullscreen(stopIfAutoStarted = false)
        stopActiveTransmission(completed = false)
        super.onStop()
    }

    override fun onDestroyView() {
        choreographer.removeFrameCallback(screenFrameCallback)
        flashTransmitter?.shutdown()
        flashTransmitter = null
        _binding = null
        super.onDestroyView()
    }

    private fun setupControls() {
        binding.backButton.setOnClickListener { navigateBack() }

        binding.colorModeToggle.check(R.id.modeMonoButton)
        binding.colorModeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            selectedRgb = (checkedId == R.id.modeRgbButton)
            if (isAnyTransmissionActive()) stopActiveTransmission(completed = false)
            updateProfileUi()
        }

        binding.regionToggle.check(R.id.region1Button)
        binding.regionToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            selectedRegions = when (checkedId) {
                R.id.region1Button -> 1
                R.id.region2Button -> 2
                R.id.region4Button -> 4
                R.id.region8Button -> 8
                R.id.region16Button -> 16
                R.id.region32Button -> 32
                R.id.region64Button -> 64
                else -> 1
            }
            if (isAnyTransmissionActive()) stopActiveTransmission(completed = false)
            updateProfileUi()
        }

        binding.transmitButton.setOnClickListener {
            if (isAnyTransmissionActive()) {
                stopActiveTransmission(completed = false)
            } else {
                startTransmissionFromUi()
            }
        }

        binding.fullscreenButton.setOnClickListener { enterFullscreenMode() }
        binding.fullscreenOverlay.setOnClickListener { exitFullscreen() }

        binding.loopSwitch.setOnCheckedChangeListener { _, isChecked ->
            flashTransmitter?.setLooping(isChecked)
        }

        binding.physicalFlashSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressFlashSwitchListener) return@setOnCheckedChangeListener
            userWantsPhysicalFlash = isChecked
            if (isAnyTransmissionActive()) {
                stopActiveTransmission(completed = false)
            }
            syncFlashOutputAvailability()
            flashTransmitter?.let { renderFlashHardwareUi(it.state.value) }
        }

        binding.strengthSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || isUpdatingStrengthBar) return
                flashTransmitter?.setTorchStrengthLevel(progress + 1)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.presetPingButton.setOnClickListener { applyQuickPingPreset() }
        binding.presetCfsButton.setOnClickListener { applyCfsPreset() }
        binding.presetErrorButton.setOnClickListener { applyErrorReportPreset() }
        binding.presetBannerButton.setOnClickListener { applyBannerPreset() }
        binding.presetHexButton.setOnClickListener { applyHexPreset() }

        binding.payloadModeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            payloadMode = when (checkedId) {
                R.id.modeTextButton -> PayloadMode.TEXT
                R.id.modeHexButton -> PayloadMode.HEX
                else -> PayloadMode.TEXT
            }
            updatePayloadFieldVisibility()
            rebuildWaveformsAndPreview()
        }

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!suppressTextWatcher) {
                    rebuildWaveformsAndPreview()
                }
            }
        }
        binding.customPayloadInput.addTextChangedListener(watcher)
    }

    private fun observeFlashState() {
        val transmitter = flashTransmitter ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                transmitter.state.collect { state ->
                    if (_binding != null) {
                        renderFlashState(state)
                    }
                }
            }
        }
    }

    private fun currentProfile(): OpticalProfile =
        OpticalProfile.fromLaneCount(selectedRegions, isRgb = selectedRgb) ?: OpticalProfile.LANES_1

    private fun isFlashCompatibleProfile(): Boolean = !selectedRgb && selectedRegions == 1

    private fun currentFlashState(): FlashTransmitterState =
        flashTransmitter?.state?.value ?: FlashTransmitterState()

    private fun canUsePhysicalFlash(state: FlashTransmitterState = currentFlashState()): Boolean =
        isFlashCompatibleProfile() && state.hasPhysicalFlash

    private fun shouldUseFlashEngine(state: FlashTransmitterState = currentFlashState()): Boolean =
        canUsePhysicalFlash(state) && userWantsPhysicalFlash

    private fun isAnyTransmissionActive(): Boolean =
        isScreenTransmitting || currentFlashState().isTransmitting

    private fun activeStripView(): OpticalStripView =
        if (isFullscreen) binding.fullscreenStripView else binding.stripView

    private fun syncFlashOutputAvailability() {
        val enableFlash = shouldUseFlashEngine()
        flashTransmitter?.setUsePhysicalFlash(enableFlash)
    }

    private fun updateProfileUi() {
        val profile = currentProfile()
        binding.profileBadge.text = String.format(
            Locale.US,
            "%s • 0x%02X • %d bps",
            profile.label,
            profile.modeByte,
            profile.nominalBitsPerSecond,
        )
        binding.stripView.setStripConfiguration(profile.laneCount, showIdleGuides = !isAnyTransmissionActive())
        syncFlashOutputAvailability()
        renderFlashHardwareUi(currentFlashState())
        rebuildWaveformsAndPreview()
    }

    private fun startTransmissionFromUi(): Boolean {
        if (!rebuildWaveformsAndPreview()) return false

        val haptic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.KEYBOARD_TAP
        }
        binding.root.performHapticFeedback(haptic)

        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (binding.boostBrightnessSwitch.isChecked) {
            setScreenBrightness(1.0f)
        }

        val transmitter = flashTransmitter
        if (transmitter != null && shouldUseFlashEngine()) {
            val flashWf = currentFlashWaveform ?: return false
            isScreenTransmitting = false
            choreographer.removeFrameCallback(screenFrameCallback)
            binding.stripView.setStripConfiguration(1, showIdleGuides = false)
            binding.fullscreenStripView.setStripConfiguration(1, showIdleGuides = false)
            transmitter.setUsePhysicalFlash(true)
            transmitter.start(
                waveform = flashWf,
                loop = binding.loopSwitch.isChecked,
            )
            return true
        }

        val stripWf = currentStripWaveform ?: return false
        transmitter?.stop()
        activeScreenWaveform = stripWf
        screenCompletedBursts = 0
        isScreenTransmitting = true
        screenBurstStartNs = System.nanoTime()

        binding.errorBannerText.visibility = View.GONE
        binding.timingTelemetryText.visibility = View.GONE
        binding.transmitButton.text = getString(R.string.tx_stop)
        binding.stripView.setStripConfiguration(stripWf.regionCount, showIdleGuides = false)
        binding.fullscreenStripView.setStripConfiguration(stripWf.regionCount, showIdleGuides = false)
        setComposerInputsEnabled(false)
        renderScreenFrame(stripWf, 0L)
        choreographer.postFrameCallback(screenFrameCallback)
        return true
    }

    private fun stopActiveTransmission(completed: Boolean) {
        val wasScreen = isScreenTransmitting
        isScreenTransmitting = false
        choreographer.removeFrameCallback(screenFrameCallback)
        flashTransmitter?.stop()

        activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setScreenBrightness(savedBrightness)

        if (_binding == null) return
        val regions = currentProfile().laneCount
        binding.stripView.setStripConfiguration(regions, showIdleGuides = true)
        binding.stripView.clearStrip(showIdleGuides = true)
        binding.fullscreenStripView.clearStrip(showIdleGuides = false)
        binding.transmitButton.text = getString(R.string.tx_start)
        binding.txProgressBar.progress = if (completed) 1000 else 0
        if (wasScreen || !completed) {
            binding.txPhaseText.text = if (completed) {
                getString(R.string.tx_status_done, screenCompletedBursts)
            } else {
                getString(R.string.tx_status_idle)
            }
        }
        setComposerInputsEnabled(true)
        updateActionButtonsEnabled()
    }

    private fun enterFullscreenMode() {
        if (isFullscreen) return
        if (!isAnyTransmissionActive()) {
            if (!startTransmissionFromUi()) return
            autoStartedForFullscreen = true
        } else {
            autoStartedForFullscreen = false
        }

        isFullscreen = true
        fullscreenBackCallback.isEnabled = true
        binding.normalContent.visibility = View.GONE
        binding.fullscreenOverlay.visibility = View.VISIBLE

        if (isScreenTransmitting) {
            val waveform = activeScreenWaveform
            if (waveform != null) {
                binding.fullscreenStripView.setStripConfiguration(waveform.regionCount, showIdleGuides = false)
                val elapsedNs = (System.nanoTime() - screenBurstStartNs).coerceAtLeast(0L)
                renderScreenFrame(waveform, elapsedNs)
            }
        } else {
            val flashState = currentFlashState()
            binding.fullscreenStripView.setStripConfiguration(1, showIdleGuides = false)
            binding.fullscreenStripView.setRegionMasks(
                intArrayOf(if (flashState.lampHigh) 7 else 0),
                showIdleGuides = false,
            )
        }

        setScreenBrightness(1.0f)
        activity?.window?.let { win ->
            WindowCompat.getInsetsController(win, win.decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            }
        }
        Toast.makeText(requireContext(), R.string.tx_fullscreen_exit_hint, Toast.LENGTH_SHORT).show()
    }

    private fun exitFullscreen(stopIfAutoStarted: Boolean = true) {
        if (!isFullscreen) return
        isFullscreen = false
        fullscreenBackCallback.isEnabled = false
        if (_binding != null) {
            binding.fullscreenOverlay.visibility = View.GONE
            binding.normalContent.visibility = View.VISIBLE
        }

        if (!isAnyTransmissionActive() || _binding?.boostBrightnessSwitch?.isChecked != true) {
            setScreenBrightness(savedBrightness)
        }
        activity?.window?.let { win ->
            WindowCompat.getInsetsController(win, win.decorView)
                .show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }

        if (stopIfAutoStarted && autoStartedForFullscreen && isAnyTransmissionActive()) {
            stopActiveTransmission(completed = false)
        } else if (_binding != null && isScreenTransmitting) {
            activeScreenWaveform?.let { wf ->
                binding.stripView.setStripConfiguration(wf.regionCount, showIdleGuides = false)
            }
        } else if (_binding != null && currentFlashState().isTransmitting) {
            binding.stripView.setStripConfiguration(1, showIdleGuides = false)
            binding.stripView.setRegionMasks(
                intArrayOf(if (currentFlashState().lampHigh) 7 else 0),
                showIdleGuides = false,
            )
        }
        autoStartedForFullscreen = false
    }

    private fun renderScreenFrame(waveform: OpticalScreenStripWaveform, elapsedNs: Long) {
        val frame = waveform.frameAt(elapsedNs)
        val masks = frame?.regionMasks ?: waveform.masksAt(elapsedNs)
        activeStripView().setRegionMasks(masks, showIdleGuides = false)

        val progressPermille = if (waveform.totalDurationNs > 0L) {
            ((elapsedNs * 1000L) / waveform.totalDurationNs).toInt().coerceIn(0, 1000)
        } else {
            0
        }
        binding.txProgressBar.progress = progressPermille

        val phase = frame?.phase ?: TransmitPhase.IDLE
        val remainingSec = ((waveform.totalDurationNs - elapsedNs).coerceAtLeast(0L)) / 1_000_000_000.0
        binding.txPhaseText.text = String.format(
            Locale.US,
            "%s • Burst #%d • %.1fs left",
            phase.label,
            screenCompletedBursts + 1,
            remainingSec,
        )
    }

    private fun renderFlashState(s: FlashTransmitterState) {
        renderFlashHardwareUi(s)

        if (isScreenTransmitting) return

        if (s.isTransmitting) {
            activeStripView().setRegionMasks(
                intArrayOf(if (s.lampHigh) 7 else 0),
                showIdleGuides = false,
            )
            val secElapsed = s.elapsedMs / 1000f
            val secTotal = s.totalDurationMs / 1000f
            binding.txPhaseText.text = String.format(
                Locale.US,
                "%s • %.1fs / %.1fs • bursts=%d",
                s.phase.label,
                secElapsed,
                secTotal,
                s.burstsCompleted,
            )
            binding.txProgressBar.progress = (s.progressFraction * 1000f).toInt().coerceIn(0, 1000)
            binding.timingTelemetryText.visibility = View.VISIBLE
            binding.timingTelemetryText.text = String.format(
                Locale.US,
                "cell %d/%d • jitter %.2f ms (max %.2f ms) • HAL %.1f ms (max %.1f ms)",
                s.currentCellIndex,
                s.totalCells,
                s.lastTransitionErrorMs,
                s.maxTransitionJitterMs,
                s.lastHalCallMs,
                s.maxHalCallMs,
            )
            binding.transmitButton.text = getString(R.string.tx_stop)
            setComposerInputsEnabled(false)
        } else {
            if (shouldUseFlashEngine(s) && s.errorMessage != null) {
                binding.txPhaseText.text = if (s.flashHalTooSlow) {
                    "STOPPED • Rear flash HAL too slow"
                } else {
                    "STOPPED • Flash error"
                }
                binding.timingTelemetryText.visibility = View.VISIBLE
                binding.timingTelemetryText.text = String.format(
                    Locale.US,
                    "cell %d/%d • lag %.1f ms (max %.1f ms) • HAL %.1f ms (max %.1f ms)",
                    s.currentCellIndex,
                    s.totalCells,
                    s.lastTransitionErrorMs,
                    s.maxTransitionJitterMs,
                    s.lastHalCallMs,
                    s.maxHalCallMs,
                )
                if (isFullscreen) {
                    exitFullscreen(stopIfAutoStarted = false)
                }
            } else if (shouldUseFlashEngine(s) && s.burstsCompleted > 0) {
                binding.txPhaseText.text = String.format(
                    Locale.US,
                    "IDLE • Completed %d burst(s)",
                    s.burstsCompleted,
                )
                binding.timingTelemetryText.visibility = View.VISIBLE
                binding.timingTelemetryText.text = String.format(
                    Locale.US,
                    "cell %d/%d • jitter %.2f ms (max %.2f ms) • HAL %.1f ms (max %.1f ms)",
                    s.currentCellIndex,
                    s.totalCells,
                    s.lastTransitionErrorMs,
                    s.maxTransitionJitterMs,
                    s.lastHalCallMs,
                    s.maxHalCallMs,
                )
            } else {
                binding.timingTelemetryText.visibility = View.GONE
            }
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (!isFullscreen) {
                setScreenBrightness(savedBrightness)
            }
            binding.stripView.setStripConfiguration(currentProfile().laneCount, showIdleGuides = true)
            binding.stripView.clearStrip(showIdleGuides = true)
            binding.transmitButton.text = getString(R.string.tx_start)
            setComposerInputsEnabled(true)
        }

        if (s.errorMessage != null && shouldUseFlashEngine(s)) {
            binding.errorBannerText.visibility = View.VISIBLE
            binding.errorBannerText.text = s.errorMessage
        } else {
            binding.errorBannerText.visibility = View.GONE
        }

        updateActionButtonsEnabled()
    }

    private fun renderFlashHardwareUi(s: FlashTransmitterState) {
        val flashAllowed = canUsePhysicalFlash(s)
        val effectiveChecked = flashAllowed && userWantsPhysicalFlash

        suppressFlashSwitchListener = true
        binding.physicalFlashSwitch.isEnabled = flashAllowed && !isAnyTransmissionActive()
        if (binding.physicalFlashSwitch.isChecked != effectiveChecked) {
            binding.physicalFlashSwitch.isChecked = effectiveChecked
        }
        suppressFlashSwitchListener = false

        binding.hardwareStatusText.text = when {
            selectedRgb -> getString(R.string.tx_flash_disabled_rgb)
            selectedRegions > 1 -> getString(R.string.tx_flash_disabled_multilane)
            !s.hasPhysicalFlash -> "No flash hardware detected — screen output only"
            !userWantsPhysicalFlash -> "Rear Flash muted — screen output only"
            !s.torchAvailable -> "Rear Flash (cam ${s.flashCameraId}) • Unavailable"
            s.torchStrengthSupported -> String.format(
                Locale.US,
                "Rear Flash (cam %s) • Strength %d/%d (screen mirrors output)",
                s.flashCameraId,
                s.torchStrengthLevel,
                s.torchStrengthMaxLevel,
            )
            else -> "Rear Flash (cam ${s.flashCameraId}) • Ready (screen mirrors output)"
        }

        if (effectiveChecked && s.torchStrengthSupported) {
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
    }

    private fun setComposerInputsEnabled(enabled: Boolean) {
        binding.colorModeToggle.isEnabled = enabled
        binding.modeMonoButton.isEnabled = enabled
        binding.modeRgbButton.isEnabled = enabled
        binding.regionToggle.isEnabled = enabled
        binding.region1Button.isEnabled = enabled
        binding.region2Button.isEnabled = enabled
        binding.region4Button.isEnabled = enabled
        binding.region8Button.isEnabled = enabled
        binding.region16Button.isEnabled = enabled
        binding.region32Button.isEnabled = enabled
        binding.region64Button.isEnabled = enabled
        binding.physicalFlashSwitch.isEnabled = enabled && canUsePhysicalFlash()
        binding.presetPingButton.isEnabled = enabled
        binding.presetCfsButton.isEnabled = enabled
        binding.presetErrorButton.isEnabled = enabled
        binding.presetBannerButton.isEnabled = enabled
        binding.presetHexButton.isEnabled = enabled
        binding.payloadModeGroup.isEnabled = enabled
        binding.modeTextButton.isEnabled = enabled
        binding.modeHexButton.isEnabled = enabled
        binding.customPayloadInput.isEnabled = enabled
    }

    private fun updateActionButtonsEnabled() {
        val hasValidWaveform = currentStripWaveform != null
        val enabled = isAnyTransmissionActive() || hasValidWaveform
        binding.transmitButton.isEnabled = enabled
        binding.fullscreenButton.isEnabled = enabled
    }

    private fun applyQuickPingPreset() {
        populateFields(
            mode = PayloadMode.TEXT,
            customPayload = "PING",
        )
    }

    private fun applyCfsPreset() {
        populateFields(
            mode = PayloadMode.HEX,
            customPayload = OpticalBurstEncoder.formatHex(
                OpticalBurstEncoder.buildSampleCfsDocumentBytes(),
            ),
        )
    }

    private fun applyErrorReportPreset() {
        populateFields(
            mode = PayloadMode.HEX,
            customPayload = OpticalBurstEncoder.formatHex(
                OpticalBurstEncoder.buildSampleErrorReportBytes(),
            ),
        )
    }

    private fun applyBannerPreset() {
        populateFields(
            mode = PayloadMode.TEXT,
            customPayload = "SmokeSignals v1 multi-lane 4B/5B telemetry test!",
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
        customPayload: String = "",
    ) {
        suppressTextWatcher = true
        binding.customPayloadInput.setText(customPayload)
        payloadMode = mode
        binding.payloadModeGroup.check(
            when (mode) {
                PayloadMode.TEXT -> R.id.modeTextButton
                PayloadMode.HEX -> R.id.modeHexButton
            },
        )
        updatePayloadFieldVisibility()
        suppressTextWatcher = false
        rebuildWaveformsAndPreview()
    }

    private fun updatePayloadFieldVisibility() {
        binding.customPayloadLayout.visibility = View.VISIBLE
        binding.customPayloadLayout.hint = when (payloadMode) {
            PayloadMode.TEXT -> getString(R.string.tx_field_payload_text)
            PayloadMode.HEX -> getString(R.string.tx_field_payload_hex)
        }
    }

    private fun rebuildWaveformsAndPreview(): Boolean {
        val result = runCatching {
            val payloadBytes = when (payloadMode) {
                PayloadMode.TEXT -> {
                    binding.customPayloadInput.text?.toString().orEmpty().toByteArray(Charsets.UTF_8)
                }
                PayloadMode.HEX -> {
                    OpticalBurstEncoder.parseHexBytes(binding.customPayloadInput.text?.toString().orEmpty())
                        ?: throw IllegalArgumentException(
                            "Payload hex must contain an even number of valid hex digits",
                        )
                }
            }
            val wireBytes = OpticalBurstEncoder.buildValidatedFrame(payloadBytes)
            val stripWf = OpticalScreenStripEncoder.encode(
                profile = currentProfile(),
                wireBytes = wireBytes,
            )
            val flashWf = OpticalBurstEncoder.encodeMonochromeBurst(wireBytes)
            Pair(stripWf, flashWf)
        }

        return result.fold(
            onSuccess = { (stripWf, flashWf) ->
                currentStripWaveform = stripWf
                currentFlashWaveform = flashWf
                binding.validationErrorText.visibility = View.GONE
                val speedup = if (stripWf.totalDurationMs > 0L) {
                    flashWf.totalDurationMs.toDouble() / stripWf.totalDurationMs.toDouble()
                } else {
                    1.0
                }
                binding.waveformSummaryText.text = if (stripWf.profile == OpticalProfile.LANES_1) {
                    String.format(
                        Locale.US,
                        "%d B wire (%d B + 2 B F16) • %d cells • %.2fs/burst",
                        stripWf.wireBytes.size,
                        (stripWf.wireBytes.size - 2).coerceAtLeast(0),
                        stripWf.totalCells,
                        stripWf.totalDurationMs / 1000.0,
                    )
                } else {
                    String.format(
                        Locale.US,
                        "%d B wire • %d regions (%d streams) • %.2fs/burst (%.1f× faster)",
                        stripWf.wireBytes.size,
                        stripWf.profile.laneCount,
                        stripWf.profile.streamCount,
                        stripWf.totalDurationMs / 1000.0,
                        speedup,
                    )
                }
                binding.wireHexText.text = OpticalBurstEncoder.formatHex(stripWf.wireBytes)
                updateActionButtonsEnabled()
                true
            },
            onFailure = { err ->
                currentStripWaveform = null
                currentFlashWaveform = null
                binding.validationErrorText.visibility = View.VISIBLE
                binding.validationErrorText.text = err.message ?: getString(R.string.tx_invalid_packet)
                binding.waveformSummaryText.text = getString(R.string.tx_invalid_packet)
                binding.wireHexText.text = ""
                updateActionButtonsEnabled()
                false
            },
        )
    }

    private fun setScreenBrightness(value: Float) {
        val win = activity?.window ?: return
        val params = win.attributes
        params.screenBrightness = value
        win.attributes = params
    }

    companion object {
        private const val INTER_BURST_PAUSE_NS = 700_000_000L
    }
}
