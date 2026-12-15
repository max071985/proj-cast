package com.projcast.tv.player

import kotlinx.serialization.Serializable

@Serializable
data class PendingTeardownMarker(
    val reasonLabel: String,
    val bootCount: Int,
    val timestampMs: Long
)

@Serializable
data class ActiveSessionMarker(
    val bootCount: Int,
    val timestampMs: Long
)

@Serializable
data class AutoOffLogEntry(
    val timestampMs: Long,
    val event: String,
    val detail: String
)

data class AutoOffRecoveryDecision(
    val reason: StreamStopReason,
    val detail: String
)

object AutoOffRecoveryEvaluator {
    const val TEARDOWN_RECOVERY_MAX_AGE_MS = 15L * 60_000L
    const val SAME_BOOT_RECOVERY_MAX_AGE_MS = 12L * 60L * 60_000L

    fun evaluate(
        autoOffEnabled: Boolean,
        pendingTeardown: PendingTeardownMarker?,
        activeSession: ActiveSessionMarker?,
        currentBootCount: Int,
        nowMs: Long,
        lastInvoluntaryExitReason: String?
    ): AutoOffRecoveryDecision? {
        if (!autoOffEnabled) return null

        if (pendingTeardown != null) {
            val bootMatches = if (currentBootCount >= 0 && pendingTeardown.bootCount >= 0) {
                currentBootCount == pendingTeardown.bootCount ||
                    currentBootCount == pendingTeardown.bootCount + 1
            } else {
                nowMs >= pendingTeardown.timestampMs &&
                    (nowMs - pendingTeardown.timestampMs) <= TEARDOWN_RECOVERY_MAX_AGE_MS
            }
            val withinWallClock = nowMs < pendingTeardown.timestampMs ||
                (nowMs - pendingTeardown.timestampMs) <= TEARDOWN_RECOVERY_MAX_AGE_MS
            if (bootMatches && withinWallClock) {
                return AutoOffRecoveryDecision(
                    reason = StreamStopReason.CRASH_RECOVERED,
                    detail = "Crash during teardown (${pendingTeardown.reasonLabel})"
                )
            }
        }

        if (activeSession != null &&
            currentBootCount >= 0 &&
            activeSession.bootCount == currentBootCount &&
            lastInvoluntaryExitReason != null
        ) {
            val withinWallClock = nowMs < activeSession.timestampMs ||
                (nowMs - activeSession.timestampMs) <= SAME_BOOT_RECOVERY_MAX_AGE_MS
            if (withinWallClock) {
                return AutoOffRecoveryDecision(
                    reason = StreamStopReason.CRASH_RECOVERED,
                    detail = "Process exited ($lastInvoluntaryExitReason)"
                )
            }
        }

        return null
    }
}
