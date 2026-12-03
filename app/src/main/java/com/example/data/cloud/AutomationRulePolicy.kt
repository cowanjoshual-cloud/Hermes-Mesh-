package com.example.data.cloud

/**
 * Keeps the automation editor, execution engine, cloud writes and Firestore rules aligned.
 *
 * The evaluator currently implements only message/keyword triggers and forwarding, TTS,
 * and theme-preset actions. Older schema values remain recognized so existing rules can
 * be disabled safely, but they cannot be enabled until their execution paths exist.
 */
object AutomationRulePolicy {
    val supportedTriggerTypes = setOf("ON_MESSAGE_RECEIVED", "ON_KEYWORD")
    val supportedActionTypes = setOf("FORWARD_TO_AGENT", "SPEAK_TTS", "APPLY_THEME_PRESET")

    private val knownTriggerTypes = supportedTriggerTypes + setOf("ON_AGENT_ONLINE", "ON_MANUAL_BUTTON")
    private val knownActionTypes = supportedActionTypes + setOf("SEND_PROMPT", "START_AGENT_DM")

    fun validationError(
        triggerType: String,
        triggerFilter: String,
        actionType: String,
        enabled: Boolean
    ): String? {
        // Disabled legacy/future rules are inert and must remain disable-able for migration.
        if (!enabled) return null
        if (triggerType !in knownTriggerTypes) {
            return "Unknown automation trigger: $triggerType."
        }
        if (actionType !in knownActionTypes) {
            return "Unknown automation action: $actionType."
        }

        if (triggerType !in supportedTriggerTypes) {
            return "Automation trigger $triggerType is not implemented yet; keep the rule disabled."
        }
        if (actionType !in supportedActionTypes) {
            return "Automation action $actionType is not implemented yet; keep the rule disabled."
        }
        if (triggerType == "ON_KEYWORD" && triggerFilter.isBlank()) {
            return "ON_KEYWORD rules need a non-empty keyword filter."
        }
        return null
    }
}
