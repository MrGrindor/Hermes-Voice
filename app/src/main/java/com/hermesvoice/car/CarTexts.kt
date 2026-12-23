package com.hermesvoice.car

object CarTexts {
    private val WHITESPACE = Regex("\\s+")

    internal fun collapse(text: String): String =
        text.trim().replace(WHITESPACE, " ")

    fun fit(text: String, max: Int = 80): String {
        if (max <= 0) return ""
        val collapsed = collapse(text)
        if (collapsed.length <= max) return collapsed
        val limit = max - 1
        var end = 0
        while (end < collapsed.length) {
            val cp = collapsed.codePointAt(end)
            val charCount = Character.charCount(cp)
            if (end + charCount > limit) break
            end += charCount
        }
        val prefix = collapsed.substring(0, end).trimEnd()
        return "$prefix…"
    }
}
