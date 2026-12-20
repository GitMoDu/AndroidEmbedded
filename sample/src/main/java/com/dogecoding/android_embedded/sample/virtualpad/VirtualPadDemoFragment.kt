package com.dogecoding.android_embedded.sample.virtualpad

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import com.dogecoding.android_embedded.sample.InputEventInterceptor
import com.dogecoding.android_embedded.sample.R
import com.dogecoding.android_embedded.sample.applySystemBarInsets
import com.dogecoding.android_embedded.sample.databinding.FragmentVirtualPadDemoBinding
import com.dogecoding.android_embedded.sample.navigateBack
import com.dogecoding.android_embedded.virtual_pad.VirtualPad
import com.dogecoding.android_embedded.virtual_pad.WriteVirtualPad
import com.dogecoding.android_embedded.virtual_pad.android_pad.GamepadManager
import com.dogecoding.android_embedded.virtual_pad.android_pad.VirtualPadViewModel
import com.dogecoding.android_embedded.virtual_pad.model.DPadEnum
import java.util.Locale

/**
 * Interactive [com.dogecoding.android_embedded.virtual_pad.view.VirtualPadView] & physical
 * Bluetooth/USB gamepad inspector backed by [GamepadManager], [VirtualPadViewModel], and
 * [WriteVirtualPad].
 *
 * Works both with a real HID gamepad attached AND standalone via on-screen touch & slider
 * simulation controls.
 */
class VirtualPadDemoFragment : Fragment(), InputEventInterceptor {

    private var _binding: FragmentVirtualPadDemoBinding? = null
    private val binding get() = _binding!!

    private val viewModel: VirtualPadViewModel by viewModels()
    private lateinit var gamepadManager: GamepadManager

    private val physicalPad = VirtualPad()
    private val simulatedPad = WriteVirtualPad().apply { setConnected(true) }
    private var usePhysicalInput: Boolean = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentVirtualPadDemoBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.rootLayout.applySystemBarInsets()

        gamepadManager = GamepadManager(requireContext(), viewModel)

