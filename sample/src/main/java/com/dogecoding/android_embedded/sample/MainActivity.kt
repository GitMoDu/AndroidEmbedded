package com.dogecoding.android_embedded.sample

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.RecyclerView
import com.dogecoding.android_embedded.sample.cloud.CloudDemoActivity
import com.dogecoding.android_embedded.sample.databinding.ActivityMainBinding
import com.dogecoding.android_embedded.sample.databinding.ItemDemoCardBinding
import com.dogecoding.android_embedded.sample.haptic.HapticDemoActivity
import com.dogecoding.android_embedded.sample.optical.OpticalScannerActivity
import com.dogecoding.android_embedded.sample.optical.OpticalScreenTransmitterActivity
import com.dogecoding.android_embedded.sample.optical.OpticalTransmitterActivity
import com.dogecoding.android_embedded.sample.orientation.OrientationDemoActivity
import com.dogecoding.android_embedded.sample.serial.SerialConsoleActivity
import com.dogecoding.android_embedded.sample.virtualpad.VirtualPadDemoActivity

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private data class DemoEntry(
        val badge: String,
        val title: String,
        val summary: String,
        val launch: () -> Unit,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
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

        val demos = listOf(
            DemoEntry(
                badge = getString(R.string.demo_optical_badge),
                title = getString(R.string.demo_optical_title),
                summary = getString(R.string.demo_optical_summary),
                launch = {
                    startActivity(Intent(this, OpticalScannerActivity::class.java))
                },
            ),
            DemoEntry(
                badge = getString(R.string.demo_optical_tx_badge),
                title = getString(R.string.demo_optical_tx_title),
                summary = getString(R.string.demo_optical_tx_summary),
                launch = {
                    startActivity(Intent(this, OpticalTransmitterActivity::class.java))
                },
            ),
            DemoEntry(
                badge = getString(R.string.demo_optical_screen_tx_badge),
                title = getString(R.string.demo_optical_screen_tx_title),
                summary = getString(R.string.demo_optical_screen_tx_summary),
                launch = {
                    startActivity(Intent(this, OpticalScreenTransmitterActivity::class.java))
                },
            ),
            DemoEntry(
                badge = getString(R.string.demo_orientation_badge),
                title = getString(R.string.demo_orientation_title),
                summary = getString(R.string.demo_orientation_summary),
                launch = {
                    startActivity(Intent(this, OrientationDemoActivity::class.java))
                },
            ),
            DemoEntry(
                badge = getString(R.string.demo_haptic_badge),
                title = getString(R.string.demo_haptic_title),
                summary = getString(R.string.demo_haptic_summary),
                launch = {
                    startActivity(Intent(this, HapticDemoActivity::class.java))
                },
            ),
            DemoEntry(
                badge = getString(R.string.demo_virtualpad_badge),
                title = getString(R.string.demo_virtualpad_title),
                summary = getString(R.string.demo_virtualpad_summary),
                launch = {
                    startActivity(Intent(this, VirtualPadDemoActivity::class.java))
                },
            ),
            DemoEntry(
                badge = getString(R.string.demo_serial_badge),
                title = getString(R.string.demo_serial_title),
                summary = getString(R.string.demo_serial_summary),
                launch = {
                    startActivity(Intent(this, SerialConsoleActivity::class.java))
                },
            ),
            DemoEntry(
                badge = getString(R.string.demo_cloud_badge),
                title = getString(R.string.demo_cloud_title),
                summary = getString(R.string.demo_cloud_summary),
                launch = {
                    startActivity(Intent(this, CloudDemoActivity::class.java))
                },
            ),
        )

        binding.demoList.adapter = DemoAdapter(demos)
    }

    private class DemoAdapter(
        private val items: List<DemoEntry>,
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
            holder.binding.root.setOnClickListener { item.launch() }
        }

        override fun getItemCount(): Int = items.size
    }
}
