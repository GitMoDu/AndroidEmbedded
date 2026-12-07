package com.dogecoding.android_embedded.sample.optical

import android.os.Bundle
import android.view.Choreographer
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.doAfterTextChanged
import com.dogecoding.android_embedded.inertia.components.date_time.TextDate
import com.dogecoding.android_embedded.inertia.components.optical_output.protocol.OpticalProfile
import com.dogecoding.android_embedded.sample.R
import com.dogecoding.android_embedded.sample.databinding.ActivityOpticalScreenTransmitterBinding
import java.time.LocalDate
import java.util.Locale

/**
 * Multi-lane & RGB OpticalOutput v1 screen-strip transmitter (`0x00..0x0E`).
 *
 * Drives [OpticalStripView] directly from monotonic [System.nanoTime] ticks synchronized
 * to the display via [Choreographer], letting a second phone running [OpticalScannerActivity]
 * decode 1..64 monochrome lanes or 1..64 RGB color-laned regions (up to 3,072 bps).
 */
class OpticalScreenTransmitterActivity : AppCompatActivity() {

    private lateinit var binding: ActivityOpticalScreenTransmitterBinding

    private val choreographer: Choreographer by lazy { Choreographer.getInstance() }
    private var selectedRgb: Boolean = true
    private var selectedRegions: Int = 4
    private var activeWaveform: OpticalScreenStripWaveform? = null
    private var isTransmitting: Boolean = false
    private var burstStartNs: Long = 0L
    private var completedBursts: Int = 0
    private var savedBrightness: Float = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    private var isFullscreen: Boolean = false
    private var autoStartedForFullscreen: Boolean = false

