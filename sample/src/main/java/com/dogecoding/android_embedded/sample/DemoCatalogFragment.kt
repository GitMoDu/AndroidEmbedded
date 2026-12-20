package com.dogecoding.android_embedded.sample

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import com.dogecoding.android_embedded.sample.cloud.CloudDemoFragment
import com.dogecoding.android_embedded.sample.databinding.FragmentDemoCatalogBinding
import com.dogecoding.android_embedded.sample.databinding.ItemDemoCardBinding
import com.dogecoding.android_embedded.sample.haptic.HapticDemoFragment
import com.dogecoding.android_embedded.sample.orientation.OrientationDemoFragment
import com.dogecoding.android_embedded.sample.serial.SerialConsoleFragment
import com.dogecoding.android_embedded.sample.smokesignals.optical.OpticalTransmitterFragment
import com.dogecoding.android_embedded.sample.smokesignals.optical.SampleOpticalScannerFragment
import com.dogecoding.android_embedded.sample.virtualpad.VirtualPadDemoFragment

/**
 * Root catalog fragment listing all standalone component demos hosted in [MainActivity].
 */
class DemoCatalogFragment : Fragment() {

    private var _binding: FragmentDemoCatalogBinding? = null
    private val binding: FragmentDemoCatalogBinding
        get() = checkNotNull(_binding)

    private data class DemoEntry(
        val badge: String,
        val title: String,
        val summary: String,
        val createFragment: () -> Fragment,
    )

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val b = FragmentDemoCatalogBinding.inflate(inflater, container, false)
        _binding = b
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.rootLayout.applySystemBarInsets()

        val demos = listOf(
            DemoEntry(
                badge = getString(R.string.demo_optical_badge),
                title = getString(R.string.demo_optical_title),
                summary = getString(R.string.demo_optical_summary),
                createFragment = { SampleOpticalScannerFragment() },
            ),
            DemoEntry(
                badge = getString(R.string.demo_optical_tx_badge),
                title = getString(R.string.demo_optical_tx_title),
                summary = getString(R.string.demo_optical_tx_summary),
                createFragment = { OpticalTransmitterFragment() },
            ),
            DemoEntry(
                badge = getString(R.string.demo_orientation_badge),
                title = getString(R.string.demo_orientation_title),
                summary = getString(R.string.demo_orientation_summary),
                createFragment = { OrientationDemoFragment() },
            ),
            DemoEntry(
                badge = getString(R.string.demo_haptic_badge),
                title = getString(R.string.demo_haptic_title),
                summary = getString(R.string.demo_haptic_summary),
                createFragment = { HapticDemoFragment() },
            ),
            DemoEntry(
                badge = getString(R.string.demo_virtualpad_badge),
                title = getString(R.string.demo_virtualpad_title),
                summary = getString(R.string.demo_virtualpad_summary),
                createFragment = { VirtualPadDemoFragment() },
            ),
            DemoEntry(
                badge = getString(R.string.demo_serial_badge),
                title = getString(R.string.demo_serial_title),
                summary = getString(R.string.demo_serial_summary),
                createFragment = { SerialConsoleFragment() },
            ),
            DemoEntry(
                badge = getString(R.string.demo_cloud_badge),
                title = getString(R.string.demo_cloud_title),
                summary = getString(R.string.demo_cloud_summary),
                createFragment = { CloudDemoFragment() },
            ),
        )

        binding.demoList.adapter = DemoAdapter(demos) { entry ->
            openDemo(entry.createFragment())
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class DemoAdapter(
        private val items: List<DemoEntry>,
        private val onClick: (DemoEntry) -> Unit,
    ) : RecyclerView.Adapter<DemoAdapter.ViewHolder>() {

        class ViewHolder(val binding: ItemDemoCardBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val binding = ItemDemoCardBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false,
            )
            return ViewHolder(binding)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.binding.badgeText.text = item.badge
            holder.binding.titleText.text = item.title
            holder.binding.summaryText.text = item.summary
            holder.binding.root.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size
    }
}
