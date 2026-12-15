package com.projcast.tv.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackAutoOffControllerTest {

    @Test
    fun naturalEndCountsDownAndTriggersShutdownOnce() = runBlocking {
        val fixture = Fixture(this)
        fixture.controller.markActivePlayback()
        fixture.controller.onStreamStopped(StreamStopReason.NATURAL_END)
        yield()

        for (sec in 60 downTo 1) {
            assertEquals(sec, fixture.controller.state.value.remainingSeconds)
            assertEquals(60, fixture.controller.state.value.totalSeconds)
            assertEquals("Stream ended", fixture.controller.state.value.reason)
            assertEquals(0, fixture.shutdownCount)
            fixture.tick()
        }

        assertEquals(0, fixture.controller.state.value.remainingSeconds)
        assertEquals(1, fixture.shutdownCount)
        assertTrue(fixture.controller.state.value.isPoweringOff)
        assertEquals(PlaybackAutoOffController.POWERING_OFF_MESSAGE, fixture.controller.state.value.reason)
    }

    @Test
    fun offlineStallAndRemoteDisconnectAllTriggerCountdownAfterPlayback() = runBlocking {
        for (reason in listOf(
            StreamStopReason.STREAM_OFFLINE,
            StreamStopReason.STREAM_STALLED,
            StreamStopReason.REMOTE_DISCONNECTED,
            StreamStopReason.CRASH_RECOVERED
        )) {
            val fixture = Fixture(this)
            fixture.graceSeconds = 30
            fixture.controller.markActivePlayback()
            fixture.controller.onStreamStopped(reason)
            yield()

            assertEquals(30, fixture.controller.state.value.remainingSeconds)
            assertEquals(reason.label, fixture.controller.state.value.reason)
            repeat(30) { fixture.tick() }
            assertEquals(1, fixture.shutdownCount)
        }
    }

    @Test
    fun manualStopAndInitialLoadErrorNeverArmAndClearEligibility() = runBlocking {
        for (reason in listOf(
            StreamStopReason.USER_MANUAL,
            StreamStopReason.INITIAL_LOAD_ERROR
        )) {
            val fixture = Fixture(this)
            fixture.controller.markActivePlayback()
            fixture.controller.onStreamStopped(reason)
            // A subsequent natural end without new active playback must not arm.
            fixture.controller.onStreamStopped(StreamStopReason.NATURAL_END)
            yield()

            assertEquals(0, fixture.controller.state.value.remainingSeconds)
            assertEquals(0, fixture.shutdownCount)
            assertFalse(fixture.controller.hadActivePlayback)
        }
    }

    @Test
    fun optOutPreventsArmingAndCancelsActiveCountdown() = runBlocking {
        val fixture = Fixture(this)
        fixture.enabled = false
        fixture.controller.markActivePlayback()
        fixture.controller.onStreamStopped(StreamStopReason.NATURAL_END)
        yield()
        assertEquals(0, fixture.controller.state.value.remainingSeconds)
        assertEquals(0, fixture.shutdownCount)

        fixture.enabled = true
        fixture.controller.markActivePlayback()
        fixture.controller.onStreamStopped(StreamStopReason.NATURAL_END)
        yield()
        assertEquals(60, fixture.controller.state.value.remainingSeconds)

        fixture.enabled = false
        fixture.controller.onEnabledChanged(false)
        yield()
        assertEquals(0, fixture.controller.state.value.remainingSeconds)
        assertEquals(0, fixture.shutdownCount)
    }

    @Test
    fun unavailablePowerServiceRecordsSetupErrorAndCancelsIfDisconnectedMidCountdown() = runBlocking {
        val fixture = Fixture(this)
        fixture.powerReady = false
        fixture.controller.markActivePlayback()
        fixture.controller.onStreamStopped(StreamStopReason.NATURAL_END)
        yield()

        assertEquals(0, fixture.controller.state.value.remainingSeconds)
        assertEquals(PlaybackAutoOffController.SETUP_REQUIRED_MESSAGE, fixture.controller.state.value.error)
        assertEquals(0, fixture.shutdownCount)

        fixture.powerReady = true
        fixture.controller.onPowerControlReadyChanged(true)
        assertNull(fixture.controller.state.value.error)

        fixture.controller.markActivePlayback()
        fixture.controller.onStreamStopped(StreamStopReason.NATURAL_END)
        yield()
        assertEquals(60, fixture.controller.state.value.remainingSeconds)

        fixture.powerReady = false
        fixture.controller.onPowerControlReadyChanged(false)
        assertEquals(0, fixture.controller.state.value.remainingSeconds)
        assertEquals(PlaybackAutoOffController.DISCONNECTED_MESSAGE, fixture.controller.state.value.error)
        assertEquals(0, fixture.shutdownCount)
    }

    @Test
    fun poweringOffStateClearsOnCancelFailureOrDisconnect() = runBlocking {
        val fixture = Fixture(this)
        fixture.controller.markPoweringOff()
        assertTrue(fixture.controller.state.value.isPoweringOff)

        fixture.controller.cancel()
        assertFalse(fixture.controller.state.value.isPoweringOff)

        fixture.controller.markPoweringOff()
        assertTrue(fixture.controller.state.value.isPoweringOff)
        fixture.controller.reportShutdownFailure("Power menu failed")
        assertFalse(fixture.controller.state.value.isPoweringOff)
        assertEquals("Power menu failed", fixture.controller.state.value.error)

        fixture.controller.markPoweringOff()
        assertTrue(fixture.controller.state.value.isPoweringOff)
        fixture.powerReady = false
        fixture.controller.onPowerControlReadyChanged(false)
        assertFalse(fixture.controller.state.value.isPoweringOff)
        assertEquals(PlaybackAutoOffController.DISCONNECTED_MESSAGE, fixture.controller.state.value.error)
    }

    @Test
    fun cancelAndResetSessionStopCountdownBeforeShutdown() = runBlocking {
        val fixture = Fixture(this)
        fixture.controller.markActivePlayback()
        fixture.controller.onStreamStopped(StreamStopReason.NATURAL_END)
        yield()
        repeat(59) { fixture.tick() }
        assertEquals(1, fixture.controller.state.value.remainingSeconds)

        fixture.controller.cancel()
        assertEquals(0, fixture.controller.state.value.remainingSeconds)
        assertEquals(0, fixture.shutdownCount)

        fixture.controller.markActivePlayback()
        fixture.controller.onStreamStopped(StreamStopReason.NATURAL_END)
        yield()
        assertEquals(60, fixture.controller.state.value.remainingSeconds)

        fixture.controller.resetSession()
        assertEquals(0, fixture.controller.state.value.remainingSeconds)
        assertFalse(fixture.controller.hadActivePlayback)
        assertEquals(0, fixture.shutdownCount)
    }

    @Test
    fun supportsAllGracePresets() = runBlocking {
        for (preset in listOf(30, 60, 120, 300)) {
            val fixture = Fixture(this)
            fixture.graceSeconds = preset
            fixture.controller.markActivePlayback()
            fixture.controller.onStreamStopped(StreamStopReason.NATURAL_END)
            yield()

            assertEquals(preset, fixture.controller.state.value.remainingSeconds)
            assertEquals(preset, fixture.controller.state.value.totalSeconds)
            repeat(preset) { fixture.tick() }
            assertEquals(1, fixture.shutdownCount)
            assertTrue(fixture.controller.state.value.remainingSeconds == 0)
        }
    }

    private class Fixture(scope: CoroutineScope) {
        private val ticks = Channel<Unit>(Channel.UNLIMITED)
        var enabled = true
        var graceSeconds = 60
        var powerReady = true
        var shutdownCount = 0

        val controller = PlaybackAutoOffController(
            scope = scope,
            isEnabled = { enabled },
            graceSecondsProvider = { graceSeconds },
            isPowerControlReady = { powerReady },
            onTriggerShutdown = { shutdownCount++ },
            waitOneSecond = { ticks.receive() }
        )

        suspend fun tick() {
            ticks.send(Unit)
            yield()
        }
    }
}
