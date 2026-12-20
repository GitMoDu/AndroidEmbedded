package com.dogecoding.android_embedded.sample.haptic

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Vibrator
import android.os.VibratorManager
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.dogecoding.android_core.haptic.HapticEngine
import com.dogecoding.android_embedded.sample.applySystemBarInsets
import com.dogecoding.android_embedded.sample.databinding.FragmentHapticDemoBinding
import com.dogecoding.android_embedded.sample.navigateBack
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Interactive test bench for [HapticEngine] / [com.dogecoding.android_core.haptic.HapticDAC].
 */
class HapticDemoFragment : Fragment() {

    private var _binding: FragmentHapticDemoBinding? = null
    private val binding get() = _binding!!

    private lateinit var hapticEngine: HapticEngine

    private var sequenceJob: Job? = null
    private val history = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentHapticDemoBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.rootLayout.applySystemBarInsets()

        hapticEngine = HapticEngine.getInstance(requireContext().applicationContext)
        populateHardwareInfo()
        setupControls()
    }

    @SuppressLint("MissingPermission")
    override fun onPause() {
        super.onPause()
        sequenceJob?.cancel()
        hapticEngine.onStop()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        sequenceJob?.cancel()
        _binding = null
    }

    private fun populateHardwareInfo() {
        val context = requireContext()
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        val hasVib = vibrator.hasVibrator()
        val hasAmp = vibrator.hasAmplitudeControl()
        binding.hardwareInfoText.text = String.format(
            Locale.US,
            "Vibrator: %s • Amplitude control: %s • API %d",
            if (hasVib) "Available" else "Not present",
            if (hasAmp) "Supported" else "Fixed",
            Build.VERSION.SDK_INT,
        )
    }

    @SuppressLint("MissingPermission")
    private fun setupControls() {
        binding.backButton.setOnClickListener { navigateBack() }

        binding.enabledSwitch.isChecked = hapticEngine.getHapticFeedbackEnabled()
        binding.enabledSwitch.setOnCheckedChangeListener { _, isChecked ->
            hapticEngine.setHapticFeedbackEnabled(isChecked)
            appendHistory("HapticEngine enabled = $isChecked")
        }

        binding.btnTick.setOnClickListener {
            hapticEngine.vibrateTick()
            appendHistory("vibrateTick() — EFFECT_TICK / 20ms low")
        }
        binding.btnClick.setOnClickListener {
            hapticEngine.vibrateClick()
            appendHistory("vibrateClick() — EFFECT_CLICK / 20ms low")
        }
        binding.btnShort.setOnClickListener {
            hapticEngine.vibrateShort()
            appendHistory("vibrateShort() — 20ms one-shot low amp")
        }
        binding.btnLong.setOnClickListener {
            hapticEngine.vibrateLong()
            appendHistory("vibrateLong() — 350ms one-shot medium amp")
        }
        binding.btnStartSignal.setOnClickListener {
            hapticEngine.vibrateStartSignal()
            appendHistory("vibrateStartSignal() — 100ms waveform")
        }
        binding.btnEndSignal.setOnClickListener {
            hapticEngine.vibrateEndSignal()
            appendHistory("vibrateEndSignal() — 200ms waveform")
        }

        binding.seqTelemetryBtn.setOnClickListener {
            runSequence("Telemetry Burst (3× Tick)") {
                repeat(3) {
                    hapticEngine.vibrateTick()
                    delay(120)
                }
            }
        }
        binding.seqLockBtn.setOnClickListener {
            runSequence("Link Lock (Start → Click)") {
                hapticEngine.vibrateStartSignal()
                delay(180)
                hapticEngine.vibrateClick()
            }
        }
        binding.seqAlertBtn.setOnClickListener {
            runSequence("Error Alert (Long → Short → Long)") {
                hapticEngine.vibrateLong()
                delay(430)
                hapticEngine.vibrateShort()
                delay(160)
                hapticEngine.vibrateLong()
            }
        }
        binding.btnCancelAll.setOnClickListener {
            sequenceJob?.cancel()
            hapticEngine.onStop()
            appendHistory("onStop() — cancelled active vibration")
        }
    }

    private fun runSequence(label: String, block: suspend () -> Unit) {
        sequenceJob?.cancel()
        appendHistory("Sequence: $label")
        sequenceJob = viewLifecycleOwner.lifecycleScope.launch {
            block()
        }
    }

    private fun appendHistory(entry: String) {
        val stamp = timeFormat.format(Date())
        history.addFirst("[$stamp] $entry")
        while (history.size > 12) {
            history.removeLast()
        }
        _binding?.historyLogText?.text = history.joinToString("\n")
    }
}
