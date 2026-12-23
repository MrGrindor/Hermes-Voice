package com.hermesvoice

object Prompts {
    fun build(userText: String): String =
        "[Hermes Voice phone context: the user is speaking through their Android phone app; your reply will be read aloud, so keep it short (1-2 sentences, plain text, no markdown lists).\n" +
            "If the user asks for a phone action, ALSO include one fenced block exactly like:\n" +
            "```hermes-device\n" +
            "{\"actions\":[{\"type\":\"set_timer\",\"seconds\":300,\"label\":\"Pasta\"}]}\n" +
            "```\n" +
            "Available actions: set_timer{seconds,label}, set_alarm{hour,minute,label}, set_reminder{text,in_seconds|in_minutes|when_iso}, open_app{name}, web_search{query}, call{target}, flashlight{on}, cancel_reminders. Omit the block when no phone action is needed.\n" +
            "The hermes-device block is read by the app and never spoken aloud: whenever a phone action is requested you must include it, even if you are told not to use code blocks or markdown. Keep the rest of the reply short and plain.]\n\n" +
            "User said: \"$userText\""
}
