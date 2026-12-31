package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.dogecoding.android_embedded.R
import com.dogecoding.android_embedded.databinding.FragmentOpticalScannerBinding
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.CapturedOpticalPacket
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BitOrderMode
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.BlobLayoutPreset
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.vision.LaneCountMode
import com.google.android.material.slider.Slider
import kotlinx.coroutines.launch

/**
 * Reusable automatic-continuous optical output scanner Fragment.
 *
 * Manages the CameraX preview, [com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.view.BlobOverlayView],
 * discrete integer zoom & pinch gestures, shutter/EV controls, debug HUD, rotation lock, and camera
 * permissions. Host apps can subclass this fragment and override [onPacketCaptured],
 * [onCreateCaptureCardView], [onConfigureTopBarActions], [onNavigateBack], and [scannerConfig] to
 * integrate domain-specific packet decoding and presentation.
 */
open class OpticalScannerFragment : Fragment() {

    private var _binding: FragmentOpticalScannerBinding? = null
    private val binding get() = _binding!!

    protected val scannerViewModel: OpticalScannerViewModel by viewModels()

    protected open val scannerConfig: OpticalScannerConfig = OpticalScannerConfig()

    private var cameraBound = false
    private var suppressControlCallbacks = false

    private var zoomController: ViewfinderZoomController? = null
    private var hudRenderer: OpticalScannerHudRenderer? = null

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            binding.layoutPermissionOverlay.visibility = View.GONE
            bindCameraIfPermitted()
        } else {
            binding.layoutPermissionOverlay.visibility = View.VISIBLE
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentOpticalScannerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val config = scannerConfig
        scannerViewModel.debugLogTag = config.debugLogTag

        binding.tvScannerTitle.text = config.title
        binding.tvPermissionRationale.text = config.permissionRationale
        binding.btnBack.visibility = if (config.showBackButton) View.VISIBLE else View.GONE

        onConfigureTopBarActions(binding.layoutTopExtraActions)
        binding.layoutTopExtraActions.visibility =
            if (binding.layoutTopExtraActions.childCount > 0) View.VISIBLE else View.GONE

        val captureCardView = onCreateCaptureCardView(layoutInflater, binding.layoutCaptureCardSlot)
        if (captureCardView != null) {
            if (captureCardView.parent == null) {
                binding.layoutCaptureCardSlot.addView(captureCardView)
            }
            binding.layoutCaptureCardSlot.visibility = View.VISIBLE
        } else {
            binding.layoutCaptureCardSlot.visibility = View.GONE
        }

        // Keep fillCenter viewport transform synced to exact viewfinder container pixels
        // (shared by both CameraX PreviewView and Camera2 high-speed TextureView).
        binding.viewfinderContainer.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            scannerViewModel.updateViewportSize(v.width, v.height)
        }
        binding.viewfinderContainer.post {
            _binding?.viewfinderContainer?.let { vf ->
                scannerViewModel.updateViewportSize(vf.width, vf.height)
            }
        }

        val viewScope = viewLifecycleOwner.lifecycleScope
        zoomController = ViewfinderZoomController(
            binding = binding,
            lifecycleScope = viewScope,
            currentZoomFactor = { scannerViewModel.uiState.value.zoomFactor },
            confirmedZoomRatio = { scannerViewModel.uiState.value.camera.confirmedZoomRatio },
            onRequestZoomFactor = { scannerViewModel.setZoomFactor(it) },
        ).also { it.attachPinchGesture() }

        hudRenderer = OpticalScannerHudRenderer(
            binding = binding,
            lifecycleScope = viewScope,
            config = config,
        ).also { it.buildBitStripCells() }

        applySystemBarInsets()
        setupControls()
        checkCameraPermissionAndBind()
        observeFlows()
    }

    override fun onResume() {
        super.onResume()
        requireActivity().window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyRotationLock(scannerViewModel.uiState.value.rotationLocked)
    }

    override fun onPause() {
        super.onPause()
        requireActivity().window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    protected open fun onNavigateBack() {
        requireActivity().onBackPressedDispatcher.onBackPressed()
    }

    protected open fun onConfigureTopBarActions(container: LinearLayout) = Unit

    protected open fun onCreateCaptureCardView(
        inflater: LayoutInflater,
        container: ViewGroup,
    ): View? = null

    protected open fun isCaptureCardVisible(): Boolean = false

    protected open fun onPacketCaptured(
        packet: CapturedOpticalPacket,
        captureSequence: Long,
    ) = Unit

    protected open fun onScannerUiStateRendered(state: OpticalScannerUiState) = Unit

    protected fun setScanningPaused(paused: Boolean) {
        scannerViewModel.setScanningPaused(paused)
    }

    protected fun refreshScannerHud() {
        if (_binding == null) return
        hudRenderer?.render(scannerViewModel.uiState.value, isCaptureCardVisible())
    }

    protected fun triggerCaptureHaptic() {
        val root = _binding?.root ?: return
        val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        root.performHapticFeedback(constant)
    }

    protected fun triggerStreamStartHaptic() {
        val root = _binding?.root ?: return
        root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun applySystemBarInsets() {
        val topCard = binding.cardTopHud
        val bottomHud = binding.layoutBottomHud
        val topLp = topCard.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val bottomLp = bottomHud.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val baseTop = topLp.topMargin
        val baseTopStart = topLp.marginStart
        val baseTopEnd = topLp.marginEnd
        val baseBottom = bottomLp.bottomMargin
        val baseBottomStart = bottomLp.marginStart
        val baseBottomEnd = bottomLp.marginEnd

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            (topCard.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.topMargin = baseTop + bars.top
                lp.marginStart = baseTopStart + bars.left
                lp.marginEnd = baseTopEnd + bars.right
                topCard.layoutParams = lp
            }
            (bottomHud.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.bottomMargin = baseBottom + bars.bottom
                lp.marginStart = baseBottomStart + bars.left
                lp.marginEnd = baseBottomEnd + bars.right
                bottomHud.layoutParams = lp
            }
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    private fun applyRotationLock(locked: Boolean) {
        val act = activity ?: return
        val desired = if (locked) {
            ActivityInfo.SCREEN_ORIENTATION_LOCKED
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        if (act.requestedOrientation != desired) {
            act.requestedOrientation = desired
        }
    }

    private fun setupControls() {
        binding.btnBack.setOnClickListener {
            onNavigateBack()
        }

        binding.btnToggleControls.setOnClickListener {
            scannerViewModel.toggleControlsExpanded()
        }

        binding.btnToggleDebug.setOnClickListener {
            val enabled = scannerViewModel.toggleDebugMode()
            Toast.makeText(
                requireContext(),
                if (enabled) "Debug mode ON (live luminance + hex stream)" else "Debug mode OFF",
                Toast.LENGTH_SHORT,
            ).show()
        }

        binding.btnDebugCopy.setOnClickListener {
            val report = scannerViewModel.buildDebugReport(scannerConfig.debugReportTitle)
            val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(scannerConfig.debugReportTitle, report))
            Toast.makeText(requireContext(), "Debug snapshot copied to clipboard", Toast.LENGTH_SHORT).show()
        }

        binding.btnDebugClear.setOnClickListener {
            scannerViewModel.clearDebugBuffers()
        }

        binding.btnRotationLock.setOnClickListener {
            val nowLocked = scannerViewModel.toggleRotationLocked()
            applyRotationLock(nowLocked)
            Toast.makeText(
                requireContext(),
                if (nowLocked) "Rotation locked" else "Rotation unlocked — rotate freely",
                Toast.LENGTH_SHORT,
            ).show()
        }

        binding.btnGrantCamera.setOnClickListener {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }

        binding.btnUnsupportedFpsBack.setOnClickListener {
            onNavigateBack()
        }

        binding.btnRetryHighFps.setOnClickListener {
            cameraBound = false
            binding.layoutUnsupportedFpsOverlay.visibility = View.GONE
            bindCameraIfPermitted()
        }

        binding.switchAutoTrack.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            scannerViewModel.setAutoTrackingEnabled(isChecked)
        }

        binding.switchDampenedCapture.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            scannerViewModel.setDampenedManualCapture(isChecked)
        }

        binding.chipGroupRxLayout.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressControlCallbacks) return@setOnCheckedStateChangeListener
            val preset = when (checkedIds.firstOrNull()) {
                R.id.chip_rx_vertical -> BlobLayoutPreset.VERTICAL_STRIP
                else -> BlobLayoutPreset.HORIZONTAL_STRIP
            }
            scannerViewModel.selectLayoutPreset(preset)
        }

        binding.chipGroupLaneCount.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressControlCallbacks) return@setOnCheckedStateChangeListener
            val mode = when (checkedIds.firstOrNull()) {
                R.id.chip_lanes_1 -> LaneCountMode.LANES_1
                R.id.chip_lanes_2 -> LaneCountMode.LANES_2
                R.id.chip_lanes_4 -> LaneCountMode.LANES_4
                R.id.chip_lanes_8 -> LaneCountMode.LANES_8
                R.id.chip_lanes_16 -> LaneCountMode.LANES_16
                R.id.chip_lanes_32 -> LaneCountMode.LANES_32
                R.id.chip_lanes_64 -> LaneCountMode.LANES_64
                else -> LaneCountMode.AUTO
            }
            scannerViewModel.selectLaneCountMode(mode)
        }

        binding.chipGroupBitOrder.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressControlCallbacks) return@setOnCheckedStateChangeListener
            val mode = when (checkedIds.firstOrNull()) {
                R.id.chip_order_fwd -> BitOrderMode.FORWARD
                R.id.chip_order_rev -> BitOrderMode.REVERSED
                else -> BitOrderMode.AUTO
            }
            scannerViewModel.selectBitOrderMode(mode)
        }

        binding.sliderExposure.addOnSliderTouchListener(
            object : Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(slider: Slider) {
                    hudRenderer?.isDraggingShutterSlider = true
                }

                override fun onStopTrackingTouch(slider: Slider) {
                    hudRenderer?.isDraggingShutterSlider = false
                }
            },
        )

        binding.sliderExposure.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                val cam = scannerViewModel.uiState.value.camera
                if (cam.manualExposureActive) {
                    scannerViewModel.updateExposurePresetIndex(value.toInt())
                } else {
                    scannerViewModel.updateExposureCompensation(value.toInt())
                }
            }
        }

        binding.btnShutterAuto.setOnClickListener {
            zoomController?.performTickHaptic()
            scannerViewModel.enableAutoShutterRanging()
        }
    }

    private fun checkCameraPermissionAndBind() {
        val granted = ContextCompat.checkSelfPermission(
            requireContext(),
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            binding.layoutPermissionOverlay.visibility = View.GONE
            bindCameraIfPermitted()
        } else {
            binding.layoutPermissionOverlay.visibility = View.VISIBLE
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun bindCameraIfPermitted() {
        if (cameraBound) return
        cameraBound = true
        scannerViewModel.bindCamera(
            context = requireContext(),
            lifecycleOwner = viewLifecycleOwner,
            surfaceProvider = binding.previewView.surfaceProvider,
        )
    }

    private fun observeFlows() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    scannerViewModel.uiState.collect { state ->
                        renderUiState(state)
                    }
                }
                launch {
                    scannerViewModel.scannerEvents.collect { event ->
                        hudRenderer?.showSlideNotification(event)
                    }
                }
            }
        }
    }

    private fun renderUiState(state: OpticalScannerUiState) {
        val ctx = requireContext()
        val pipeline = state.pipeline
        val camera = state.camera

        val unsupportedVis = if (camera.unsupportedFps) View.VISIBLE else View.GONE
        if (binding.layoutUnsupportedFpsOverlay.visibility != unsupportedVis) {
            binding.layoutUnsupportedFpsOverlay.visibility = unsupportedVis
        }
        if (camera.unsupportedFps) {
            val detail = camera.errorMessage
                ?: "At least 60 fps capture is required to decode the 40 Hz SmokeSignals Optical clock."
            if (binding.tvUnsupportedFpsDetail.text != detail) {
                binding.tvUnsupportedFpsDetail.text = detail
            }
        }

        binding.blobOverlayView.updateState(
            newRegions = pipeline.regions,
            newSnapshot = pipeline.latestSnapshot,
            newStatus = pipeline.status,
            newBitOrderMode = state.bitOrderMode,
            newActiveDirection = pipeline.activeDirection,
            newCutoutQuad = pipeline.cutoutQuad,
            newTrackingStatus = pipeline.trackingStatus,
            newActiveProfile = pipeline.activeProfile,
            newDebugMode = state.debugMode,
            newDiscoveryStage = pipeline.discoveryStage,
            newBytesReceived = pipeline.bytesReceivedInBurst,
            newSymbolsReceived = pipeline.symbolsReceivedInBurst,
            newDiscoveryStepProgress = pipeline.discoveryStepProgress,
            newSymbolCellProgress = pipeline.symbolCellProgress,
        )

        zoomController?.render(
            zoomFactors = camera.availableZoomFactors,
            activeZoom = state.zoomFactor,
            confirmedRatio = camera.confirmedZoomRatio,
        )

        applyRotationLock(state.rotationLocked)
        binding.btnRotationLock.setImageResource(
            if (state.rotationLocked) {
                R.drawable.optical_scanner_ic_screen_lock_rotation
            } else {
                R.drawable.optical_scanner_ic_screen_rotation
            },
        )
        binding.btnRotationLock.setColorFilter(
            ContextCompat.getColor(
                ctx,
                if (state.rotationLocked) {
                    R.color.optical_scanner_accent_cyan
                } else {
                    R.color.optical_scanner_text_secondary
                },
            ),
        )
        binding.btnRotationLock.contentDescription =
            if (state.rotationLocked) "Unlock screen rotation" else "Lock screen rotation"

        binding.btnToggleDebug.setTextColor(
            ContextCompat.getColor(
                ctx,
                if (state.debugMode) {
                    R.color.optical_scanner_accent_amber
                } else {
                    R.color.optical_scanner_text_secondary
                },
            ),
        )

        val packet = pipeline.lastCapturedPacket
        val captureSeq = pipeline.captureSequence
        if (packet != null && captureSeq > 0L && state.lastHandledCaptureSeq != captureSeq) {
            scannerViewModel.markCaptureHandled(captureSeq)
            triggerCaptureHaptic()
            onPacketCaptured(packet, captureSeq)
        }

        hudRenderer?.render(state, isCaptureCardVisible())

        val streamSessionId = pipeline.streamSessionId
        if (streamSessionId > 0L &&
            pipeline.isValidStreamActive &&
            state.lastHandledStreamSessionId != streamSessionId
        ) {
            scannerViewModel.markStreamStartedHandled(streamSessionId)
            triggerStreamStartHaptic()
            hudRenderer?.pulseStreamStarted()
        }

        renderAdvancedControlsPanel(state)
        onScannerUiStateRendered(state)
    }

    private fun renderAdvancedControlsPanel(state: OpticalScannerUiState) {
        val controlsVis = if (state.controlsExpanded) View.VISIBLE else View.GONE
        if (binding.cardControlsPanel.visibility != controlsVis) {
            binding.cardControlsPanel.visibility = controlsVis
        }
        if (!state.controlsExpanded) return

        val camera = state.camera
        suppressControlCallbacks = true
        if (binding.switchAutoTrack.isChecked != state.autoTrackingEnabled) {
            binding.switchAutoTrack.isChecked = state.autoTrackingEnabled
        }
        val manualGuideVis = if (state.autoTrackingEnabled) View.GONE else View.VISIBLE
        if (binding.layoutManualGuideOrientation.visibility != manualGuideVis) {
            binding.layoutManualGuideOrientation.visibility = manualGuideVis
        }
        if (binding.switchDampenedCapture.isEnabled != camera.supportsManualExposure) {
            binding.switchDampenedCapture.isEnabled = camera.supportsManualExposure
        }
        val dampChecked = camera.supportsManualExposure && camera.manualExposureActive
        if (binding.switchDampenedCapture.isChecked != dampChecked) {
            binding.switchDampenedCapture.isChecked = dampChecked
        }
        val layoutChipId = when (state.selectedLayoutPreset) {
            BlobLayoutPreset.HORIZONTAL_STRIP -> R.id.chip_rx_horizontal
            BlobLayoutPreset.VERTICAL_STRIP -> R.id.chip_rx_vertical
        }
        if (binding.chipGroupRxLayout.checkedChipId != layoutChipId) {
            binding.chipGroupRxLayout.check(layoutChipId)
        }
        val laneCountChipId = when (state.laneCountMode) {
            LaneCountMode.AUTO -> R.id.chip_lanes_auto
            LaneCountMode.LANES_1 -> R.id.chip_lanes_1
            LaneCountMode.LANES_2 -> R.id.chip_lanes_2
            LaneCountMode.LANES_4 -> R.id.chip_lanes_4
            LaneCountMode.LANES_8 -> R.id.chip_lanes_8
            LaneCountMode.LANES_16 -> R.id.chip_lanes_16
            LaneCountMode.LANES_32 -> R.id.chip_lanes_32
            LaneCountMode.LANES_64 -> R.id.chip_lanes_64
        }
        if (binding.chipGroupLaneCount.checkedChipId != laneCountChipId) {
            binding.chipGroupLaneCount.check(laneCountChipId)
        }
        val bitOrderChipId = when (state.bitOrderMode) {
            BitOrderMode.AUTO -> R.id.chip_order_auto
            BitOrderMode.FORWARD -> R.id.chip_order_fwd
            BitOrderMode.REVERSED -> R.id.chip_order_rev
        }
        if (binding.chipGroupBitOrder.checkedChipId != bitOrderChipId) {
            binding.chipGroupBitOrder.check(bitOrderChipId)
        }
        suppressControlCallbacks = false
    }

    override fun onDestroyView() {
        super.onDestroyView()
        zoomController?.destroy()
        zoomController = null
        hudRenderer?.destroy()
        hudRenderer = null
        val act = activity
        if (act != null && !act.isChangingConfigurations) {
            act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        cameraBound = false
        _binding = null
    }
}
