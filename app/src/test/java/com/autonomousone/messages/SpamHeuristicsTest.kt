package com.autonomousone.messages

import com.autonomousone.messages.messaging.SpamFilterLevel
import com.autonomousone.messages.messaging.SpamHeuristics
import com.autonomousone.messages.messaging.SpamPolicy
import com.autonomousone.messages.messaging.SpamRule
import com.autonomousone.messages.messaging.SpamRuleType
import com.autonomousone.messages.messaging.SpamRules
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The local spam heuristic must catch service-channel advertising without silencing real people,
 * banks, OTPs or receipts. The classifier tests cover the priority; these pin the score itself.
 */
class SpamHeuristicsTest {

    private fun spam(sender: String, body: String, known: Boolean = false) =
        SpamHeuristics.assess(sender, body, knownContact = known)

    @Test
    fun `a known contact is never spam even with advertising words`() {
        val result = spam("+989121234567", "تخفیف ویژه خرید کنید https://shop.example", known = true)
        assertFalse(result.isSpam)
        assertTrue(result.reasons.isEmpty())
        assertEqualsZero(result.score)
    }

    @Test
    fun `a plain discount from a service is a promotion, not spam`() {
        val result = spam("20001", "جشنواره فروش ویژه با ۵۰ درصد تخفیف")
        assertFalse(result.isSpam)
    }

    @Test
    fun `a discount with a link and a buy action from a short code is spam`() {
        val result = spam("20001", "تخفیف ویژه فقط امروز! همین حالا خرید کنید https://shop.example/off")
        assertTrue(result.isSpam)
        assertTrue(SpamHeuristics.Reason.PROMOTIONAL_LANGUAGE in result.reasons)
        assertTrue(SpamHeuristics.Reason.LINK in result.reasons)
    }

    @Test
    fun `a prize or lottery message is spam`() {
        val result = spam("20001", "تبریک! شما برنده جایزه ۵ میلیون تومان شدید")
        assertTrue(result.isSpam)
        assertTrue(SpamHeuristics.Reason.PHISHING_LANGUAGE in result.reasons)
    }

    @Test
    fun `a bank security warning without a link or action is not spam`() {
        val result = spam("20001", "رمز دوم خود را هرگز به کسی ندهید")
        assertFalse(result.isSpam)
    }

    @Test
    fun `a phishing request to send the dynamic password is spam`() {
        val result = spam("20001", "برای ادامه، رمز پویا خود را ارسال کنید")
        assertTrue(result.isSpam)
    }

    @Test
    fun `a phishing link from a short code is spam`() {
        val result = spam("20001", "حساب شما مسدود شده، برای رفع مسدودی کلیک کنید https://bit.ly/x")
        assertTrue(result.isSpam)
        assertTrue(SpamHeuristics.Reason.SHORT_LINK in result.reasons)
    }

    @Test
    fun `an unsubscribe footer keeps a marketing message out of spam`() {
        val result = spam("20001", "Big sale this week only! Reply STOP to unsubscribe")
        assertFalse(result.isSpam)
    }

    @Test
    fun `a delivery tracking message is not spam`() {
        val result = spam("20001", "سفارش شما ارسال شد. کد رهگیری: https://track.example/123")
        assertFalse(result.isSpam)
    }

    @Test
    fun `an order confirmation with a tracking link is not spam`() {
        val result = spam("20001", "خرید شما با موفقیت انجام شد. رهگیری: https://track.example/1")
        assertFalse(result.isSpam)
    }

    @Test
    fun `a neutral link from a person is not spam`() {
        val result = spam("+989121234567", "این لینک را ببین https://example.com")
        assertFalse(result.isSpam)
    }

    @Test
    fun `blank text is not spam`() {
        assertFalse(spam("20001", "   ").isSpam)
    }

    @Test
    fun `persian digits in the sender do not break the service shape`() {
        val result = spam("۲۰۰۰۱", "تخفیف ویژه خرید کنید https://shop.example")
        assertTrue(result.isSpam)
    }

