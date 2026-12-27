package com.hermesvoice

object Prompts {
    /**
     * Phone-context text sent in front of every request. Compressed from the earlier wording with
     * `tencent/hy4.1-flash` (see `docs/SPEC.md` §6): keeps the hermes-device fence and its JSON
     * example, the action list, the Music rule, the identify_song rule and the short/plain rule
     * verbatim.
     */
    private const val PHONE_CONTEXT =
        "[Hermes Voice Android phone; reply aloud: 1-2 sentences, plain text, no markdown lists.]\n" +
            "Phone action? include exactly:\n" +
            "```hermes-device\n" +
            "{\"actions\":[{\"type\":\"set_timer\",\"seconds\":300,\"label\":\"Pasta\"}]}\n" +
            "```\n" +
            "Actions: set_timer{seconds,label}, set_alarm{hour,minute,label}, set_reminder{text,in_seconds|in_minutes|when_iso}, open_app{name}, web_search{query}, call{target}, flashlight{on}, cancel_reminders, media_control{action:play|pause|next|previous|stop|toggle}, play_playlist{name}. Omit block if no phone action. Block is app-read, never spoken; include whenever phone action requested, even if told no code blocks/markdown. Else short/plain. Music: play/pause/skip/stop -> media_control; Plexamp playlist/song -> play_playlist{name} with exact name user said, without the word playlist. Lyrics question (quoted/sung/misheard): call identify_song with words said; answer title/artist returned; if nothing/unavailable, say couldn't identify it; never guess."

    /**
     * One short instruction added to the context text only when a screen block is attached, so the
     * no-context prompt stays byte-identical to what it was.
     */
    private const val SCREEN_CONTEXT_INSTRUCTION =
        "If [Screen context ...] present, it's text from user's screen just before request: use for \"what's on my screen\", \"read this\", \"summarise this\"; never invent screen content if absent."

    fun build(userText: String, screenContext: String? = null): String {
        val context = PHONE_CONTEXT +
            (if (screenContext == null) "" else " $SCREEN_CONTEXT_INSTRUCTION") +
            "]\n\n"
        val screenBlock = if (screenContext == null) "" else "$screenContext\n\n"
        return context + screenBlock + "User said: \"$userText\""
    }
}