    private val fullscreenBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            exitFullscreen()
        }
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isTransmitting) return
            val waveform = activeWaveform ?: return
            val elapsedNs = System.nanoTime() - burstStartNs

            if (elapsedNs >= waveform.totalDurationNs) {
                if (binding.loopSwitch.isChecked) {
                    val cycleNs = waveform.totalDurationNs + INTER_BURST_PAUSE_NS
                    if (elapsedNs >= cycleNs) {
                        completedBursts++
                        burstStartNs = System.nanoTime()
                        renderFrame(waveform, 0L)
                    } else {
                        activeStripView().clearStrip(showIdleGuides = false)
                        binding.txPhaseText.text = getString(
                            R.string.screen_tx_status_pause,
                            completedBursts + 1,
                        )
                        binding.txProgressBar.progress = 1000
                    }
                    choreographer.postFrameCallback(this)
                } else {
                    completedBursts++
                    stopTransmission(completed = true)
                }
                return
            }

            renderFrame(waveform, elapsedNs)
            choreographer.postFrameCallback(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityOpticalScreenTransmitterBinding.inflate(layoutInflater)
        setContentView(binding.root)

        savedBrightness = window.attributes.screenBrightness
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        onBackPressedDispatcher.addCallback(this, fullscreenBackCallback)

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

        setupControls()
        applyPresetOdometry()
        updateProfileUi()
    }

    override fun onPause() {
        super.onPause()
        exitFullscreen(stopIfAutoStarted = false)
        if (isTransmitting) {
            stopTransmission(completed = false)
        }
    }

    private fun setupControls() {
        binding.backButton.setOnClickListener { finish() }

        binding.colorModeToggle.check(R.id.modeRgbButton)
        binding.colorModeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            selectedRgb = (checkedId == R.id.modeRgbButton)
            if (isTransmitting) stopTransmission(completed = false)
            updateProfileUi()
        }

        binding.regionToggle.check(R.id.region4Button)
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
                else -> 4
            }
            if (isTransmitting) stopTransmission(completed = false)
            updateProfileUi()
        }

        binding.presetPingButton.setOnClickListener {
            binding.payloadTextInput.setText("PING")
            updateSummary()
        }
        binding.presetOdometryButton.setOnClickListener { applyPresetOdometry() }
        binding.presetBannerButton.setOnClickListener {
            binding.payloadTextInput.setText("OpticalOutput v1 multi-lane 4B/5B telemetry test!")
            updateSummary()
        }

        binding.payloadTextInput.doAfterTextChanged { updateSummary() }

        binding.transmitButton.setOnClickListener {
            if (isTransmitting) {
                stopTransmission(completed = false)
            } else {
                startTransmission()
            }
        }

        binding.fullscreenButton.setOnClickListener { enterFullscreenMode() }
        binding.fullscreenOverlay.setOnClickListener { exitFullscreen() }
    }

    private fun applyPresetOdometry() {
        binding.payloadTextInput.setText("ODOMETRY")
        updateSummary()
    }

    private fun currentProfile(): OpticalProfile =
        OpticalProfile.fromLaneCount(selectedRegions, isRgb = selectedRgb) ?: OpticalProfile.RGB_4

    private fun updateProfileUi() {
        val profile = currentProfile()
        binding.profileBadge.text = String.format(
            Locale.US,
            "%s • 0x%02X • %d bps",
            profile.label,
            profile.modeByte,
            profile.nominalBitsPerSecond,
        )
        binding.stripView.setStripConfiguration(profile.laneCount, showIdleGuides = !isTransmitting)
        updateSummary()
    }

    private fun buildCurrentWaveform(): Result<OpticalScreenStripWaveform> = runCatching {
        val payloadText = binding.payloadTextInput.text?.toString().orEmpty()
        val payloadBytes = if (payloadText == "ODOMETRY") {
            val today = LocalDate.now()
            OpticalBurstEncoder.buildOdometryRecordBytes(
                startDate = TextDate(today.year, today.monthValue, today.dayOfMonth),
                bootCounter = 7uL,
                upTimeSeconds = 3665uL,
            )
        } else {
            payloadText.toByteArray(Charsets.UTF_8)
        }

        val wireBytes = OpticalBurstEncoder.buildValidatedFrame(payloadBytes)
        OpticalScreenStripEncoder.encode(
            profile = currentProfile(),
            wireBytes = wireBytes,
        )
    }

    private fun updateSummary() {
        val result = buildCurrentWaveform()
        result.fold(
            onSuccess = { wf ->
                binding.validationErrorText.visibility = View.GONE
                val singleLaneMs = OpticalBurstEncoder.encodeMonochromeBurst(wf.wireBytes).totalDurationMs
                val speedup = if (wf.totalDurationMs > 0L) {
                    singleLaneMs.toDouble() / wf.totalDurationMs.toDouble()
                } else {
                    1.0
                }
                binding.waveformSummaryText.text = String.format(
                    Locale.US,
                    "%d B wire • %d regions (%d streams) • %.2fs burst (%.1f× faster than 1-lane flash)",
                    wf.wireBytes.size,
                    wf.profile.laneCount,
                    wf.profile.streamCount,
                    wf.totalDurationMs / 1000.0,
                    speedup,
                )
            },
            onFailure = { err ->
                binding.validationErrorText.visibility = View.VISIBLE
                binding.validationErrorText.text = err.message ?: getString(R.string.tx_invalid_packet)
            },
        )
    }

    private fun activeStripView(): OpticalStripView =
        if (isFullscreen) binding.fullscreenStripView else binding.stripView

    private fun enterFullscreenMode() {
        if (isFullscreen) return
        if (!isTransmitting) {
            if (!startTransmission()) return
            autoStartedForFullscreen = true
        } else {
            autoStartedForFullscreen = false
        }

        isFullscreen = true
        fullscreenBackCallback.isEnabled = true
        binding.rootLayout.visibility = View.GONE
        binding.fullscreenOverlay.visibility = View.VISIBLE

        val waveform = activeWaveform
        if (waveform != null) {
            binding.fullscreenStripView.setStripConfiguration(waveform.regionCount, showIdleGuides = false)
            val elapsedNs = (System.nanoTime() - burstStartNs).coerceAtLeast(0L)
            renderFrame(waveform, elapsedNs)
        } else {
            binding.fullscreenStripView.setStripConfiguration(currentProfile().laneCount, showIdleGuides = false)
            binding.fullscreenStripView.clearStrip(showIdleGuides = false)
        }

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
        binding.rootLayout.visibility = View.VISIBLE

        WindowCompat.getInsetsController(window, window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())

        if (stopIfAutoStarted && autoStartedForFullscreen && isTransmitting) {
            stopTransmission(completed = false)
        } else if (isTransmitting) {
            activeWaveform?.let { wf ->
                binding.stripView.setStripConfiguration(wf.regionCount, showIdleGuides = false)
            }
        }
        autoStartedForFullscreen = false
    }

    private fun startTransmission(): Boolean {
        val waveform = buildCurrentWaveform().getOrElse { err ->
            Toast.makeText(this, err.message ?: getString(R.string.tx_invalid_packet), Toast.LENGTH_SHORT).show()
            return false
        }

        activeWaveform = waveform
        completedBursts = 0
        isTransmitting = true
        burstStartNs = System.nanoTime()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (binding.boostBrightnessSwitch.isChecked) {
            setScreenBrightness(1.0f)
        }

        binding.transmitButton.text = getString(R.string.tx_stop)
        binding.stripView.setStripConfiguration(waveform.regionCount, showIdleGuides = false)
        binding.fullscreenStripView.setStripConfiguration(waveform.regionCount, showIdleGuides = false)
        renderFrame(waveform, 0L)
        choreographer.postFrameCallback(frameCallback)
        return true
    }

    private fun stopTransmission(completed: Boolean) {
        isTransmitting = false
        choreographer.removeFrameCallback(frameCallback)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setScreenBrightness(savedBrightness)

        binding.stripView.clearStrip(showIdleGuides = true)
        binding.fullscreenStripView.clearStrip(showIdleGuides = false)
        binding.transmitButton.text = getString(R.string.tx_start)
        binding.txProgressBar.progress = if (completed) 1000 else 0
        binding.txPhaseText.text = if (completed) {
            getString(R.string.screen_tx_status_done, completedBursts)
        } else {
            getString(R.string.tx_status_idle)
        }
    }

    private fun renderFrame(waveform: OpticalScreenStripWaveform, elapsedNs: Long) {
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
            completedBursts + 1,
            remainingSec,
        )
    }

    private fun setScreenBrightness(value: Float) {
        val params = window.attributes
        params.screenBrightness = value
        window.attributes = params
    }

    companion object {
        private const val INTER_BURST_PAUSE_NS = 700_000_000L
    }
}
