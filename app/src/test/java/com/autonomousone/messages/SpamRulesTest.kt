package com.autonomousone.messages

import com.autonomousone.messages.messaging.SpamRule
import com.autonomousone.messages.messaging.SpamRuleType
import com.autonomousone.messages.messaging.SpamRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure matching rules behind the custom-rules and adaptive-learning controls. */
class SpamRulesTest {

    @Test
    fun `sender-contains is normalized and case-insensitive`() {
        val rule = SpamRule("1", SpamRuleType.SENDER_CONTAINS, "Promo")
        assertTrue(SpamRules.matches(rule, "PROMO-SHOP", "anything"))
        assertFalse(SpamRules.matches(rule, "BANK", "anything"))
    }

    @Test
    fun `a short-code rule only matches numeric service senders`() {
        val rule = SpamRule("1", SpamRuleType.SHORT_CODE)
        assertTrue(SpamRules.matches(rule, "20001", ""))
        assertFalse(SpamRules.matches(rule, "09121234567", ""))
        assertFalse(SpamRules.matches(rule, "PROMO", ""))
    }

    @Test
    fun `keyword and phrase rules match normalized Persian text`() {
        val keyword = SpamRule("1", SpamRuleType.KEYWORD, "تخفیف")
        val phrase = SpamRule("2", SpamRuleType.PHRASE, "فروش ويژه")
        assertTrue(SpamRules.matches(keyword, "20001", "تخفیف ویژه"))
        assertTrue(SpamRules.matches(phrase, "20001", "جشنواره فروش ویژه"))
        assertFalse(SpamRules.matches(keyword, "20001", "سلام"))
    }

    @Test
    fun `a link rule matches any URL`() {
        val rule = SpamRule("1", SpamRuleType.HAS_LINK)
        assertTrue(SpamRules.matches(rule, "20001", "https://example.com"))
        assertTrue(SpamRules.matches(rule, "20001", "www.example.ir/x"))
        assertFalse(SpamRules.matches(rule, "20001", "بدون لینک"))
    }

    @Test
    fun `a regex rule matches and invalid regex fails closed`() {
        val rule = SpamRule("1", SpamRuleType.REGEX, "وام\\s*فوری")
        assertTrue(SpamRules.matches(rule, "20001", "وام فوری بدون ضامن"))
        assertFalse(SpamRules.matches(SpamRule("2", SpamRuleType.REGEX, "["), "20001", "x"))
    }

    @Test
    fun `learned phone keys match exactly but alpha keys match a prefix`() {
        assertTrue(SpamRules.learnedMatch(setOf("09121234567"), "09121234567"))
        assertTrue(SpamRules.learnedMatch(setOf("09121234567"), "+989121234567"))
        assertFalse(SpamRules.learnedMatch(setOf("09121234567"), "09121234568"))
        assertTrue(SpamRules.learnedMatch(setOf("promo-"), "PROMO-SHOP"))
    }

    @Test
    fun `an alphanumeric learned key is a stable six-character prefix`() {
        assertEquals("promo-", SpamRules.learnedKey("PROMO-SHOP"))
        assertEquals("20001", SpamRules.learnedKey("20001"))
    }
}
