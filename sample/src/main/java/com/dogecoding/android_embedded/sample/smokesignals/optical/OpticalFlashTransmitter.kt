package com.dogecoding.android_embedded.sample.smokesignals.optical

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol.DiscoveryProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlin.math.abs

/**
 * Snapshot of the live flash transmitter state for UI observation.
 */
data class FlashTransmitterState(
    val isTransmitting: Boolean = false,
    val looping: Boolean = false,
    val burstsCompleted: Int = 0,
    val phase: TransmitPhase = TransmitPhase.IDLE,
    val lampHigh: Boolean = false,
    val progressFraction: Float = 0f,
    val elapsedMs: Long = 0L,
    val totalDurationMs: Long = 0L,
    val currentCellIndex: Int = 0,
    val totalCells: Int = 0,
    val wireByteCount: Int = 0,
    val hasPhysicalFlash: Boolean = false,
    val flashCameraId: String? = null,
    val torchAvailable: Boolean = false,
    val usePhysicalFlash: Boolean = true,
    val torchStrengthSupported: Boolean = false,
    val torchStrengthLevel: Int = 1,
    val torchStrengthMaxLevel: Int = 1,
    val lastTransitionErrorMs: Float = 0f,
    val maxTransitionJitterMs: Float = 0f,
    val lastHalCallMs: Float = 0f,
    val maxHalCallMs: Float = 0f,
    val flashHalTooSlow: Boolean = false,
    val errorMessage: String? = null,
)

/**
 * Pure-Kotlin runtime guard that detects when the device's physical torch HAL (`setTorchMode` /
 * `turnOnTorchWithStrengthLevel`) blocks longer than the optical cell period and causes cumulative
 * schedule overrun (making the transmitted waveform un-decodable).
 *
 * Requires [maxConsecutiveOverruns] consecutive transitions whose wake lag exceeds half a cell
 * period (`0.5 * cellPeriodMs`), so isolated OS scheduling hiccups never false-trip while a
 * persistently slow torch HAL (e.g. 65 ms OFF teardown on a 25 ms cell clock) aborts cleanly
 * within the first ~200 ms of discovery.
 */
internal class FlashTimingOverrunGuard(
    cellPeriodMs: Float = DiscoveryProtocol.CELL_PERIOD_US / 1_000f,
    private val maxConsecutiveOverruns: Int = DEFAULT_MAX_CONSECUTIVE_OVERRUNS,
) {
    val overrunThresholdMs: Float = cellPeriodMs * OVERRUN_CELL_FRACTION

    var consecutiveOverruns: Int = 0
        private set
    var peakHalCallMs: Float = 0f
        private set
    var peakLagMs: Float = 0f
        private set

    fun reset() {
        consecutiveOverruns = 0
        peakHalCallMs = 0f
        peakLagMs = 0f
    }

    /**
     * Records a physical transition's schedule lag (`wakeNs - targetNs`) and blocking HAL call
     * duration. Returns `true` if the torch HAL is persistently too slow to maintain the optical
     * clock and transmission should abort.
     */
    fun recordTransition(scheduleLagMs: Float, halCallMs: Float): Boolean {
        if (halCallMs > peakHalCallMs) {
            peakHalCallMs = halCallMs
        }
        val absLag = abs(scheduleLagMs)
        if (absLag > peakLagMs) {
            peakLagMs = absLag
        }
        if (scheduleLagMs > overrunThresholdMs) {
            consecutiveOverruns++
        } else {
            consecutiveOverruns = 0
        }
        return consecutiveOverruns >= maxConsecutiveOverruns
    }

    companion object {
        const val OVERRUN_CELL_FRACTION: Float = 0.5f
        const val DEFAULT_MAX_CONSECUTIVE_OVERRUNS: Int = 3
    }
}

/**
 * Drives the phone's rear camera flash (Camera2 Torch API) with drift-free monotonic timing
 * to transmit 1-lane (`0x00`) `Inertia::Components::SmokeSignals::Optical` v1 bursts.
 *
 * Uses `CameraManager.setTorchMode` / `turnOnTorchWithStrengthLevel` (API 33+) without opening
 * a `CameraDevice`, only issuing HAL calls on actual `LOW <-> HIGH` transitions to prevent
 * unnecessary HAL overhead or flicker glitches.
 */
