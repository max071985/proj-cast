package com.projcast.tv.power

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerMenuMatcherTest {

    @Test
    fun matchesPowerOffAndRejectsRestartOrOtherActions() {
        val primary = PowerMenuMatcher.buildPrimaryPowerOffLabels("Power off")
        val submenu = PowerMenuMatcher.buildSubmenuPowerLabels("Power")

        assertEquals(
            PowerMenuMatcher.MatchKind.POWER_OFF,
            PowerMenuMatcher.classifyLabel("Power off", null, primary, submenu)
        )
        assertEquals(
            PowerMenuMatcher.MatchKind.POWER_OFF,
            PowerMenuMatcher.classifyLabel("  SHUT   DOWN ", null, primary, submenu)
        )
        assertEquals(
            PowerMenuMatcher.MatchKind.POWER_OFF,
            PowerMenuMatcher.classifyLabel(null, "Shutdown", primary, submenu)
        )

        for (other in listOf("Restart", "Reboot", "Emergency", "Lockdown", "Screenshot", "Sleep")) {
            assertEquals(
                "Should not match $other",
                PowerMenuMatcher.MatchKind.NONE,
                PowerMenuMatcher.classifyLabel(other, other, primary, submenu)
            )
        }
    }

    @Test
    fun supportsLocalizedPowerOffAndSubmenuClassification() {
        val primary = PowerMenuMatcher.buildPrimaryPowerOffLabels("Apagar")
        val submenu = PowerMenuMatcher.buildSubmenuPowerLabels("Opciones de energía")

        assertEquals(
            PowerMenuMatcher.MatchKind.POWER_OFF,
            PowerMenuMatcher.classifyLabel("Apagar", null, primary, submenu)
        )
        assertEquals(
            PowerMenuMatcher.MatchKind.POWER_SUBMENU,
            PowerMenuMatcher.classifyLabel("Power", null, primary, submenu)
        )
        assertEquals(
            PowerMenuMatcher.MatchKind.POWER_SUBMENU,
            PowerMenuMatcher.classifyLabel("Opciones de energía", null, primary, submenu)
        )
    }

    @Test
    fun recognizesShuttingDownProgressAndConfirmButtonsWithoutFalsePositives() {
        val shuttingDown = PowerMenuMatcher.buildShuttingDownLabels("Apagando…")

        assertTrue(PowerMenuMatcher.isShuttingDownLabel("Shutting down...", null, shuttingDown))
        assertTrue(PowerMenuMatcher.isShuttingDownLabel("Powering off", null, shuttingDown))
        assertTrue(PowerMenuMatcher.isShuttingDownLabel("Apagando...", null, shuttingDown))
        assertFalse(PowerMenuMatcher.isShuttingDownLabel("Power off", null, shuttingDown))
        assertFalse(PowerMenuMatcher.isShuttingDownLabel("Shutdown", null, shuttingDown))
        assertFalse(PowerMenuMatcher.isShuttingDownLabel("Restart", null, shuttingDown))

        assertTrue(PowerMenuMatcher.isConfirmActionLabel("OK", null))
        assertTrue(PowerMenuMatcher.isConfirmActionLabel("Confirm", null))
        assertTrue(PowerMenuMatcher.isConfirmActionLabel("Yes", null))
        assertFalse(PowerMenuMatcher.isConfirmActionLabel("Cancel", null))
        assertFalse(PowerMenuMatcher.isConfirmActionLabel("Restart", null))
        assertFalse(PowerMenuMatcher.isConfirmActionLabel("Power off", null))
    }
}