        setupControls()
        observeGamepad()
        refreshVisualization()
    }

    override fun onResume() {
        super.onResume()
        gamepadManager.register()
    }

    override fun onPause() {
        super.onPause()
        gamepadManager.unregister()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    override fun onDispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val currentBinding = _binding ?: return false
        if (gamepadManager.handleGenericMotionEvent(event)) {
            if (!usePhysicalInput) {
                usePhysicalInput = true
                currentBinding.inputSourceToggle.check(R.id.sourcePhysicalButton)
            }
            refreshVisualization()
            return true
        }
        return false
    }

    override fun onDispatchKeyEvent(event: KeyEvent): Boolean {
        val currentBinding = _binding ?: return false
        if (gamepadManager.handleKeyEvent(event)) {
            if (!usePhysicalInput) {
                usePhysicalInput = true
                currentBinding.inputSourceToggle.check(R.id.sourcePhysicalButton)
            }
            refreshVisualization()
            return true
        }
        return false
    }

    private fun observeGamepad() {
        viewModel.gamepadInfo.observe(viewLifecycleOwner) { info ->
            val currentBinding = _binding ?: return@observe
            val context = requireContext()
            if (info != null) {
                currentBinding.controllerBannerText.text = String.format(
                    Locale.US,
                    "Connected: %s (VID 0x%04X : PID 0x%04X)",
                    info.name,
                    info.vendorId,
                    info.productId,
                )
                currentBinding.controllerBannerText.setTextColor(
                    ContextCompat.getColor(context, R.color.sample_accent_ok),
                )
            } else {
                currentBinding.controllerBannerText.text = getString(R.string.vpad_no_physical_controller)
                currentBinding.controllerBannerText.setTextColor(
                    ContextCompat.getColor(context, R.color.sample_on_surface_muted),
                )
            }
            refreshVisualization()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        binding.backButton.setOnClickListener { navigateBack() }

        binding.inputSourceToggle.check(R.id.sourceSimButton)
        binding.inputSourceToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            usePhysicalInput = (checkedId == R.id.sourcePhysicalButton)
            binding.simulatorSection.visibility = if (usePhysicalInput) View.GONE else View.VISIBLE
            refreshVisualization()
        }

        // Momentary press-and-hold buttons for the on-screen WriteVirtualPad simulator
        bindMomentary(binding.btnA) { simulatedPad.setA(it) }
        bindMomentary(binding.btnB) { simulatedPad.setB(it) }
        bindMomentary(binding.btnX) { simulatedPad.setX(it) }
        bindMomentary(binding.btnY) { simulatedPad.setY(it) }
        bindMomentary(binding.btnL1) { simulatedPad.setL1(it) }
        bindMomentary(binding.btnR1) { simulatedPad.setR1(it) }
        bindMomentary(binding.btnL3) { simulatedPad.setL3(it) }
        bindMomentary(binding.btnR3) { simulatedPad.setR3(it) }
        bindMomentary(binding.btnSelect) { simulatedPad.setSelect(it) }
        bindMomentary(binding.btnStart) { simulatedPad.setStart(it) }

        bindMomentary(binding.btnDpadUp) { simulatedPad.setDPad(if (it) DPadEnum.Up else DPadEnum.None) }
        bindMomentary(binding.btnDpadDown) { simulatedPad.setDPad(if (it) DPadEnum.Down else DPadEnum.None) }
        bindMomentary(binding.btnDpadLeft) { simulatedPad.setDPad(if (it) DPadEnum.Left else DPadEnum.None) }
        bindMomentary(binding.btnDpadRight) { simulatedPad.setDPad(if (it) DPadEnum.Right else DPadEnum.None) }

        binding.joy1XSlider.addOnChangeListener { _, value, _ ->
            simulatedPad.setJoy1(value.toInt().toShort(), simulatedPad.getJoy1Y())
            refreshVisualization()
        }
        binding.joy1YSlider.addOnChangeListener { _, value, _ ->
            simulatedPad.setJoy1(simulatedPad.getJoy1X(), value.toInt().toShort())
            refreshVisualization()
        }
        binding.joy2XSlider.addOnChangeListener { _, value, _ ->
            simulatedPad.setJoy2(value.toInt().toShort(), simulatedPad.getJoy2Y())
            refreshVisualization()
        }
        binding.joy2YSlider.addOnChangeListener { _, value, _ ->
            simulatedPad.setJoy2(simulatedPad.getJoy2X(), value.toInt().toShort())
            refreshVisualization()
        }
        binding.l2Slider.addOnChangeListener { _, value, _ ->
            simulatedPad.setL2(value.toInt())
            refreshVisualization()
        }
        binding.r2Slider.addOnChangeListener { _, value, _ ->
            simulatedPad.setR2(value.toInt())
            refreshVisualization()
        }

        binding.resetSimButton.setOnClickListener {
            simulatedPad.clear()
            simulatedPad.setConnected(true)
            binding.joy1XSlider.value = 0f
            binding.joy1YSlider.value = 0f
            binding.joy2XSlider.value = 0f
            binding.joy2YSlider.value = 0f
            binding.l2Slider.value = 0f
            binding.r2Slider.value = 0f
            refreshVisualization()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindMomentary(view: View, setter: (Boolean) -> Unit) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    setter(true)
                    refreshVisualization()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    setter(false)
                    refreshVisualization()
                    true
                }
                else -> false
            }
        }
    }

    private fun refreshVisualization() {
        val currentBinding = _binding ?: return
        val activePad: VirtualPad = if (usePhysicalInput) {
            viewModel.getVirtualPadNow(physicalPad)
            physicalPad
        } else {
            simulatedPad
        }

        currentBinding.virtualPadView.setVirtualPad(activePad)

        val mainBits = buildMainMask(activePad)
        val menuBits = buildMenuMask(activePad)
        val activeNames = buildList {
            if (activePad.getA()) add("A")
            if (activePad.getB()) add("B")
            if (activePad.getX()) add("X")
            if (activePad.getY()) add("Y")
            if (activePad.getL1()) add("L1")
            if (activePad.getR1()) add("R1")
            if (activePad.getL3()) add("L3")
            if (activePad.getR3()) add("R3")
            if (activePad.getSelect()) add("SEL")
            if (activePad.getStart()) add("STA")
            if (activePad.getHome()) add("HOME")
            if (activePad.getShare()) add("SHR")
        }.ifEmpty { listOf("—") }.joinToString(" ")

        currentBinding.inspectorReadoutText.text = String.format(
            Locale.US,
            "Source: %s  |  Connected: %s\n" +
                "Main: 0x%02X (%s)  Menu: 0x%02X (%s)\n" +
                "Buttons: %s  |  D-Pad: %s\n" +
                "Joy1: (%+6d, %+6d)   Joy2: (%+6d, %+6d)\n" +
                "Triggers: L2=%5d   R2=%5d",
            if (usePhysicalInput) "Physical HID" else "WriteVirtualPad",
            activePad.getConnected(),
            mainBits,
            mainBits.toString(2).padStart(8, '0'),
            menuBits,
            menuBits.toString(2).padStart(8, '0'),
            activeNames,
            activePad.getDPad().name,
            activePad.getJoy1X().toInt(),
            activePad.getJoy1Y().toInt(),
            activePad.getJoy2X().toInt(),
            activePad.getJoy2Y().toInt(),
            activePad.getL2(),
            activePad.getR2(),
        )
    }

    private fun buildMainMask(pad: VirtualPad): Int {
        var mask = 0
        if (pad.getA()) mask = mask or (1 shl 0)
        if (pad.getB()) mask = mask or (1 shl 1)
        if (pad.getX()) mask = mask or (1 shl 2)
        if (pad.getY()) mask = mask or (1 shl 3)
        if (pad.getL1()) mask = mask or (1 shl 4)
        if (pad.getR1()) mask = mask or (1 shl 5)
        if (pad.getL3()) mask = mask or (1 shl 6)
        if (pad.getR3()) mask = mask or (1 shl 7)
        return mask
    }

    private fun buildMenuMask(pad: VirtualPad): Int {
        var mask = 0
        if (pad.getHome()) mask = mask or (1 shl 0)
        if (pad.getSelect()) mask = mask or (1 shl 1)
        if (pad.getStart()) mask = mask or (1 shl 2)
        if (pad.getShare()) mask = mask or (1 shl 3)
        return mask
    }
}
