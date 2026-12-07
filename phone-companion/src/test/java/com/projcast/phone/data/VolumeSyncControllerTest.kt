package com.projcast.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeSyncControllerTest {

    @Test
    fun `initial remote sync sets UI volume and external changes update when idle`() {
        val controller = VolumeSyncController()
        assertEquals(35, controller.onRemoteVolume(35))
        assertEquals(35, controller.currentUiVolume())
        assertEquals(50, controller.onRemoteVolume(50))
        assertEquals(50, controller.currentUiVolume())
    }

    @Test
    fun `remote updates during drag or pending commit do not overwrite UI volume`() {
        val controller = VolumeSyncController()
        controller.onRemoteVolume(40)

        val (_, dragTarget) = controller.onDrag(72)
        assertEquals(72, dragTarget)
        assertEquals(72, controller.onRemoteVolume(40))
        assertEquals(72, controller.onRemoteVolume(45))

        val (_, commitTarget) = controller.onCommitStart(75)
        assertEquals(75, commitTarget)
        assertEquals(75, controller.onRemoteVolume(40))
    }

    @Test
    fun `commit settling within hardware quantization preserves UI and ignores repeated ticks`() {
        val controller = VolumeSyncController()
        controller.onRemoteVolume(40)

        val (rev, target) = controller.onCommitStart(70)
        val outcome = controller.onCommitSucceeded(rev, target, confirmedRemotePercent = 73)
        assertEquals(VolumeSyncController.CommitOutcome.Settled(73), outcome)
        assertEquals(70, controller.currentUiVolume())

        // Repeated projector ticks at 73% must not snap the UI slider from 70% to 73%
        assertEquals(70, controller.onRemoteVolume(73))
    }

    @Test
    fun `external remote change after settle updates UI volume`() {
        val controller = VolumeSyncController()
        controller.onRemoteVolume(40)

        val (rev, target) = controller.onCommitStart(70)
        controller.onCommitSucceeded(rev, target, confirmedRemotePercent = 73)
        assertEquals(70, controller.currentUiVolume())

        // Projector remote changes volume to 60%
        assertEquals(60, controller.onRemoteVolume(60))
        assertEquals(60, controller.currentUiVolume())
    }

    @Test
    fun `commit desync resets UI volume to projector volume`() {
        val controller = VolumeSyncController()
        controller.onRemoteVolume(40)

        val (rev1, target1) = controller.onCommitStart(80)
        val outcome1 = controller.onCommitSucceeded(rev1, target1, confirmedRemotePercent = 40)
        assertEquals(VolumeSyncController.CommitOutcome.Desynced(40), outcome1)
        assertEquals(40, controller.currentUiVolume())

        val (rev2, target2) = controller.onCommitStart(0)
        val outcome2 = controller.onCommitSucceeded(rev2, target2, confirmedRemotePercent = 7)
        assertEquals(VolumeSyncController.CommitOutcome.Desynced(7), outcome2)
        assertEquals(7, controller.currentUiVolume())

        val (rev3, target3) = controller.onCommitStart(100)
        val outcome3 = controller.onCommitSucceeded(rev3, target3, confirmedRemotePercent = 93)
        assertEquals(VolumeSyncController.CommitOutcome.Desynced(93), outcome3)
        assertEquals(93, controller.currentUiVolume())
    }

    @Test
    fun `commit failure reverts UI volume to last known projector volume`() {
        val controller = VolumeSyncController()
        controller.onRemoteVolume(45)

        val (rev, _) = controller.onCommitStart(85)
        val outcome = controller.onCommitFailed(rev)
        assertEquals(VolumeSyncController.CommitOutcome.FailedReverted(45), outcome)
        assertEquals(45, controller.currentUiVolume())
    }

    @Test
    fun `stale commit completion or failure is ignored when newer drag started`() {
        val controller = VolumeSyncController()
        controller.onRemoteVolume(40)

        val (rev1, target1) = controller.onCommitStart(65)
        val (rev2, dragTarget) = controller.onDrag(90)
        assertTrue(rev2 > rev1)
        assertEquals(90, dragTarget)

        assertEquals(
            VolumeSyncController.CommitOutcome.Stale,
            controller.onCommitSucceeded(rev1, target1, confirmedRemotePercent = 65)
        )
        assertEquals(90, controller.currentUiVolume())

        assertEquals(
            VolumeSyncController.CommitOutcome.Stale,
            controller.onCommitFailed(rev1)
        )
        assertEquals(90, controller.currentUiVolume())
    }

    @Test
    fun `rapid step adjustments accumulate from UI and onReconnected refreshes when idle`() {
        val controller = VolumeSyncController()
        controller.onRemoteVolume(20)

        assertEquals(25, controller.onStep(+5).second)
        assertEquals(25, controller.onRemoteVolume(20))
        assertEquals(30, controller.onStep(+5).second)
        assertEquals(35, controller.onStep(+5).second)
        val (rev, finalTarget) = controller.onStep(+5)
        assertEquals(40, finalTarget)

        val settled = controller.onCommitSucceeded(rev, finalTarget, confirmedRemotePercent = 42)
        assertEquals(VolumeSyncController.CommitOutcome.Settled(42), settled)
        assertEquals(40, controller.currentUiVolume())

        // After reconnect while idle, even an unchanged 42% remote tick re-syncs UI cleanly
        controller.onReconnected()
        assertEquals(42, controller.onRemoteVolume(42))
    }
}
