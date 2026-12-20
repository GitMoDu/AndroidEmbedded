package com.dogecoding.android_embedded.sample.orientation

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.dogecoding.android_embedded.inertia.components.replay.ReplayConfig
import com.dogecoding.android_embedded.inertia.components.replay.ReplayRecorder
import com.dogecoding.android_embedded.inertia.components.replay.ReplayState
import com.dogecoding.android_embedded.inertia.components.replay.database.ReplaySessionEntity
import com.dogecoding.android_embedded.inertia.components.replay.model.SurfaceDefinition
import com.dogecoding.android_embedded.inertia.components.surface.Surface
import com.dogecoding.android_embedded.sample.R
import com.dogecoding.android_embedded.sample.applySystemBarInsets
import com.dogecoding.android_embedded.sample.databinding.FragmentOrientationDemoBinding
import com.dogecoding.android_embedded.sample.navigateBack
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Interactive 3D [com.dogecoding.android_components.custom_views.orientation_visualizer.OrientationVisualizerView]
 * demo driven by either the phone's live `TYPE_ROTATION_VECTOR` IMU sensor or manual sliders,
 * paired with [ReplayRecorder] and [com.dogecoding.android_embedded.inertia.components.replay.export.ReplayExporter]
 * to record orientation surfaces to Room and export JSON or standalone offline HTML replays.
 */
class OrientationDemoFragment : Fragment(), SensorEventListener {

    private var _binding: FragmentOrientationDemoBinding? = null
    private val binding get() = _binding!!

    private lateinit var sensorManager: SensorManager
    private var rotationSensor: Sensor? = null
    private lateinit var replayRecorder: ReplayRecorder
    private val imuSurface = OrientationSurface()

    private var usePhoneImu: Boolean = true
    private var rawPitchDeg: Float = 0f
    private var rawRollDeg: Float = 0f
    private var rawYawDeg: Float = 0f

    private var tarePitchDeg: Float = 0f
    private var tareRollDeg: Float = 0f
    private var tareYawDeg: Float = 0f

