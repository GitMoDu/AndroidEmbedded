package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol

/**
 * High-level discovery / physical-layer stage reported by [FourBFiveBDecoder] and the pipeline.
 */
enum class DiscoveryStage(val label: String) {
    SEEK_DISCOVERY("SEEK"),
    TRAINING("TRAIN"),
    READING_DESCRIPTOR("DESC"),
    PAYLOAD_GUARD("HANDOVER"),
    PAYLOAD_MONOCHROME("1-LANE"),
    PAYLOAD_PARALLEL("N-LANE"),
}

/**
 * Events emitted by the shared Direct-NRZ 4B/5B decoder as it progresses through Discovery v1
 * (`1 0 1 0 1 1 0` + 5-cell Profile + 50 ms handover) and (for 1-lane `0x00`) monochrome payload symbols.
 */
sealed interface FourBFiveBDecodeEvent {
    data object None : FourBFiveBDecodeEvent

    data class TrainingLocked(val edgesMatched: Int) : FourBFiveBDecodeEvent

    data class DelimiterLocked(val version: Int = DiscoveryProtocol.VERSION) : FourBFiveBDecodeEvent

    data class DescriptorValidated(
        val descriptor: DiscoveryDescriptor,
        val discoveryStartNs: Long,
        val descriptorEndNs: Long,
        val payloadStartNs: Long,
        val prefixCells: Int = DiscoveryProtocol.PREFIX_CELLS,
    ) : FourBFiveBDecodeEvent

    data class PayloadStarted(
        val descriptor: DiscoveryDescriptor,
        val payloadStartNs: Long,
    ) : FourBFiveBDecodeEvent

    data class PayloadSymbol(
        /** Decoded 4B/5B symbol: `0..15` data nibble or [FourBFiveB.TERMINATE_SYMBOL] (`16`). */
        val symbol: Int,
        val timestampNs: Long,
    ) : FourBFiveBDecodeEvent

    data class Failed(
        val reason: String,
        val isCrcError: Boolean = false,
        val notifyUser: Boolean = true,
    ) : FourBFiveBDecodeEvent
}

