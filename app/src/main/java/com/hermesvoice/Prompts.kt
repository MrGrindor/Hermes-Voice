package com.hermesvoice

object Prompts {
    /**
     * One short instruction added to the context text only when a screen block is attached, so the
     * no-context prompt stays byte-identical to what it was.
     */
    private const val SCREEN_CONTEXT_INSTRUCTION =
        "If a [Screen context ...] block is present, it is text from the user's screen just before this request: " +
            "use it to answer questions like \"what's on my screen\", \"read this\" or \"summarise this\"; " +
            "never invent screen content when the block is absent."

    fun build(userText: String, screenContext: String? = null): String {
        val context = "[Hermes Voice phone context: the user is speaking through their Android phone app; your reply will be read aloud, so keep it short (1-2 sentences, plain text, no markdown lists).\n" +
            "If the user asks for a phone action, ALSO include one fenced block exactly like:\n" +
            "```hermes-device\n" +
            "{\"actions\":[{\"type\":\"set_timer\",\"seconds\":300,\"label\":\"Pasta\"}]}\n" +
            "```\n" +
            "Available actions: set_timer{seconds,label}, set_alarm{hour,minute,label}, set_reminder{text,in_seconds|in_minutes|when_iso}, open_app{name}, web_search{query}, call{target}, flashlight{on}, cancel_reminders. Omit the block when no phone action is needed.\n" +
            "The hermes-device block is read by the app and never spoken aloud: whenever a phone action is requested you must include it, even if you are told not to use code blocks or markdown. Keep the rest of the reply short and plain. " +
            "If the user asks which song has certain lyrics (they quote, sing or mishear lines), call the identify_song tool with the words they said and answer with the title and artist it returns; if it finds nothing or the tool is unavailable, say you couldn't identify it and never guess." +
            (if (screenContext == null) "" else " $SCREEN_CONTEXT_INSTRUCTION") +
            "]\n\n"
        val screenBlock = if (screenContext == null) "" else "$screenContext\n\n"
        return context + screenBlock + "User said: \"$userText\""
    }
}
