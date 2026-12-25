package com.hermesvoice

import org.json.JSONArray

/** An agent the user can choose: one Hermes profile of the server. */
internal data class AgentProfile(
    val name: String,
    val displayName: String,
    val model: String,
    val isDefault: Boolean,
) {
    val label: String get() = displayName.trim().ifBlank { name }
}

/** Reads the `GET /api/profiles` response; entries without a name are skipped. */
internal fun parseAgentProfiles(body: String): List<AgentProfile> {
    val json = parseJsonOrNull(body) ?: throw HermesException("Invalid response from profiles")
    val profiles: JSONArray = json.optJSONArray("profiles")
        ?: throw HermesException("Server returned no list of agents")
    return (0 until profiles.length()).mapNotNull { index ->
        val entry = profiles.optJSONObject(index) ?: return@mapNotNull null
        val name = entry.optNonNullString("name").ifEmpty { return@mapNotNull null }
        AgentProfile(
            name = name,
            displayName = entry.optNonNullString("display_name"),
            model = entry.optNonNullString("model"),
            isDefault = entry.optBoolean("is_default", false),
        )
    }
}

internal const val SERVER_DEFAULT_AGENT_LABEL = "Server default"

/** One row of the agent picker; [value] is what [SettingsStore.agentProfile] becomes. */
internal data class AgentOption(val value: String, val label: String, val caption: String = "")

/** The rows of the agent picker. The [stored] choice is always among them, whatever the server lists. */
internal fun agentOptions(stored: String, profiles: List<AgentProfile>): List<AgentOption> = buildList {
    add(AgentOption("", SERVER_DEFAULT_AGENT_LABEL))
    profiles.distinctBy { it.name }.mapTo(this) { profile ->
        val caption = when {
            profile.model.isNotBlank() -> "${profile.name} · ${profile.model}"
            profile.label != profile.name -> profile.name
            else -> "" // would only repeat the label
        }
        AgentOption(profile.name, profile.label, caption)
    }
    if (none { it.value == stored }) add(AgentOption(stored, stored))
}

/** How the chosen agent is shown: its label, or the stored name while the server does not list it. */
internal fun agentLabel(stored: String, profiles: List<AgentProfile>): String =
    agentOptions(stored, profiles).first { it.value == stored }.label
