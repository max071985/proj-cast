package com.projcast.tv.power

import org.junit.Assert.assertEquals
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
}
