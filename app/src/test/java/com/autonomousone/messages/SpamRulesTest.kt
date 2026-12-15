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

    // ── MSG-GA-002: bare domains and campaign short links ───────────────────

    @Test
    fun `a link rule recognizes bare campaign domains without scheme or www`() {
        val rule = SpamRule("1", SpamRuleType.HAS_LINK)
        for (body in listOf(
            "r.filimo.com/fsb",
            "tpfd.ir/pqAUVQ",
            "zaya.io/frs",
            "b2n.ir/yj1892",
            "u.sha.tel/1hwbyq",
            "شروع یلدای تلاش نت talashnet.com لغو11",
        )) {
            assertTrue("bare domain must match HAS_LINK: $body", SpamRules.matches(rule, "20001", body))
        }
    }

    @Test
    fun `numbers, prices, e-mails and non-TLD dotted words are not links`() {
        val rule = SpamRule("1", SpamRuleType.HAS_LINK)
        for (body in listOf(
            "مبلغ 160.000 تومان",
            "شماره پیگیری 1.234.567",
            "تاریخ 2026-12-15 ساعت 10:30",
            "ایمیل info@shop.example.com را ببینید",
            "ایمیل ali@b2n.ir",
            "فایل report.pdf را باز کنید",
            "track.example/123 بدون پروتکل",
            "بدون لینک",
        )) {
            assertFalse("must NOT match HAS_LINK: $body", SpamRules.matches(rule, "20001", body))
        }
    }

    @Test
    fun `the scheme and www forms still match alongside the bare regex`() {
        // TLD "example" is deliberately not a bare-domain TLD; only the scheme regex catches these.
        assertTrue(SpamRules.containsLink("https://shop.example"))
        assertTrue(SpamRules.containsLink("https://track.example/123"))
        assertTrue(SpamRules.containsLink("http://shop.ir/off"))
        assertTrue(SpamRules.containsLink("www.example.ir/x"))
        assertTrue(SpamRules.containsLink("bit.ly/x"))
        assertFalse(SpamRules.containsLink("shop.example/off"))
    }

    @Test
    fun `a known shortener and a short campaign path are both short links`() {
        assertTrue(SpamRules.containsShortLink("https://bit.ly/x"))
        assertTrue(SpamRules.containsShortLink("t.me/channel"))
        assertTrue(SpamRules.containsShortLink("r.filimo.com/fsb"))
        assertTrue(SpamRules.containsShortLink("tpfd.ir/pqAUVQ"))
        assertTrue(SpamRules.containsShortLink("zaya.io/frs"))
        assertTrue(SpamRules.containsShortLink("b2n.ir/yj1892"))
        assertTrue(SpamRules.containsShortLink("u.sha.tel/1hwbyq"))
        // Query/fragment and trailing punctuation do not hide a campaign token.
        assertTrue(SpamRules.containsShortLink("example.com/fsb?utm_source=sms"))
        assertTrue(SpamRules.containsShortLink("example.com/fsb،"))
        assertFalse(SpamRules.containsShortLink("talashnet.com"))
        assertFalse(SpamRules.containsShortLink("https://shop.example"))
        // The rule is length-based: any single 2–12 alnum path segment is a campaign token.
        assertTrue(SpamRules.containsShortLink("https://shop.example/offers"))
        assertFalse(SpamRules.containsShortLink("https://shop.example/campaign/offers"))
        assertFalse(SpamRules.containsShortLink("https://shop.example/offers-2026"))
        assertFalse(
            "a slug longer than 12 alnum chars is a normal page, not a campaign token",
            SpamRules.containsShortLink("https://shop.example/campaignoffers")
        )
        assertFalse("a one-character path is not a campaign token", SpamRules.containsShortLink("https://track.example/1"))
        assertTrue("2–12 alnum tokens include digits", SpamRules.containsShortLink("https://track.example/123"))
    }

    @Test
    fun `style learning hashes the domain of a bare-domain link`() {
        val keys = SpamRules.featureKeys("تخفیف ویژه r.filimo.com/fsb")
        val domainKeys = keys.filter { it.startsWith("d:") }
        assertTrue("a bare-domain campaign must contribute a domain hash", domainKeys.isNotEmpty())
        assertTrue(
            "the same campaign is recognised by style learning",
            SpamRules.learnedStyleScore(keys, "تخفیف ویژه r.filimo.com/fsb") >= 0.80f
        )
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
