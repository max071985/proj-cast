package com.projcast.tv.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackAutoOffTest {
    @Test
    fun playedSessionThatEndsNaturallyCountsDownForSixtySeconds() = runBlocking {
        val fixture = Fixture(this)
        fixture.timer.markPlayed()
        fixture.timer.finishSession(cleanEnd = true)
        yield()

        for (seconds in 60 downTo 1) {
            assertEquals(seconds, fixture.timer.remainingSeconds.value)
            assertFalse(fixture.offRequested)
            fixture.tick()
        }
        assertEquals(0, fixture.timer.remainingSeconds.value)
        assertTrue(fixture.offRequested)

        fixture.timer.cancel()
        assertFalse(fixture.offRequested)
    }

    @Test
    fun manualStopAndTerminalErrorsDiscardPlaybackEligibility() = runBlocking {
        val fixture = Fixture(this)
        fixture.timer.markPlayed()
        // Manual stop and terminal errors share this production path.
        fixture.timer.finishSession(cleanEnd = false)
        // A later end without actual playback cannot reuse the stopped session.
        fixture.timer.finishSession(cleanEnd = true)
        yield()

        assertEquals(0, fixture.timer.remainingSeconds.value)
        assertFalse(fixture.offRequested)
    }

    @Test
    fun naturalEndWhileOptedOutDoesNotArm() = runBlocking {
        val fixture = Fixture(this)
        fixture.enabled = false
        fixture.timer.markPlayed()
        fixture.timer.finishSession(cleanEnd = true)
        yield()

        assertEquals(0, fixture.timer.remainingSeconds.value)
        assertFalse(fixture.offRequested)
    }

    @Test
    fun unavailableHelperPreventsArmingAndEndsAnActiveCountdown() = runBlocking {
        val fixture = Fixture(this)
        fixture.helperAvailable = false
        fixture.timer.markPlayed()
        fixture.timer.finishSession(cleanEnd = true)
        yield()
        assertEquals(0, fixture.timer.remainingSeconds.value)

        fixture.helperAvailable = true
        fixture.timer.markPlayed()
        fixture.timer.finishSession(cleanEnd = true)
        yield()
        assertEquals(60, fixture.timer.remainingSeconds.value)
        fixture.helperAvailable = false
        fixture.tick()
        assertEquals(0, fixture.timer.remainingSeconds.value)
        assertFalse(fixture.offRequested)
    }

    @Test
    fun newCastCancelsBeforeResolutionAndStartsWithNoPlaybackHistory() = runBlocking {
        val fixture = Fixture(this)
        fixture.timer.markPlayed()
        fixture.timer.finishSession(cleanEnd = true)
        yield()
        repeat(59) { fixture.tick() }
        assertEquals(1, fixture.timer.remainingSeconds.value)

        // Cast admission cancels immediately, then a valid target resets the session.
        fixture.timer.cancel()
        fixture.timer.resetSession()
        fixture.tick()
        fixture.timer.finishSession(cleanEnd = true)
        yield()

        assertEquals(0, fixture.timer.remainingSeconds.value)
        assertFalse(fixture.offRequested)
    }

    private class Fixture(scope: CoroutineScope) {
        private val ticks = Channel<Unit>(Channel.UNLIMITED)
        var enabled = true
        var helperAvailable = true
        var offRequested = false
        val timer = PlaybackAutoOff(
            scope,
            enabled = { enabled && helperAvailable },
            requestOff = { offRequested = true },
            clearRequest = { offRequested = false },
            waitOneSecond = { ticks.receive() }
        )

        suspend fun tick() {
            ticks.send(Unit)
            yield()
        }
    }
}