    @Test
    fun `a custom keyword rule can quarantine a specific campaign`() {
        val policy = SpamPolicy(
            rules = listOf(SpamRule("1", SpamRuleType.KEYWORD, "کمپین خاص"))
        )
        val result = SpamHeuristics.assess(
            "+989121234567",
            "کمپین خاص این هفته",
            knownContact = false,
            policy = policy,
        )
        assertTrue(result.isSpam)
        assertTrue(SpamHeuristics.Reason.CUSTOM_RULE in result.reasons)
    }

    @Test
    fun `a custom sender rule matches an alphanumeric sender`() {
        val policy = SpamPolicy(
            rules = listOf(SpamRule("1", SpamRuleType.SENDER_CONTAINS, "promo"))
        )
        assertTrue(
            SpamHeuristics.assess("PROMO-SHOP", "متن عادی", false, policy).isSpam
        )
    }

    @Test
    fun `off disables the heuristic but keeps explicit rules`() {
        val off = SpamPolicy(level = SpamFilterLevel.OFF)
        assertTrue("normal mode still catches the ad", spam("20001", "تخفیف ویژه خرید کنید https://shop.example").isSpam)
        assertFalse(
            SpamHeuristics.assess("20001", "تخفیف ویژه", false, off).isSpam
        )
        val rule = SpamPolicy(
            level = SpamFilterLevel.OFF,
            rules = listOf(SpamRule("1", SpamRuleType.HAS_LINK)),
        )
        assertTrue(SpamHeuristics.assess("20001", "https://shop.example", false, rule).isSpam)
    }

    @Test
    fun `strict catches a borderline suspicious campaign that normal ignores`() {
        val body = "تخفیف ویژه https://shop.example"
        assertFalse(spam("20001", body).isSpam)
        val strict = SpamHeuristics.assess(
            "20001", body, false, SpamPolicy(level = SpamFilterLevel.STRICT)
        )
        assertTrue(strict.isSpam)
    }

    @Test
    fun `a learned alphanumeric sender boosts a suspicious message`() {
        val policy = SpamPolicy(
            level = SpamFilterLevel.STRICT,
            learnedSenders = setOf("promo-"),
        )
        val result = SpamHeuristics.assess("PROMO-SHOP", "تخفیف ویژه", false, policy)
        assertTrue(result.isSpam)
        assertTrue(SpamHeuristics.Reason.LEARNED_SENDER in result.reasons)
    }

    @Test
    fun `learned message style catches a new sender running the same campaign`() {
        val reported = "تخفیف ویژه خرید اپلیکیشن https://promo.example"
        val policy = SpamPolicy(
            level = SpamFilterLevel.NORMAL,
            learnedFeatures = SpamRules.featureKeys(reported),
        )
        val result = SpamHeuristics.assess("NEW-SENDER", reported, false, policy)
        assertTrue(result.isSpam)
        assertTrue(SpamHeuristics.Reason.LEARNED_STYLE in result.reasons)
    }

    @Test
    fun `style learning does not flag an unrelated message`() {
        val policy = SpamPolicy(
            learnedFeatures = SpamRules.featureKeys("تخفیف ویژه خرید اپلیکیشن https://promo.example")
        )
        val result = SpamHeuristics.assess("+989121234567", "سلام، فردا می‌بینمت", false, policy)
        assertFalse(result.isSpam)
    }

    @Test
    fun `a known contact is exempt from custom rules`() {
        val policy = SpamPolicy(
            rules = listOf(SpamRule("1", SpamRuleType.KEYWORD, "تخفیف"))
        )
        assertFalse(
            SpamHeuristics.assess("+989121234567", "تخفیف ویژه", true, policy).isSpam
        )
    }

    private fun assertEqualsZero(value: Float) {
        org.junit.Assert.assertEquals(0f, value, 0f)
    }
}