    private var displayPitchDeg: Float = 0f
    private var displayRollDeg: Float = 0f
    private var displayYawDeg: Float = 0f

    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)
    private var bootCounter: Long = 1L
    private var lastSurfaceRecordMs: Long = 0L

    private lateinit var sessionAdapter: ReplaySessionAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentOrientationDemoBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.rootLayout.applySystemBarInsets()

        val context = requireContext()
        sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

        replayRecorder = ReplayRecorder(
            context = context.applicationContext,
            scope = viewLifecycleOwner.lifecycleScope,
            config = ReplayConfig(heartbeatIntervalMs = 250L),
        )

        setupVisualizer()
        setupControls()
        setupReplaySection()
    }

    override fun onResume() {
        super.onResume()
        _binding?.orientationVisualizer?.onResume()
        updateSensorRegistration()
    }

    override fun onPause() {
        super.onPause()
        sensorManager.unregisterListener(this)
        _binding?.orientationVisualizer?.onPause()
        if (replayRecorder.isRecordingActive()) {
            replayRecorder.stopSession()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun setupVisualizer() {
        binding.orientationVisualizer.setModelResource(R.raw.demo_craft)
        binding.orientationVisualizer.updateCamera(
            eyeX = 0f,
            eyeY = 1.6f,
            eyeZ = -5.6f,
            centerX = 0f,
            centerY = 0f,
            centerZ = 0f,
        )
        binding.orientationVisualizer.setGroundGridEnabled(true)
        binding.orientationVisualizer.updateScale(1.0f)
        applyOrientation(0f, 0f, 0f)
    }

    private fun setupControls() {
        binding.backButton.setOnClickListener { navigateBack() }

        if (rotationSensor == null) {
            usePhoneImu = false
            binding.sourceToggle.check(R.id.sourceManualButton)
            binding.sourceImuButton.isEnabled = false
            binding.imuNoticeText.visibility = View.VISIBLE
            binding.imuNoticeText.text = getString(R.string.orientation_no_imu_sensor)
        } else {
            usePhoneImu = true
            binding.sourceToggle.check(R.id.sourceImuButton)
            binding.imuNoticeText.visibility = View.GONE
        }
        updateSourceVisibility()

        binding.sourceToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            usePhoneImu = (checkedId == R.id.sourceImuButton)
            updateSourceVisibility()
            updateSensorRegistration()
        }

        binding.tareButton.setOnClickListener {
            tarePitchDeg = rawPitchDeg
            tareRollDeg = rawRollDeg
            tareYawDeg = rawYawDeg
            applyOrientation(0f, 0f, 0f)
        }

        binding.resetSlidersButton.setOnClickListener {
            binding.pitchSlider.value = 0f
            binding.rollSlider.value = 0f
            binding.yawSlider.value = 0f
            applyOrientation(0f, 0f, 0f)
        }

        binding.pitchSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser && !usePhoneImu) {
                applyOrientation(value, binding.rollSlider.value, binding.yawSlider.value)
            }
        }
        binding.rollSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser && !usePhoneImu) {
                applyOrientation(binding.pitchSlider.value, value, binding.yawSlider.value)
            }
        }
        binding.yawSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser && !usePhoneImu) {
                applyOrientation(binding.pitchSlider.value, binding.rollSlider.value, value)
            }
        }

        binding.gridSwitch.setOnCheckedChangeListener { _, isChecked ->
            binding.orientationVisualizer.setGroundGridEnabled(isChecked)
        }

        binding.scaleSlider.addOnChangeListener { _, value, _ ->
            binding.orientationVisualizer.updateScale(value)
        }
    }

    private fun setupReplaySection() {
        sessionAdapter = ReplaySessionAdapter(
            onExportJson = { session -> exportSession(session, html = false) },
            onExportHtml = { session -> exportSession(session, html = true) },
        )
        binding.sessionsRecycler.layoutManager = LinearLayoutManager(requireContext())
        binding.sessionsRecycler.adapter = sessionAdapter

        binding.recordButton.setOnClickListener {
            if (replayRecorder.isRecordingActive()) {
                replayRecorder.stopSession()
            } else {
                val defs = listOf(
                    SurfaceDefinition(
                        surfaceId = OrientationSurface.SURFACE_ID,
                        name = "PhoneOrientation",
                        blockCount = OrientationSurface.BLOCK_COUNT,
                        description = "Pitch, Roll, Yaw (deg) + elapsed timestamp (s)",
                    ),
                )
                replayRecorder.startSession(bootId = bootCounter++, surfaceDefinitions = defs)
                recordCurrentSurface(force = true)
            }
        }

        binding.markEventButton.setOnClickListener {
            if (replayRecorder.isRecordingActive()) {
                replayRecorder.recordEvent(
                    eventCode = 1,
                    message = String.format(
                        Locale.US,
                        "Marker P=%.1f R=%.1f Y=%.1f",
                        displayPitchDeg,
                        displayRollDeg,
                        displayYawDeg,
                    ),
                )
                Toast.makeText(requireContext(), R.string.orientation_event_marked, Toast.LENGTH_SHORT).show()
            }
        }

        replayRecorder.state.onEach { state ->
            val currentBinding = _binding ?: return@onEach
            when (state) {
                is ReplayState.Idle -> {
                    currentBinding.recordButton.text = getString(R.string.orientation_start_rec)
                    currentBinding.markEventButton.isEnabled = false
                    currentBinding.replayStatusText.text = getString(R.string.orientation_replay_idle)
                }
                is ReplayState.Recording -> {
                    currentBinding.recordButton.text = getString(R.string.orientation_stop_rec)
                    currentBinding.markEventButton.isEnabled = true
                    currentBinding.replayStatusText.text = String.format(
                        Locale.US,
                        "REC %s • %.1fs • %d frames",
                        state.sessionId,
                        state.elapsedMs / 1000.0,
                        state.frameCount,
                    )
                }
                is ReplayState.Disabled -> {
                    currentBinding.recordButton.text = getString(R.string.orientation_start_rec)
                    currentBinding.markEventButton.isEnabled = false
                    currentBinding.replayStatusText.text = getString(R.string.orientation_replay_disabled)
                }
                is ReplayState.Error -> {
                    currentBinding.recordButton.text = getString(R.string.orientation_start_rec)
                    currentBinding.markEventButton.isEnabled = false
                    currentBinding.replayStatusText.text = state.message
                }
            }
        }.launchIn(viewLifecycleOwner.lifecycleScope)

        replayRecorder.getAllSessions().onEach { sessions ->
            val currentBinding = _binding ?: return@onEach
            sessionAdapter.submitList(sessions.take(10))
            currentBinding.emptySessionsText.visibility = if (sessions.isEmpty()) View.VISIBLE else View.GONE
        }.launchIn(viewLifecycleOwner.lifecycleScope)
    }

    private fun exportSession(session: ReplaySessionEntity, html: Boolean) {
        val context = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            val dir = File(context.getExternalFilesDir("replays") ?: context.filesDir, "exports").apply { mkdirs() }
            val ext = if (html) "html" else "json"
            val outFile = File(dir, "${session.sessionId}.$ext")
            val ok = if (html) {
                replayRecorder.exporter.saveStandaloneHtmlToFile(
                    sessionId = session.sessionId,
                    outputFile = outFile,
                    projectTitle = "AndroidEmbedded Orientation Replay",
                )
            } else {
                replayRecorder.exporter.saveJsonToFile(
                    sessionId = session.sessionId,
                    outputFile = outFile,
                )
            }
            val currentBinding = _binding ?: return@launch
            if (ok) {
                currentBinding.exportResultText.visibility = View.VISIBLE
                currentBinding.exportResultText.text = getString(
                    R.string.orientation_export_saved,
                    outFile.absolutePath,
                    outFile.length() / 1024.0,
                )
            } else {
                Toast.makeText(requireContext(), R.string.orientation_export_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun updateSourceVisibility() {
        binding.manualControlsContainer.visibility = if (usePhoneImu) View.GONE else View.VISIBLE
        binding.tareButton.visibility = if (usePhoneImu) View.VISIBLE else View.GONE
    }

    private fun updateSensorRegistration() {
        sensorManager.unregisterListener(this)
        val sensor = rotationSensor
        if (usePhoneImu && sensor != null) {
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!usePhoneImu || _binding == null) return
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR &&
            event.sensor.type != Sensor.TYPE_GAME_ROTATION_VECTOR
        ) {
            return
        }
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        SensorManager.getOrientation(rotationMatrix, orientationAngles)

        rawYawDeg = Math.toDegrees(orientationAngles[0].toDouble()).toFloat()
        rawPitchDeg = Math.toDegrees(orientationAngles[1].toDouble()).toFloat()
        rawRollDeg = Math.toDegrees(orientationAngles[2].toDouble()).toFloat()

        val p = wrapAngle(rawPitchDeg - tarePitchDeg)
        val r = wrapAngle(rawRollDeg - tareRollDeg)
        val y = wrapAngle(rawYawDeg - tareYawDeg)
        applyOrientation(p, r, y)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun applyOrientation(pitch: Float, roll: Float, yaw: Float) {
        val currentBinding = _binding ?: return
        displayPitchDeg = pitch
        displayRollDeg = roll
        displayYawDeg = yaw

        currentBinding.orientationVisualizer.updateOrientation(pitch, roll, yaw)
        currentBinding.telemetryReadout.text = String.format(
            Locale.US,
            "Pitch: %+6.1f°   Roll: %+6.1f°   Yaw: %+6.1f°",
            pitch,
            roll,
            yaw,
        )
        recordCurrentSurface(force = false)
    }

    private fun recordCurrentSurface(force: Boolean) {
        if (!replayRecorder.isRecordingActive()) return
        val nowMs = SystemClock.elapsedRealtime()
        if (!force && nowMs - lastSurfaceRecordMs < 40L) return
        lastSurfaceRecordMs = nowMs

        imuSurface.update(displayPitchDeg, displayRollDeg, displayYawDeg, nowMs / 1000f)
        replayRecorder.recordSurface(OrientationSurface.SURFACE_ID, imuSurface)
    }

    private fun wrapAngle(deg: Float): Float {
        var a = deg % 360f
        if (a > 180f) a -= 360f
        if (a < -180f) a += 360f
        return a
    }

    @OptIn(ExperimentalUnsignedTypes::class)
    private class OrientationSurface : Surface(BLOCK_COUNT) {
        private var pitch: Float = 0f
        private var roll: Float = 0f
        private var yaw: Float = 0f
        private var timestampSec: Float = 0f

        fun update(p: Float, r: Float, y: Float, tsSec: Float) {
            pitch = p
            roll = r
            yaw = y
            timestampSec = tsSec
        }

        override fun getHash(): Int {
            var result = (pitch * 10f).roundToInt()
            result = 31 * result + (roll * 10f).roundToInt()
            result = 31 * result + (yaw * 10f).roundToInt()
            return result
        }

        override fun parseFromArray(byteArray: UByteArray) {
            if (byteArray.size < 16) return
            val buf = ByteBuffer.wrap(byteArray.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
            pitch = buf.float
            roll = buf.float
            yaw = buf.float
            timestampSec = buf.float
        }

        override fun getAsArray(): UByteArray {
            val buf = ByteBuffer.allocate(getPayloadSize()).order(ByteOrder.LITTLE_ENDIAN)
            buf.putFloat(pitch)
            buf.putFloat(roll)
            buf.putFloat(yaw)
            buf.putFloat(timestampSec)
            val bytes = buf.array()
            for (i in bytes.indices) {
                arrayOut[i] = bytes[i].toUByte()
            }
            return arrayOut
        }

        companion object {
            const val SURFACE_ID = 1
            const val BLOCK_COUNT = 2
        }
    }

    private class ReplaySessionAdapter(
        private val onExportJson: (ReplaySessionEntity) -> Unit,
        private val onExportHtml: (ReplaySessionEntity) -> Unit,
    ) : RecyclerView.Adapter<ReplaySessionAdapter.ViewHolder>() {

        private var items: List<ReplaySessionEntity> = emptyList()

        fun submitList(newItems: List<ReplaySessionEntity>) {
            items = newItems
            notifyDataSetChanged()
        }

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.sessionTitle)
            val meta: TextView = view.findViewById(R.id.sessionMeta)
            val jsonBtn: MaterialButton = view.findViewById(R.id.exportJsonButton)
            val htmlBtn: MaterialButton = view.findViewById(R.id.exportHtmlButton)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_replay_session, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.title.text = item.sessionId
            holder.meta.text = String.format(
                Locale.US,
                "%.1fs • %d frames • %s",
                item.durationMs / 1000.0,
                item.frameCount,
                if (item.isCompleted) "Saved" else "Recording…",
            )
            holder.jsonBtn.isEnabled = item.isCompleted
            holder.htmlBtn.isEnabled = item.isCompleted
            holder.jsonBtn.setOnClickListener { onExportJson(item) }
            holder.htmlBtn.setOnClickListener { onExportHtml(item) }
        }

        override fun getItemCount(): Int = items.size
    }
}
