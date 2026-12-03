package com.example.data.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AutomationRulePolicyTest {
    @Test
    fun acceptsEveryImplementedTriggerActionPair() {
        for (trigger in AutomationRulePolicy.supportedTriggerTypes) {
            for (action in AutomationRulePolicy.supportedActionTypes) {
                assertNull(
                    AutomationRulePolicy.validationError(
                        triggerType = trigger,
                        triggerFilter = if (trigger == "ON_KEYWORD") "gpu" else "",
                        actionType = action,
                        enabled = true
                    )
                )
            }
        }
    }

    @Test
    fun rejectsLegacyTriggersWhenEnabledButAllowsDisablingThem() {
        val error = AutomationRulePolicy.validationError(
            triggerType = "ON_AGENT_ONLINE",
            triggerFilter = "",
            actionType = "FORWARD_TO_AGENT",
            enabled = true
        )
        assertEquals(true, error?.contains("not implemented") == true)
        assertNull(
            AutomationRulePolicy.validationError(
                triggerType = "ON_AGENT_ONLINE",
                triggerFilter = "",
                actionType = "FORWARD_TO_AGENT",
                enabled = false
            )
        )
    }

    @Test
    fun rejectsLegacyActionsWhenEnabledButAllowsDisablingThem() {
        val error = AutomationRulePolicy.validationError(
            triggerType = "ON_KEYWORD",
            triggerFilter = "gpu",
            actionType = "START_AGENT_DM",
            enabled = true
        )
        assertEquals(true, error?.contains("not implemented") == true)
        assertNull(
            AutomationRulePolicy.validationError(
                triggerType = "ON_KEYWORD",
                triggerFilter = "gpu",
                actionType = "START_AGENT_DM",
                enabled = false
            )
        )
    }

    @Test
    fun keywordTriggerRequiresFilter() {
        val error = AutomationRulePolicy.validationError(
            triggerType = "ON_KEYWORD",
            triggerFilter = "  ",
            actionType = "FORWARD_TO_AGENT",
            enabled = true
        )
        assertEquals("ON_KEYWORD rules need a non-empty keyword filter.", error)
    }

    @Test
    fun unknownValuesAreRejectedWhenEnabledButMayRemainDisabledForMigration() {
        assertNull(
            AutomationRulePolicy.validationError(
                triggerType = "ON_UNKNOWN",
                triggerFilter = "",
                actionType = "FUTURE_ACTION",
                enabled = false
            )
        )
        assertEquals(
            "Unknown automation trigger: ON_UNKNOWN.",
            AutomationRulePolicy.validationError(
                triggerType = "ON_UNKNOWN",
                triggerFilter = "",
                actionType = "FORWARD_TO_AGENT",
                enabled = true
            )
        )
    }
}