class FourBFiveBDecoder(
    private val cellPeriodNs: Long = DiscoveryProtocol.CELL_PERIOD_NS,
    private val handoverPeriodNs: Long = DiscoveryProtocol.PAYLOAD_HANDOVER_NS,
    private val dataIdleTimeoutNs: Long = DiscoveryProtocol.DATA_IDLE_TIMEOUT_NS,
    private val minContrast: Float = DEFAULT_MIN_CONTRAST,
) {
    private enum class State {
        SEEK_TRAINING,
        READ_VERSION,
        READ_PROFILE,
        PAYLOAD_HANDOVER,
        PAYLOAD_MONOCHROME,
        PAYLOAD_DELEGATED_PARALLEL,
    }

    private val trainingDetector = TrainingSyncDetector(cellPeriodNs, minContrast)
    private val cellClock = NrzCellClock(cellPeriodNs, minContrast)
    private val diagRecorder = FourBFiveBDiagRecorder()

    private var state = State.SEEK_TRAINING

    private var hasLastFrame = false
    private var lastFrameTs = 0L
    private var lastFrameVal = 0f

    val lowLevel: Float
        get() = if (state == State.SEEK_TRAINING) trainingDetector.lowLevel else cellClock.lowLevel

    val highLevel: Float
        get() = if (state == State.SEEK_TRAINING) trainingDetector.highLevel else cellClock.highLevel

    var lastAggregateBrightness: Float = 0f
        private set
    var lastDiagTrace: String = ""
        private set

    private var prefixCellsElapsed = 0
    private var inHighRun = false
    private var versionHoldCount = 0
    private var syncAlternationCount = 0
    private var decodedVersion = 0

    private var groupBits = 0
    private var groupBitCount = 0

    var activeDescriptor: DiscoveryDescriptor? = null
        private set
    var discoveryStartNs: Long = 0L
        private set
    var discoveryPrefixCells: Int = DiscoveryProtocol.PREFIX_CELLS
        private set
    private var handoverStartNs = 0L
    private var payloadStartNs = 0L
    private var handoverHighStartNs = -1L
    private var handoverBrightnessScaleChanged = false

    val hasActiveTrainingRun: Boolean
        get() = state == State.SEEK_TRAINING && trainingDetector.hasActiveTrainingRun

    private val handoverEdgeMarginNs: Long
        get() = (cellPeriodNs * 16L) / 100L
    private val handoverEndMarginNs: Long
        get() = (cellPeriodNs * 12L) / 100L
    private val handoverMaxHighDurationNs: Long
        get() = (cellPeriodNs * 30L) / 100L
    private val handoverMaxFrameGapNs: Long
        get() = (handoverPeriodNs * 90L) / 100L

    fun isInHandoverInterior(timestampNs: Long): Boolean =
        state == State.PAYLOAD_HANDOVER &&
            timestampNs >= handoverStartNs + handoverEdgeMarginNs &&
            timestampNs <= payloadStartNs - handoverEndMarginNs

    fun notifyHandoverBrightnessScaleChanged() {
        if (state == State.PAYLOAD_HANDOVER) {
            handoverBrightnessScaleChanged = true
            handoverHighStartNs = -1L
        }
    }

    val currentGroupBitCount: Int
        get() = groupBitCount

    /**
     * Normalized `0f..1f` progress within the current active discovery / handover / symbol stage
     * for live UI feedback.
     */
    fun stageProgress(timestampNs: Long): Float = when (state) {
        State.SEEK_TRAINING -> 0f
        State.READ_VERSION ->
            (prefixCellsElapsed.toFloat() / DiscoveryProtocol.PREFIX_CELLS.toFloat()).coerceIn(0.15f, 1f)
        State.READ_PROFILE ->
            (groupBitCount.toFloat() / DiscoveryProtocol.PROFILE_CELLS.toFloat()).coerceIn(0f, 1f)
        State.PAYLOAD_HANDOVER -> if (handoverPeriodNs > 0L) {
            ((timestampNs - handoverStartNs).toFloat() / handoverPeriodNs.toFloat()).coerceIn(0f, 1f)
        } else {
            1f
        }
        State.PAYLOAD_MONOCHROME ->
            (groupBitCount.toFloat() / DiscoveryProtocol.CELLS_PER_GROUP.toFloat()).coerceIn(0f, 1f)
        State.PAYLOAD_DELEGATED_PARALLEL -> 0f
    }

    val stage: DiscoveryStage
        get() = when (state) {
            State.SEEK_TRAINING -> DiscoveryStage.SEEK_DISCOVERY
            State.READ_VERSION -> DiscoveryStage.TRAINING
            State.READ_PROFILE -> DiscoveryStage.READING_DESCRIPTOR
            State.PAYLOAD_HANDOVER -> DiscoveryStage.PAYLOAD_GUARD
            State.PAYLOAD_MONOCHROME -> DiscoveryStage.PAYLOAD_MONOCHROME
            State.PAYLOAD_DELEGATED_PARALLEL -> DiscoveryStage.PAYLOAD_PARALLEL
        }

    fun process(timestampNs: Long, brightness: Float): FourBFiveBDecodeEvent {
        val clampedB = brightness.coerceIn(0f, 1f)
        lastAggregateBrightness = clampedB

        if (!hasLastFrame) {
            hasLastFrame = true
            lastFrameTs = timestampNs
            lastFrameVal = clampedB
            trainingDetector.pushLevelWindow(timestampNs, clampedB)
            return FourBFiveBDecodeEvent.None
        }

        if (timestampNs <= lastFrameTs) {
            return FourBFiveBDecodeEvent.None
        }

        val frameDt = timestampNs - lastFrameTs
        val prevTs = lastFrameTs
        val prevVal = lastFrameVal

        val event: FourBFiveBDecodeEvent = when (state) {
            State.SEEK_TRAINING -> processSeekTraining(timestampNs, clampedB, prevTs, prevVal)
            State.READ_VERSION,
            State.READ_PROFILE,
            State.PAYLOAD_MONOCHROME,
            -> processEncodedCellFrame(timestampNs, clampedB, prevTs, prevVal, frameDt)
            State.PAYLOAD_HANDOVER -> processPayloadHandover(timestampNs, clampedB, prevTs, prevVal, frameDt)
            State.PAYLOAD_DELEGATED_PARALLEL -> FourBFiveBDecodeEvent.None
        }

        if (event is FourBFiveBDecodeEvent.Failed && state == State.SEEK_TRAINING) {
            processSeekTraining(timestampNs, clampedB, prevTs, prevVal)
        }

        lastFrameTs = timestampNs
        lastFrameVal = clampedB
        return event
    }

    fun recalibrateLevels(
        newLow: Float,
        newHigh: Float,
        currentBrightness: Float,
        timestampNs: Long,
    ) {
        val cur = currentBrightness.coerceIn(0f, 1f)
        cellClock.recalibrateLevels(
            newLow = newLow,
            newHigh = newHigh,
            currentBrightness = cur,
            timestampNs = timestampNs,
            resetCurrentCell = state == State.PAYLOAD_MONOCHROME,
        )
        if (state == State.SEEK_TRAINING) {
            trainingDetector.setLevels(cellClock.lowLevel, cellClock.highLevel)
        }
        lastAggregateBrightness = cur
        lastFrameVal = cur
    }

    fun reset() {
        state = State.SEEK_TRAINING
        hasLastFrame = false
        lastFrameTs = 0L
        lastFrameVal = 0f
        trainingDetector.reset()
        cellClock.reset()
        diagRecorder.reset()
        prefixCellsElapsed = 0
        inHighRun = false
        versionHoldCount = 0
        syncAlternationCount = 0
        decodedVersion = 0
        groupBits = 0
        groupBitCount = 0
        activeDescriptor = null
        discoveryStartNs = 0L
        discoveryPrefixCells = DiscoveryProtocol.PREFIX_CELLS
        handoverStartNs = 0L
        payloadStartNs = 0L
        handoverHighStartNs = -1L
        handoverBrightnessScaleChanged = false
    }

    private fun failAndResetToSeek(
        reason: String,
        isCrcError: Boolean = false,
        notifyUser: Boolean = true,
    ): FourBFiveBDecodeEvent.Failed {
        lastDiagTrace = diagRecorder.formatFailureTrace(
            stateName = state.name,
            includePayloadTail = state == State.PAYLOAD_MONOCHROME,
            lowLevel = lowLevel,
            highLevel = highLevel,
            decodedVersion = decodedVersion,
            versionHoldCount = versionHoldCount,
            groupBits = groupBits,
            groupBitCount = groupBitCount,
        )
        val savedTs = lastFrameTs
        val savedVal = lastFrameVal
        val savedHas = hasLastFrame
        reset()
        hasLastFrame = savedHas
        lastFrameTs = savedTs
        lastFrameVal = savedVal
        if (savedHas) {
            trainingDetector.pushLevelWindow(savedTs, savedVal)
        }
        return FourBFiveBDecodeEvent.Failed(reason = reason, isCrcError = isCrcError, notifyUser = notifyUser)
    }

    private fun processSeekTraining(
        timestampNs: Long,
        brightness: Float,
        prevTs: Long,
        prevVal: Float,
    ): FourBFiveBDecodeEvent {
        val lock = trainingDetector.processFrame(timestampNs, brightness, prevTs, prevVal)
            ?: return FourBFiveBDecodeEvent.None

        cellClock.lockFromTraining(
            cellStartNs = lock.cellStartNs,
            lastTransitionNs = lock.lastTransitionNs,
            lowLevel = trainingDetector.lowLevel,
            highLevel = trainingDetector.highLevel,
            timestampNs = timestampNs,
            brightness = brightness,
        )
        prefixCellsElapsed = lock.prefixCellsElapsed
        inHighRun = false
        versionHoldCount = 0
        syncAlternationCount = 0
        decodedVersion = 0
        groupBits = 0
        groupBitCount = 0
        diagRecorder.recordTrainingLock(
            edgesMatched = lock.edgesMatched,
            offsetMs = (timestampNs - lock.cellStartNs) / 1_000_000L,
            postRiseActive = lock.postRiseActive,
        )
        state = State.READ_VERSION
        return FourBFiveBDecodeEvent.TrainingLocked(edgesMatched = lock.edgesMatched)
    }

    private fun processEncodedCellFrame(
        timestampNs: Long,
        brightness: Float,
        prevTs: Long,
        prevVal: Float,
        frameDt: Long,
    ): FourBFiveBDecodeEvent {
        if (frameDt > (cellPeriodNs * 7L) / 4L) {
            return failAndResetToSeek(
                reason = "Camera frame gap (${frameDt / 1_000_000L} ms) lost cell timing",
                notifyUser = state != State.READ_VERSION,
            )
        }

        if (cellClock.lastTransitionNs > 0L && (timestampNs - cellClock.lastTransitionNs) >= dataIdleTimeoutNs) {
            val timeoutMs = dataIdleTimeoutNs / 1_000_000L
            return failAndResetToSeek(
                reason = when (state) {
                    State.PAYLOAD_MONOCHROME -> "Monochrome payload timed out (no transition for $timeoutMs ms)"
                    else -> "Discovery timed out (no transition for $timeoutMs ms)"
                },
                notifyUser = state == State.READ_PROFILE || state == State.PAYLOAD_MONOCHROME,
            )
        }

        val isDiscovery = state == State.READ_VERSION || state == State.READ_PROFILE
        val step = cellClock.stepFrame(
            timestampNs = timestampNs,
            brightness = brightness,
            prevTs = prevTs,
            prevVal = prevVal,
            isDiscovery = isDiscovery,
        )
        if (step !is CellStepResult.Completed) {
            return FourBFiveBDecodeEvent.None
        }

        if (isDiscovery) {
            diagRecorder.recordDiscoveryCell(step.decision)
        } else if (state == State.PAYLOAD_MONOCHROME) {
            diagRecorder.recordPayloadCell(step.decision)
        }

        when (step.error) {
            CellStepError.CONTRAST_LOST -> return failAndResetToSeek(
                reason = "Lost optical signal contrast",
                notifyUser = state != State.READ_VERSION,
            )
            CellStepError.TIMING_OVERRUN -> return failAndResetToSeek(
                reason = "Direct-NRZ cell timing overrun",
                notifyUser = state != State.READ_VERSION,
            )
            CellStepError.NONE -> Unit
        }

        val event = onDecodedBit(step.decision.bit, timestampNs)
        if (state == State.READ_VERSION || state == State.READ_PROFILE || state == State.PAYLOAD_MONOCHROME) {
            cellClock.recordSampleForCurrentCell(timestampNs, brightness)
        }
        return event
    }

    private fun onDecodedBit(bit: Boolean, timestampNs: Long): FourBFiveBDecodeEvent = when (state) {
        State.READ_VERSION -> onVersionBit(bit)
        State.READ_PROFILE -> onProfileBit(bit)
        State.PAYLOAD_MONOCHROME -> onMonochromePayloadBit(bit, timestampNs)
        else -> FourBFiveBDecodeEvent.None
    }

    private fun onVersionBit(bit: Boolean): FourBFiveBDecodeEvent {
        prefixCellsElapsed++
        if (bit) {
            if (!inHighRun) {
                inHighRun = true
                versionHoldCount = 0
            } else {
                versionHoldCount++
                if (versionHoldCount > MAX_VERSION_HOLDS) {
                    return failAndResetToSeek(
                        reason = "Discovery version hold exceeded maximum ($MAX_VERSION_HOLDS)",
                        notifyUser = false,
                    )
                }
            }
            return FourBFiveBDecodeEvent.None
        }

        return when {
            inHighRun && versionHoldCount >= 1 -> {
                decodedVersion = versionHoldCount
                if (decodedVersion != DiscoveryProtocol.VERSION) {
                    failAndResetToSeek(
                        reason = "Unsupported discovery version $decodedVersion (expected v${DiscoveryProtocol.VERSION})",
                        notifyUser = true,
                    )
                } else {
                    groupBits = 0
                    groupBitCount = 0
                    diagRecorder.recordVersionMarker(decodedVersion)
                    state = State.READ_PROFILE
                    FourBFiveBDecodeEvent.DelimiterLocked(version = decodedVersion)
                }
            }
            inHighRun && versionHoldCount == 0 -> {
                // Extended alternating sync pair (`1 0`) before the held `1` run.
                inHighRun = false
                syncAlternationCount++
                if (syncAlternationCount > MAX_SYNC_ALTERNATIONS) {
                    failAndResetToSeek(
                        reason = "Discovery version hold not found after extended sync",
                        notifyUser = false,
                    )
                } else {
                    FourBFiveBDecodeEvent.None
                }
            }
            else -> failAndResetToSeek(
                reason = "Discovery sync broken by consecutive LOW cells",
                notifyUser = false,
            )
        }
    }

    private fun onProfileBit(bit: Boolean): FourBFiveBDecodeEvent {
        groupBits = (groupBits shl 1) or (if (bit) 1 else 0)
        groupBitCount++
        if (groupBitCount < DiscoveryProtocol.PROFILE_CELLS) {
            return FourBFiveBDecodeEvent.None
        }

        val code5 = groupBits
        groupBits = 0
        groupBitCount = 0
        val profileId = FourBFiveB.decodeGroup(code5)
        if (profileId == FourBFiveB.INVALID_GROUP || profileId == FourBFiveB.TERMINATE_SYMBOL) {
            return failAndResetToSeek(
                reason = "Invalid 4B/5B profile symbol 0x${"%02X".format(code5)} in discovery",
                notifyUser = true,
            )
        }

        return when (val valid = DiscoveryProtocol.validateProfile(decodedVersion, profileId)) {
            is DiscoveryProtocol.ValidationResult.Invalid -> failAndResetToSeek(
                reason = valid.reason,
                notifyUser = true,
            )
            is DiscoveryProtocol.ValidationResult.Valid -> {
                val descEndNs = cellClock.cellStartNs
                val totalDiscCells = prefixCellsElapsed + DiscoveryProtocol.PROFILE_CELLS
                val discStartNs = descEndNs - totalDiscCells.toLong() * cellPeriodNs
                val payStartNs = descEndNs + handoverPeriodNs
                activeDescriptor = valid.descriptor
                discoveryStartNs = discStartNs
                discoveryPrefixCells = prefixCellsElapsed
                handoverStartNs = descEndNs
                payloadStartNs = payStartNs
                handoverHighStartNs = -1L
                handoverBrightnessScaleChanged = false
                state = State.PAYLOAD_HANDOVER
                FourBFiveBDecodeEvent.DescriptorValidated(
                    descriptor = valid.descriptor,
                    discoveryStartNs = discStartNs,
                    descriptorEndNs = descEndNs,
                    payloadStartNs = payStartNs,
                    prefixCells = prefixCellsElapsed,
                )
            }
        }
    }

    private fun onMonochromePayloadBit(bit: Boolean, timestampNs: Long): FourBFiveBDecodeEvent {
        groupBits = (groupBits shl 1) or (if (bit) 1 else 0)
        groupBitCount++
        if (groupBitCount < DiscoveryProtocol.CELLS_PER_GROUP) {
            return FourBFiveBDecodeEvent.None
        }
        val code5 = groupBits
        groupBits = 0
        groupBitCount = 0
        val symbol = FourBFiveB.decodeGroup(code5)
        return if (symbol == FourBFiveB.INVALID_GROUP) {
            failAndResetToSeek(
                reason = "Invalid 4B/5B group 0x${"%02X".format(code5)} in monochrome payload",
                notifyUser = true,
            )
        } else {
            FourBFiveBDecodeEvent.PayloadSymbol(
                symbol = symbol,
                timestampNs = timestampNs,
            )
        }
    }

    private fun processPayloadHandover(
        timestampNs: Long,
        brightness: Float,
        prevTs: Long,
        prevVal: Float,
        frameDt: Long,
    ): FourBFiveBDecodeEvent {
        val desc = activeDescriptor ?: return failAndResetToSeek("Missing descriptor in handover", notifyUser = false)

        val handoverMs = handoverPeriodNs / 1_000_000L
        if (frameDt > handoverMaxFrameGapNs) {
            return failAndResetToSeek("Camera stalled during $handoverMs ms payload handover", notifyUser = true)
        }

        if (timestampNs < payloadStartNs) {
            if (!handoverBrightnessScaleChanged) {
                val mid = (lowLevel + highLevel) * 0.5f
                val contrast = (highLevel - lowLevel).coerceAtLeast(minContrast)
                val interiorStart = handoverStartNs + handoverEdgeMarginNs
                val interiorEnd = payloadStartNs - handoverEndMarginNs
                if (timestampNs in interiorStart..interiorEnd) {
                    if (brightness > mid + contrast * 0.22f) {
                        if (handoverHighStartNs < 0L) {
                            handoverHighStartNs = timestampNs
                        } else if ((timestampNs - handoverHighStartNs) >= handoverMaxHighDurationNs) {
                            return failAndResetToSeek(
                                reason = "Signal went HIGH during $handoverMs ms payload handover",
                                notifyUser = true,
                            )
                        }
                    } else {
                        handoverHighStartNs = -1L
                    }
                }
            }
            return FourBFiveBDecodeEvent.None
        }

        if ((timestampNs - payloadStartNs) > cellPeriodNs) {
            return failAndResetToSeek("Missed payload start window after $handoverMs ms handover", notifyUser = true)
        }

        return if (desc.profile.isMonochrome) {
            state = State.PAYLOAD_MONOCHROME
            diagRecorder.resetPayloadRing()
            groupBits = 0
            groupBitCount = 0
            cellClock.startMonochromePayload(
                payloadStartNs = payloadStartNs,
                timestampNs = timestampNs,
                brightness = brightness,
                prevTs = prevTs,
                prevVal = prevVal,
            )
            FourBFiveBDecodeEvent.PayloadStarted(
                descriptor = desc,
                payloadStartNs = payloadStartNs,
            )
        } else {
            state = State.PAYLOAD_DELEGATED_PARALLEL
            FourBFiveBDecodeEvent.PayloadStarted(
                descriptor = desc,
                payloadStartNs = payloadStartNs,
            )
        }
    }

    companion object {
        private const val DEFAULT_MIN_CONTRAST = 0.08f
        private const val MAX_VERSION_HOLDS = 16
        private const val MAX_SYNC_ALTERNATIONS = 12
    }
}
