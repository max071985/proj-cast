package com.projcast.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AutoOffRecoveryEvaluatorTest {

    @Test
    fun recoversPendingTeardownOnSameBootOrImmediateReboot() {
        val now = 1_700_000_000_000L
        val sameBoot = AutoOffRecoveryEvaluator.evaluate(
            autoOffEnabled = true,
            pendingTeardown = PendingTeardownMarker("Stream ended", bootCount = 12, timestampMs = now - 20_000L),
            activeSession = null,
            currentBootCount = 12,
            nowMs = now,
            lastInvoluntaryExitReason = "CRASH_NATIVE"
        )
        assertNotNull(sameBoot)
        assertEquals(StreamStopReason.CRASH_RECOVERED, sameBoot!!.reason)

        val nextBoot = AutoOffRecoveryEvaluator.evaluate(
            autoOffEnabled = true,
            pendingTeardown = PendingTeardownMarker("Stream ended", bootCount = 12, timestampMs = now - 45_000L),
            activeSession = null,
            currentBootCount = 13,
            nowMs = now,
            lastInvoluntaryExitReason = null
        )
        assertNotNull(nextBoot)
        assertEquals(StreamStopReason.CRASH_RECOVERED, nextBoot!!.reason)
    }

    @Test
    fun recoversPendingTeardownWhenRtcResetsOnReboot() {
        val decision = AutoOffRecoveryEvaluator.evaluate(
            autoOffEnabled = true,
            pendingTeardown = PendingTeardownMarker("Stream went offline", bootCount = 5, timestampMs = 1_700_000_000_000L),
            activeSession = null,
            currentBootCount = 6,
            nowMs = 1_500_000L, // RTC reset to epoch + 25m before NTP sync
            lastInvoluntaryExitReason = null
        )
        assertNotNull(decision)
        assertEquals(StreamStopReason.CRASH_RECOVERED, decision!!.reason)
    }

    @Test
    fun rejectsStaleMultipleRebootOrDisabledTeardownRecovery() {
        val now = 1_700_000_000_000L
        assertNull(
            AutoOffRecoveryEvaluator.evaluate(
                autoOffEnabled = false,
                pendingTeardown = PendingTeardownMarker("Stream ended", bootCount = 10, timestampMs = now - 10_000L),
                activeSession = null,
                currentBootCount = 10,
                nowMs = now,
                lastInvoluntaryExitReason = "CRASH"
            )
        )
        assertNull(
            AutoOffRecoveryEvaluator.evaluate(
                autoOffEnabled = true,
                pendingTeardown = PendingTeardownMarker("Stream ended", bootCount = 10, timestampMs = now - 10_000L),
                activeSession = null,
                currentBootCount = 12,
                nowMs = now,
                lastInvoluntaryExitReason = null
            )
        )
        assertNull(
            AutoOffRecoveryEvaluator.evaluate(
                autoOffEnabled = true,
                pendingTeardown = PendingTeardownMarker(
                    "Stream ended",
                    bootCount = 10,
                    timestampMs = now - AutoOffRecoveryEvaluator.TEARDOWN_RECOVERY_MAX_AGE_MS - 1_000L
                ),
                activeSession = null,
                currentBootCount = 11,
                nowMs = now,
                lastInvoluntaryExitReason = null
            )
        )
    }

    @Test
    fun recoversActiveSessionOnlyOnSameBootWithInvoluntaryExit() {
        val now = 1_700_000_000_000L
        for (exitReason in listOf("LOW_MEMORY", "CRASH_NATIVE", "ANR")) {
            val decision = AutoOffRecoveryEvaluator.evaluate(
                autoOffEnabled = true,
                pendingTeardown = null,
                activeSession = ActiveSessionMarker(bootCount = 20, timestampMs = now - 30 * 60_000L),
                currentBootCount = 20,
                nowMs = now,
                lastInvoluntaryExitReason = exitReason
            )
            assertNotNull("Expected recovery for $exitReason", decision)
            assertEquals(StreamStopReason.CRASH_RECOVERED, decision!!.reason)
        }

        // Voluntary/unknown exit on same boot must not auto-off
        assertNull(
            AutoOffRecoveryEvaluator.evaluate(
                autoOffEnabled = true,
                pendingTeardown = null,
                activeSession = ActiveSessionMarker(bootCount = 20, timestampMs = now - 60_000L),
                currentBootCount = 20,
                nowMs = now,
                lastInvoluntaryExitReason = null
            )
        )

        // Normal power-off mid-stream + turn back on later (bootCount incremented) must NEVER auto-off
        assertNull(
            AutoOffRecoveryEvaluator.evaluate(
                autoOffEnabled = true,
                pendingTeardown = null,
                activeSession = ActiveSessionMarker(bootCount = 20, timestampMs = now - 60_000L),
                currentBootCount = 21,
                nowMs = now,
                lastInvoluntaryExitReason = "LOW_MEMORY"
            )
        )
    }
}
