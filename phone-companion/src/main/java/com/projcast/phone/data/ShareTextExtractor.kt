package com.projcast.phone.data

object ShareTextExtractor {

    private val urlRegex = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
    private val channelRegex = Regex("""^@?[a-zA-Z0-9_]{2,25}$""")

    fun extractCastTarget(sharedText: String?): String? {
        val raw = sharedText?.trim() ?: return null
        if (raw.isEmpty()) return null

        val match = urlRegex.find(raw)
        if (match != null) {
            val cleaned = match.value.trimEnd('.', ',', ';', ')', ']', '!', '?')
            if (cleaned.length > 8) return cleaned
        }

        if (!raw.contains(' ') && channelRegex.matches(raw)) {
            return raw.removePrefix("@").lowercase()
        }

        return null
    }
}
