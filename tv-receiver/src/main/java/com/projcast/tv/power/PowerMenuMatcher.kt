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
    private val DEFAULT_SHUTTING_DOWN_LABELS = setOf(
        "shutting down",
        "shutting down...",
        "powering off",
        "powering off...",
        "turning off",
        "turning off..."
    )
    private val DEFAULT_CONFIRM_LABELS = setOf("ok", "yes", "confirm")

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

    fun buildShuttingDownLabels(systemShutdownProgressLabel: String?): Set<String> {
        val sys = normalizeLabel(systemShutdownProgressLabel)
            .replace("…", "...")
        return if (sys.isNotEmpty()) {
            val stripped = sys.trimEnd('.').trim()
            DEFAULT_SHUTTING_DOWN_LABELS + sys + stripped
        } else {
            DEFAULT_SHUTTING_DOWN_LABELS
        }
    }

    fun isShuttingDownLabel(
        text: CharSequence?,
        contentDescription: CharSequence?,
        shuttingDownLabels: Set<String>
    ): Boolean {
        val candidates = listOf(normalizeLabel(text), normalizeLabel(contentDescription))
            .filter { it.isNotEmpty() }
            .map { it.replace("…", "...") }
        if (candidates.isEmpty()) return false
        return candidates.any { label ->
            val stripped = label.trimEnd('.').trim()
            label in shuttingDownLabels ||
                stripped in shuttingDownLabels ||
                label.startsWith("shutting down") ||
                label.startsWith("powering off")
        }
    }

    fun isConfirmActionLabel(
        text: CharSequence?,
        contentDescription: CharSequence?
    ): Boolean {
        val candidates = listOf(normalizeLabel(text), normalizeLabel(contentDescription))
            .filter { it.isNotEmpty() }
        if (candidates.isEmpty()) return false
        return candidates.any { it in DEFAULT_CONFIRM_LABELS }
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
