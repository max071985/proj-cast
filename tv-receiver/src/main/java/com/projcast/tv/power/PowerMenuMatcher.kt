package com.projcast.tv.power

/**
 * Pure label normalization and matching for Android GlobalActions power menu items.
 */
object PowerMenuMatcher {

    enum class MatchKind {
        NONE,
        POWER_OFF,
        POWER_SUBMENU
    }

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val DEFAULT_POWER_OFF_LABELS = setOf("power off", "shut down", "shutdown")
    private val DEFAULT_POWER_SUBMENU_LABELS = setOf("power")

    fun normalizeLabel(raw: CharSequence?): String {
        if (raw == null) return ""
        return raw.toString()
            .trim()
            .replace(WHITESPACE_REGEX, " ")
            .lowercase()
    }

    fun buildPrimaryPowerOffLabels(systemPowerOffLabel: String?): Set<String> {
        val sys = normalizeLabel(systemPowerOffLabel)
        return if (sys.isNotEmpty()) {
            DEFAULT_POWER_OFF_LABELS + sys
        } else {
            DEFAULT_POWER_OFF_LABELS
        }
    }

    fun buildSubmenuPowerLabels(systemPowerOptionsLabel: String?): Set<String> {
        val sys = normalizeLabel(systemPowerOptionsLabel)
        return if (sys.isNotEmpty()) {
            DEFAULT_POWER_SUBMENU_LABELS + sys
        } else {
            DEFAULT_POWER_SUBMENU_LABELS
        }
    }

    fun classifyLabel(
        text: CharSequence?,
        contentDescription: CharSequence?,
        primaryLabels: Set<String>,
        submenuLabels: Set<String>
    ): MatchKind {
        val candidates = listOf(normalizeLabel(text), normalizeLabel(contentDescription))
            .filter { it.isNotEmpty() }
        if (candidates.isEmpty()) return MatchKind.NONE

        for (label in candidates) {
            if (label in primaryLabels) {
                return MatchKind.POWER_OFF
            }
        }
        for (label in candidates) {
            if (label in submenuLabels) {
                return MatchKind.POWER_SUBMENU
            }
        }
        return MatchKind.NONE
    }
}
