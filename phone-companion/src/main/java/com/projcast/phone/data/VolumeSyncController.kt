package com.projcast.phone.data

import kotlin.math.abs

/**
 * Coordinates UI-prioritized volume state against asynchronous projector state broadcasts.
 * Keeps the user's slider/volume-key value stable while dragging or settling, tolerates
 * discrete hardware volume step quantization, and reverts on failure or real desync.
 */
class VolumeSyncController(
    initialVolumePercent: Int = 100,
    private val maxHardwareStepTolerance: Int = MAX_HARDWARE_STEP_TOLERANCE
) {

    sealed class CommitOutcome {
        data class Settled(val projectorPercent: Int) : CommitOutcome()
        data class Desynced(val projectorPercent: Int) : CommitOutcome()
        data class FailedReverted(val revertedPercent: Int) : CommitOutcome()
        data object Stale : CommitOutcome()
    }

    private var uiVolumePercent: Int = initialVolumePercent.coerceIn(0, 100)
    private var remoteVolumePercent: Int = initialVolumePercent.coerceIn(0, 100)
    private var settledRemoteVolumePercent: Int? = null
    private var isDragging: Boolean = false
    private var pendingCommitRevision: Long? = null
    private var revision: Long = 0L

    @Synchronized
    fun currentUiVolume(): Int = uiVolumePercent

    @Synchronized
    fun currentRemoteVolume(): Int = remoteVolumePercent

    @Synchronized
    fun onReconnected() {
        if (!isDragging && pendingCommitRevision == null) {
            settledRemoteVolumePercent = null
        }
    }

    @Synchronized
    fun onRemoteVolume(remotePercent: Int): Int {
        val clamped = remotePercent.coerceIn(0, 100)
        remoteVolumePercent = clamped
        if (isDragging || pendingCommitRevision != null) {
            return uiVolumePercent
        }
        if (settledRemoteVolumePercent == null || clamped != settledRemoteVolumePercent) {
            uiVolumePercent = clamped
            settledRemoteVolumePercent = clamped
        }
        return uiVolumePercent
    }

    @Synchronized
    fun onDrag(percent: Int): Pair<Long, Int> {
        val clamped = percent.coerceIn(0, 100)
        isDragging = true
        pendingCommitRevision = null
        revision++
        uiVolumePercent = clamped
        return revision to clamped
    }

    @Synchronized
    fun onCommitStart(percent: Int): Pair<Long, Int> {
        val clamped = percent.coerceIn(0, 100)
        isDragging = false
        revision++
        pendingCommitRevision = revision
        uiVolumePercent = clamped
        return revision to clamped
    }

    @Synchronized
    fun onStep(deltaPercent: Int): Pair<Long, Int> {
        val next = (uiVolumePercent + deltaPercent).coerceIn(0, 100)
        isDragging = false
        revision++
        pendingCommitRevision = revision
        uiVolumePercent = next
        return revision to next
    }

    @Synchronized
    fun onCommitSucceeded(
        commitRevision: Long,
        targetPercent: Int,
        confirmedRemotePercent: Int
    ): CommitOutcome {
        val clampedRemote = confirmedRemotePercent.coerceIn(0, 100)
        remoteVolumePercent = clampedRemote
        if (commitRevision != revision) {
            return CommitOutcome.Stale
        }
        pendingCommitRevision = null
        settledRemoteVolumePercent = clampedRemote
        val clampedTarget = targetPercent.coerceIn(0, 100)
        return if (isWithinHardwareTolerance(clampedTarget, clampedRemote)) {
            uiVolumePercent = clampedTarget
            CommitOutcome.Settled(clampedRemote)
        } else {
            uiVolumePercent = clampedRemote
            CommitOutcome.Desynced(clampedRemote)
        }
    }

    @Synchronized
    fun onCommitFailed(commitRevision: Long): CommitOutcome {
        if (commitRevision != revision) {
            return CommitOutcome.Stale
        }
        isDragging = false
        pendingCommitRevision = null
        uiVolumePercent = remoteVolumePercent
        settledRemoteVolumePercent = remoteVolumePercent
        return CommitOutcome.FailedReverted(remoteVolumePercent)
    }

    private fun isWithinHardwareTolerance(targetPercent: Int, remotePercent: Int): Boolean {
        if (targetPercent == 0 && remotePercent != 0) return false
        if (targetPercent == 100 && remotePercent != 100) return false
        return abs(remotePercent - targetPercent) <= maxHardwareStepTolerance
    }

    companion object {
        const val MAX_HARDWARE_STEP_TOLERANCE = 10
    }
}
