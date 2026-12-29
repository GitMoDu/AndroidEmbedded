package com.dogecoding.android_embedded.sample.smokesignals.optical

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toDrawable
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.setFragmentResult
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.dogecoding.android_embedded.R as LibraryR
import com.dogecoding.android_embedded.sample.R
import com.dogecoding.android_embedded.sample.databinding.DialogSamplePacketResultBinding
import kotlinx.coroutines.launch

/**
 * Modal pop-up showing a captured SmokeSignals Optical packet while scanning is paused.
 *
 * Uses a fixed header, a height-bounded scrollable body ([MaxHeightNestedScrollView]) with
 * selectable text, and a fixed footer bar with Copy and Scan Again actions so arbitrarily large
 * CFS/hex readings stay readable, scrollable, and copyable on any screen size.
 */
class SamplePacketResultDialogFragment : DialogFragment() {

    private val inspectorViewModel: SamplePacketInspectorViewModel by viewModels(
        ownerProducer = { requireParentFragment() },
    )

    private var _binding: DialogSamplePacketResultBinding? = null
    private val binding get() = _binding!!

    private var resultDispatched = false

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        return super.onCreateDialog(savedInstanceState).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = DialogSamplePacketResultBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.btnCloseResult.setOnClickListener {
            dismiss()
        }

        binding.btnScanAgain.setOnClickListener {
            dismiss()
        }

        binding.btnCopyResult.setOnClickListener {
            val state = inspectorViewModel.packetState.value
            if (!state.hasPacket) return@setOnClickListener
            val clipboard =
                requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(
                ClipData.newPlainText(
                    "SmokeSignals Packet",
                    state.copyText,
                ),
            )
            Toast.makeText(
                requireContext(),
                R.string.scanner_result_copied,
                Toast.LENGTH_SHORT,
            ).show()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                inspectorViewModel.packetState.collect { state ->
                    if (!state.hasPacket) {
                        dismissAllowingStateLoss()
                        return@collect
                    }
                    renderPacket(state)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val window = dialog?.window ?: return
        val density = resources.displayMetrics.density
        val (usableW, usableH) = usableWindowBoundsPx()

        val horizontalMargin = (24 * density).toInt()
        val maxCardWidth = (600 * density).toInt()
        val dialogWidth = (usableW - horizontalMargin).coerceAtMost(maxCardWidth).coerceAtLeast(1)
        window.setLayout(dialogWidth, ViewGroup.LayoutParams.WRAP_CONTENT)

        val reservedChromePx = (220 * density).toInt()
        val minBodyPx = (110 * density).toInt()
        val maxBodyPx = (usableH - reservedChromePx)
            .coerceAtMost((usableH * 0.65f).toInt())
            .coerceAtLeast(minBodyPx)
        binding.scrollResultBody.maxHeightPx = maxBodyPx
    }

    override fun onDismiss(dialog: DialogInterface) {
        if (!resultDispatched && isAdded) {
            resultDispatched = true
            setFragmentResult(RESULT_KEY, bundleOf())
        }
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun renderPacket(state: SamplePacketUiState) {
        val ctx = requireContext()
        val accentColorRes = when (state.severity) {
            SamplePacketSeverity.ERROR -> LibraryR.color.optical_scanner_accent_coral
            SamplePacketSeverity.WARNING -> LibraryR.color.optical_scanner_accent_amber
            SamplePacketSeverity.NORMAL -> LibraryR.color.optical_scanner_accent_green
        }
        val accentColor = ContextCompat.getColor(ctx, accentColorRes)

        binding.cardPacketResult.strokeColor = accentColor
        binding.tvResultTitle.setText(
            when (state.severity) {
                SamplePacketSeverity.ERROR -> R.string.scanner_result_title_error
                SamplePacketSeverity.WARNING -> R.string.scanner_result_title_warning
                SamplePacketSeverity.NORMAL -> R.string.scanner_result_title
            },
        )
        binding.tvResultHeader.setTextColor(accentColor)
        binding.tvResultHeader.text = state.headerText

        if (state.badgeText != null) {
            binding.tvResultBadge.setTextColor(accentColor)
            binding.tvResultBadge.text = state.badgeText
            binding.tvResultBadge.visibility = View.VISIBLE
        } else {
            binding.tvResultBadge.visibility = View.GONE
        }

        if (state.logEntriesText != null) {
            binding.tvResultLogEntries.text = state.logEntriesText
            binding.tvResultLogEntries.visibility = View.VISIBLE
        } else {
            binding.tvResultLogEntries.visibility = View.GONE
        }

        binding.tvResultDetails.text = state.detailsText
    }

    private fun usableWindowBoundsPx(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = requireActivity().windowManager.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            val width = (metrics.bounds.width() - insets.left - insets.right).coerceAtLeast(1)
            val height = (metrics.bounds.height() - insets.top - insets.bottom).coerceAtLeast(1)
            width to height
        } else {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    companion object {
        const val TAG = "SamplePacketResultDialog"
        const val RESULT_KEY = "sample_packet_result_dismissed"
    }
}