class OpticalFlashTransmitter(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(FlashTransmitterState())
    val state: StateFlow<FlashTransmitterState> = _state.asStateFlow()

    private var flashCameraId: String? = null
    private var torchStrengthSupported: Boolean = false
    private var torchStrengthMaxLevel: Int = 1
    @Volatile
    private var torchStrengthLevel: Int = 1
    @Volatile
    private var usePhysicalFlash: Boolean = false
    @Volatile
    private var looping: Boolean = false

    private val stopRequested = AtomicBoolean(false)
    private val torchLock = Any()
    private var workerThread: Thread? = null
    @Volatile
    private var lastAppliedTorchOn: Boolean = false
    private var callbackRegistered: Boolean = false

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeUnavailable(cameraId: String) {
            if (cameraId != flashCameraId) return
            _state.update {
                it.copy(
                    torchAvailable = false,
                    errorMessage = if (it.isTransmitting && it.usePhysicalFlash) {
                        "Flash became unavailable (camera in use by another app)"
                    } else {
                        it.errorMessage
                    },
                )
            }
        }

        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId != flashCameraId) return
            _state.update { it.copy(torchAvailable = true) }
        }
    }

    init {
        probeFlashHardware()
        try {
            cameraManager.registerTorchCallback(torchCallback, mainHandler)
            callbackRegistered = true
        } catch (_: Exception) {
            callbackRegistered = false
        }
    }

    fun setLooping(enabled: Boolean) {
        looping = enabled
        _state.update { it.copy(looping = enabled) }
    }

    fun setUsePhysicalFlash(enabled: Boolean) {
        val effective = enabled && (flashCameraId != null)
        usePhysicalFlash = effective
        if (!effective && lastAppliedTorchOn) {
            applyTorchHardware(enabled = false)
        }
        _state.update {
            it.copy(
                usePhysicalFlash = effective,
                flashHalTooSlow = if (!effective) false else it.flashHalTooSlow,
                errorMessage = if (!effective) null else it.errorMessage,
            )
        }
    }

    fun setTorchStrengthLevel(level: Int) {
        val clamped = level.coerceIn(1, torchStrengthMaxLevel)
        torchStrengthLevel = clamped
        _state.update { it.copy(torchStrengthLevel = clamped) }
    }

    /**
     * Starts transmitting [waveform]. Any previously running transmission is cleanly stopped first.
     */
    @Synchronized
    fun start(
        waveform: OpticalBurstWaveform,
        loop: Boolean = this.looping,
        leadingQuietNs: Long = DEFAULT_LEADING_QUIET_NS,
        interBurstPauseNs: Long = DEFAULT_INTER_BURST_PAUSE_NS,
    ) {
        stop()
        looping = loop
        stopRequested.set(false)

        _state.update {
            it.copy(
                isTransmitting = true,
                looping = loop,
                burstsCompleted = 0,
                phase = TransmitPhase.PRE_PAUSE,
                lampHigh = false,
                progressFraction = 0f,
                elapsedMs = 0L,
                totalDurationMs = waveform.totalDurationMs,
                currentCellIndex = 0,
                totalCells = waveform.totalCells,
                wireByteCount = waveform.wireBytes.size,
                lastTransitionErrorMs = 0f,
                maxTransitionJitterMs = 0f,
                lastHalCallMs = 0f,
                maxHalCallMs = 0f,
                flashHalTooSlow = false,
                errorMessage = null,
            )
        }

        val thread = Thread(
            { runTransmissionLoop(waveform, leadingQuietNs, interBurstPauseNs) },
            "OpticalFlashTx",
        )
        workerThread = thread
        thread.start()
    }

    /**
     * Immediately halts any active transmission and guarantees the physical flash is turned OFF.
     */
    @Synchronized
    fun stop() {
        stopRequested.set(true)
        val thread = workerThread
        workerThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            thread.interrupt()
            try {
                thread.join(500L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        forceTorchOff()
        _state.update {
            it.copy(
                isTransmitting = false,
                phase = TransmitPhase.IDLE,
                lampHigh = false,
                progressFraction = 0f,
            )
        }
    }

    /**
     * Releases resources and ensures the torch is OFF. Call from `Activity.onDestroy`.
     */
    @Synchronized
    fun shutdown() {
        stop()
        if (callbackRegistered) {
            try {
                cameraManager.unregisterTorchCallback(torchCallback)
            } catch (_: Exception) {
                // Best-effort cleanup
            }
            callbackRegistered = false
        }
    }

    private fun probeFlashHardware() {
        var rearFlashId: String? = null
        var fallbackFlashId: String? = null

        try {
            for (id in cameraManager.cameraIdList) {
                val chars = cameraManager.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                if (!hasFlash) continue
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_BACK && rearFlashId == null) {
                    rearFlashId = id
                } else if (fallbackFlashId == null) {
                    fallbackFlashId = id
                }
            }
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    hasPhysicalFlash = false,
                    usePhysicalFlash = false,
                    errorMessage = "Unable to inspect camera flash: ${e.message}",
                )
            }
            return
        }

        val chosenId = rearFlashId ?: fallbackFlashId
        flashCameraId = chosenId

        if (chosenId != null) {
            var maxLevel = 1
            var defaultLevel = 1
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try {
                    val chars = cameraManager.getCameraCharacteristics(chosenId)
                    maxLevel = chars.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1
                    defaultLevel = chars.get(CameraCharacteristics.FLASH_INFO_STRENGTH_DEFAULT_LEVEL) ?: 1
                } catch (_: Exception) {
                    maxLevel = 1
                    defaultLevel = 1
                }
            }
            torchStrengthSupported = maxLevel > 1
            torchStrengthMaxLevel = maxLevel.coerceAtLeast(1)
            // Start near a balanced mid-low strength when dimmable to minimize camera bloom & heat.
            torchStrengthLevel = if (torchStrengthSupported) {
                (maxLevel / 2).coerceIn(1, maxLevel).coerceAtMost(defaultLevel.coerceIn(1, maxLevel))
            } else {
                1
            }
            usePhysicalFlash = true
        } else {
            torchStrengthSupported = false
            torchStrengthMaxLevel = 1
            torchStrengthLevel = 1
            usePhysicalFlash = false
        }

        _state.update {
            it.copy(
                hasPhysicalFlash = chosenId != null,
                flashCameraId = chosenId,
                torchAvailable = chosenId != null,
                usePhysicalFlash = usePhysicalFlash,
                torchStrengthSupported = torchStrengthSupported,
                torchStrengthLevel = torchStrengthLevel,
                torchStrengthMaxLevel = torchStrengthMaxLevel,
            )
        }
    }

    private fun runTransmissionLoop(
        waveform: OpticalBurstWaveform,
        leadingQuietNs: Long,
        interBurstPauseNs: Long,
    ) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        } catch (_: Exception) {
            // Non-fatal if thread priority adjustment is denied
        }

        val cellPeriodMs = (waveform.segments.firstOrNull()?.durationNs ?: DiscoveryProtocol.CELL_PERIOD_NS) / 1_000_000f
        val overrunGuard = FlashTimingOverrunGuard(cellPeriodMs = cellPeriodMs)
        var burstsCompleted = 0

        try {
            // Establish a clean LOW baseline before the first discovery edge.
            forceTorchOff()
            if (leadingQuietNs > 0L) {
                val quietDeadline = System.nanoTime() + leadingQuietNs
                if (!waitUntil(quietDeadline)) return
            }

            while (!stopRequested.get()) {
                val burstStartNs = System.nanoTime()
                var logicalLevel = false
                var maxJitterMs = 0f
                var maxHalMs = 0f
                var lastErrMs = 0f
                var lastHalMs = 0f
                overrunGuard.reset()

                for (seg in waveform.segments) {
                    if (stopRequested.get()) return
                    val targetNs = burstStartNs + seg.startOffsetNs
                    if (!waitUntil(targetNs)) return

                    val isPhysicalTransition = seg.levelHigh != logicalLevel
                    var transitionErrMs = lastErrMs
                    var halMs = lastHalMs

                    if (isPhysicalTransition) {
                        val wakeNs = System.nanoTime()
                        transitionErrMs = (wakeNs - targetNs) / 1_000_000f
                        lastErrMs = transitionErrMs
                        val absErr = abs(transitionErrMs)
                        if (absErr > maxJitterMs) {
                            maxJitterMs = absErr
                        }

                        if (usePhysicalFlash) {
                            val halStartNs = System.nanoTime()
                            val ok = applyTorchHardware(seg.levelHigh)
                            halMs = (System.nanoTime() - halStartNs) / 1_000_000f
                            lastHalMs = halMs
                            if (halMs > maxHalMs) {
                                maxHalMs = halMs
                            }
                            if (!ok) return

                            if (overrunGuard.recordTransition(transitionErrMs, halMs)) {
                                val peakHal = overrunGuard.peakHalCallMs
                                _state.update {
                                    it.copy(
                                        phase = seg.phase,
                                        lampHigh = false,
                                        currentCellIndex = seg.cellIndex,
                                        lastTransitionErrorMs = transitionErrMs,
                                        maxTransitionJitterMs = maxJitterMs,
                                        lastHalCallMs = halMs,
                                        maxHalCallMs = peakHal,
                                        flashHalTooSlow = true,
                                        errorMessage = String.format(
                                            Locale.US,
                                            "Rear flash HAL is too slow for the %.0f ms (40 Hz) clock " +
                                                "(HAL up to %.1f ms, lag %.1f ms). Turn off Rear Flash to transmit via screen.",
                                            cellPeriodMs,
                                            peakHal,
                                            transitionErrMs,
                                        ),
                                    )
                                }
                                return
                            }
                        }
                        logicalLevel = seg.levelHigh
                    }

                    val elapsedMs = seg.startOffsetNs / 1_000_000L
                    val progress = if (waveform.totalDurationNs > 0L) {
                        (seg.startOffsetNs.toFloat() / waveform.totalDurationNs.toFloat()).coerceIn(0f, 1f)
                    } else {
                        1f
                    }
                    _state.update {
                        it.copy(
                            phase = seg.phase,
                            lampHigh = seg.levelHigh,
                            progressFraction = progress,
                            elapsedMs = elapsedMs,
                            currentCellIndex = seg.cellIndex,
                            lastTransitionErrorMs = transitionErrMs,
                            maxTransitionJitterMs = maxJitterMs,
                            lastHalCallMs = halMs,
                            maxHalCallMs = maxHalMs,
                        )
                    }
                }

                // Wait until the end of the final segment (trailing pause).
                if (!waitUntil(burstStartNs + waveform.totalDurationNs)) return

                forceTorchOff()
                burstsCompleted++
                _state.update {
                    it.copy(
                        burstsCompleted = burstsCompleted,
                        lampHigh = false,
                        progressFraction = 1f,
                        elapsedMs = waveform.totalDurationMs,
                        currentCellIndex = waveform.totalCells,
                    )
                }

                if (!looping || stopRequested.get()) {
                    break
                }

                _state.update {
                    it.copy(
                        phase = TransmitPhase.INTER_BURST_PAUSE,
                        lampHigh = false,
                        progressFraction = 0f,
                    )
                }
                val nextBurstDeadline = System.nanoTime() + interBurstPauseNs
                if (!waitUntil(nextBurstDeadline)) return
            }
        } finally {
            forceTorchOff()
            _state.update {
                it.copy(
                    isTransmitting = false,
                    phase = TransmitPhase.IDLE,
                    lampHigh = false,
                )
            }
        }
    }

    /**
     * Sleeps accurately until [deadlineNs] on the monotonic `System.nanoTime()` clock.
     * Returns `false` if cancellation was requested.
     */
    private fun waitUntil(deadlineNs: Long): Boolean {
        while (!stopRequested.get()) {
            val remainingNs = deadlineNs - System.nanoTime()
            if (remainingNs <= 0L) return true
            if (remainingNs > SPIN_THRESHOLD_NS) {
                val parkNs = (remainingNs - SPIN_THRESHOLD_NS).coerceAtMost(MAX_PARK_CHUNK_NS)
                LockSupport.parkNanos(parkNs)
                if (Thread.interrupted() && stopRequested.get()) {
                    return false
                }
            } else {
                Thread.yield()
            }
        }
        return false
    }

    private fun applyTorchHardware(enabled: Boolean): Boolean = synchronized(torchLock) {
        val id = flashCameraId ?: return true
        return try {
            if (enabled && torchStrengthSupported && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cameraManager.turnOnTorchWithStrengthLevel(id, torchStrengthLevel)
            } else {
                cameraManager.setTorchMode(id, enabled)
            }
            lastAppliedTorchOn = enabled
            true
        } catch (e: CameraAccessException) {
            _state.update {
                it.copy(
                    torchAvailable = false,
                    errorMessage = "Flash error: ${e.message ?: "Camera access failed"}",
                )
            }
            false
        } catch (e: SecurityException) {
            _state.update {
                it.copy(errorMessage = "Flash permission error: ${e.message}")
            }
            false
        } catch (e: IllegalArgumentException) {
            _state.update {
                it.copy(errorMessage = "Flash configuration error: ${e.message}")
            }
            false
        }
    }

    private fun forceTorchOff() = synchronized(torchLock) {
        val id = flashCameraId ?: return
        if (!lastAppliedTorchOn && !usePhysicalFlash) return
        try {
            cameraManager.setTorchMode(id, false)
        } catch (_: Exception) {
            // Best-effort shutoff
        } finally {
            lastAppliedTorchOn = false
        }
    }

    companion object {
        const val DEFAULT_LEADING_QUIET_NS: Long = 250_000_000L
        const val DEFAULT_INTER_BURST_PAUSE_NS: Long = 1_500_000_000L
        private const val SPIN_THRESHOLD_NS: Long = 1_500_000L
        private const val MAX_PARK_CHUNK_NS: Long = 15_000_000L
    }
}
