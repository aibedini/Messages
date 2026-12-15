package com.autonomousone.messages

import com.autonomousone.messages.messaging.SpamFilterLevel
import com.autonomousone.messages.messaging.SpamHeuristics
import com.autonomousone.messages.messaging.SpamPolicy
import com.autonomousone.messages.messaging.SpamRule
import com.autonomousone.messages.messaging.SpamRuleType
import com.autonomousone.messages.messaging.SpamRules
import org.junit.Assert.assertEquals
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

    // ── MSG-GA-002: real campaign SMS from the live GOD AI database ─────────
    //
    // These are the exact bodies that motivated the shared heuristic. The two real ones came from
    // the service sender 989810004044 (an unknown mobile number, so +0.10 person-like, not
    // SERVICE_SENDER); the other live examples are short-code style campaigns (20001 → +0.10).
    // Scores are pinned so the GOD AI Go classifier can be checked against the same numbers.

    @Test
    fun `the Filimo school campaign from a mobile sender is spam at NORMAL`() {
        val body = "اشتراک رایگان برای شما 🎁 با فیلیمو مدرسه درس‌هاتو راحت‌تر یاد بگیر 🎒 کد تخفیف: flmom r.filimo.com/fsb لغو 11"
        val result = spam("+989810004044", body)

        assertTrue("Filimo campaign must be spam, got ${result.score}", result.isSpam)
        assertEquals("clamped campaign score", 1.0f, result.score, 0.005f)
        assertTrue(SpamHeuristics.Reason.PROMOTIONAL_LANGUAGE in result.reasons)
        assertTrue("bare domain r.filimo.com/fsb is a link", SpamHeuristics.Reason.LINK in result.reasons)
        assertTrue("campaign path /fsb is a short link", SpamHeuristics.Reason.SHORT_LINK in result.reasons)
        assertTrue("یاد بگیر is a call to action", SpamHeuristics.Reason.CALL_TO_ACTION in result.reasons)
        assertTrue("لغو 11 is an opt-out footer", SpamHeuristics.Reason.OPT_OUT in result.reasons)
        assertTrue("link + promo + لغو 11 is a bulk-ad footer", SpamHeuristics.Reason.BULK_OPT_OUT in result.reasons)
    }

    @Test
    fun `the Filimo campaign still scores spam with the stored تخیف typo`() {
        // The canonical stored body has been reported with the typo "تخیف" instead of "تخفیف".
        // The other campaign signals (اشتراک/رایگان, bare link, CTA, bulk footer) still clear NORMAL.
        val body = "اشتراک رایگان برای شما 🎁 با فیلیمو مدرسه درس‌هاتو راحت‌تر یاد بگیر 🎒 کد تخیف: flmom r.filimo.com/fsb لغو 11"
        val result = spam("+989810004044", body)

        assertTrue("typo variant must still be spam, got ${result.score}", result.isSpam)
        assertTrue(SpamHeuristics.Reason.LINK in result.reasons)
        assertTrue(SpamHeuristics.Reason.SHORT_LINK in result.reasons)
        assertTrue(SpamHeuristics.Reason.BULK_OPT_OUT in result.reasons)
    }

    @Test
    fun `the Tapsi Food campaign is spam at NORMAL`() {
        val body = "تا ۵۰٪ تخفیف بیشتر 🍔 چله تایم تپسی فود 🎈 tpfd.ir/pqAUVQ لغو 11"
        val result = spam("+989810004044", body)

        assertTrue("Tapsi Food campaign must be spam, got ${result.score}", result.isSpam)
        assertEquals("0.39 promo + 0.20 link + 0.15 short + 0.10 sender - 0.15 opt-out + 0.25 bulk",
            0.94f, result.score, 0.005f)
        assertTrue(SpamHeuristics.Reason.PROMOTIONAL_LANGUAGE in result.reasons)
        assertTrue(SpamHeuristics.Reason.LINK in result.reasons)
        assertTrue(SpamHeuristics.Reason.SHORT_LINK in result.reasons)
        assertTrue(SpamHeuristics.Reason.BULK_OPT_OUT in result.reasons)
        // "تخفیف بیشتر" has no buy/click verb on its own; the CTA is not what makes this spam.
        assertFalse(SpamHeuristics.Reason.CALL_TO_ACTION in result.reasons)
    }

    @Test
    fun `the zaya short-link restaurant discount is spam at NORMAL`() {
        val body = "160 000 تومان تخفیف سفارش از رستوران فارسی کد 3x9pk فقط امروز سفارش از اسنپفود https zaya.io/frs"
        val result = spam("20001", body)

        assertTrue("zaya campaign must be spam, got ${result.score}", result.isSpam)
        assertEquals("0.32 promo + 0.20 link + 0.15 short + 0.15 CTA + 0.10 sender",
            0.92f, result.score, 0.005f)
        assertTrue("bare domain after a bare https token", SpamHeuristics.Reason.LINK in result.reasons)
        assertTrue("campaign path /frs is a short link", SpamHeuristics.Reason.SHORT_LINK in result.reasons)
        assertFalse("no opt-out footer here", SpamHeuristics.Reason.BULK_OPT_OUT in result.reasons)
    }

    @Test
    fun `the talashnet Yalda campaign is spam at NORMAL`() {
        // The example that forced "تخفیف ویژه" into PROMO: with only "تخفیف" it scores 0.65.
        val body = "شروع یلدای تلاش نت بازی شانس تخفیف ویژه talashnet.com لغو11"
        val result = spam("20001", body)

        assertTrue("talashnet campaign must be spam, got ${result.score}", result.isSpam)
        assertEquals("0.32 promo + 0.20 link + 0.10 sender - 0.15 opt-out + 0.25 bulk",
            0.72f, result.score, 0.005f)
        assertTrue(SpamHeuristics.Reason.LINK in result.reasons)
        assertTrue(SpamHeuristics.Reason.BULK_OPT_OUT in result.reasons)
        assertFalse("talashnet.com has no short path token", SpamHeuristics.Reason.SHORT_LINK in result.reasons)
    }

    @Test
    fun `the installment TV and internet campaign is spam at NORMAL`() {
        val body = "خرید قسطی انواع تلویزیون اشتراک فیلیمو و100گیگ اینترنت b2n.ir/yj1892"
        val result = spam("20001", body)

        assertTrue("b2n installment campaign must be spam, got ${result.score}", result.isSpam)
        assertEquals("0.32 promo + 0.20 link + 0.15 short + 0.15 CTA + 0.10 sender",
            0.92f, result.score, 0.005f)
        assertTrue(SpamHeuristics.Reason.LINK in result.reasons)
        assertTrue(SpamHeuristics.Reason.SHORT_LINK in result.reasons)
        assertTrue(SpamHeuristics.Reason.CALL_TO_ACTION in result.reasons)
        assertFalse("no opt-out footer", SpamHeuristics.Reason.BULK_OPT_OUT in result.reasons)
    }

    @Test
    fun `the shelter campaign with a percentage discount is spam at NORMAL`() {
        val body = "بازگشایی فروش شلتر کلود ... با کد تخفیفمون 10% تخفیف خرید سرویس ..."
        val result = spam("20001", body)

        assertTrue(
            "0.70 must be spam at NORMAL (0.45 promo incl. 10% + 0.15 CTA + 0.10 sender), got ${result.score}",
            result.isSpam
        )
        assertTrue(SpamHeuristics.Reason.PROMOTIONAL_LANGUAGE in result.reasons)
        assertTrue(SpamHeuristics.Reason.CALL_TO_ACTION in result.reasons)
    }

    // ── MSG-GA-002: bulk-footer and percentage rules ────────────────────────

    @Test
    fun `a Persian bulk-ad footer without a link stays below the threshold`() {
        // The +0.25 bulk bonus must require a LINK as well as promotional copy. Here promo + opt-out
        // + sender = 0.39 - 0.15 + 0.10 = 0.34; a bonus would have made it spam.
        val result = spam("20001", "تخفیف ویژه فقط امروز لغو 11")

        assertFalse(result.isSpam)
        assertTrue(SpamHeuristics.Reason.OPT_OUT in result.reasons)
        assertFalse(
            "bulk bonus requires a link, not just a footer",
            SpamHeuristics.Reason.BULK_OPT_OUT in result.reasons
        )
        assertEquals(0.34f, result.score, 0.005f)
    }

    @Test
    fun `a bulk-ad footer without promotional copy never fires the bonus`() {
        val result = spam("20001", "https://example.com/x لغو 11")

        assertFalse(result.isSpam)
        assertFalse("promoHits must be > 0 for the bulk bonus", SpamHeuristics.Reason.BULK_OPT_OUT in result.reasons)
        assertEquals("neutral message reset stays 0", 0f, result.score, 0f)
    }

    @Test
    fun `a bulk footer that is not an opt-out word still needs a link and promo`() {
        // "پیامک تبلیغاتی" is in the bulk list but NOT in the opt-out list: +0.25 with no -0.15.
        val result = spam("20001", "تخفیف ویژه https://shop.example/off پیامک تبلیغاتی")

        assertTrue(result.isSpam)
        assertTrue(SpamHeuristics.Reason.BULK_OPT_OUT in result.reasons)
        assertFalse(SpamHeuristics.Reason.OPT_OUT in result.reasons)
    }

    @Test
    fun `a percentage discount alone counts as one promotional hit`() {
        val result = spam("20001", "50% off today")

        assertTrue(SpamHeuristics.Reason.PROMOTIONAL_LANGUAGE in result.reasons)
        assertFalse("0.25 promo + 0.10 sender is far below NORMAL", result.isSpam)
        assertEquals(0.35f, result.score, 0.005f)
    }

    @Test
    fun `a plain promotion with a percentage stays below the threshold`() {
        val result = spam("20001", "جشنواره فروش ویژه با ۵۰ درصد تخفیف")

        assertFalse(result.isSpam)
        // جشنواره + فروش ویژه + تخفیف + درصد = 4 hits → 0.45; + 0.10 sender.
        assertEquals(0.55f, result.score, 0.005f)
    }

    @Test
    fun `prices, plain numbers and e-mail addresses are not links`() {
        val result = spam("20001", "تخفیف ویژه به قیمت 160.000 تومان، ایمیل info@shop.example.com")

        assertFalse("no URL, only a price and an e-mail", SpamHeuristics.Reason.LINK in result.reasons)
        assertFalse(SpamHeuristics.Reason.SHORT_LINK in result.reasons)
        assertFalse(result.isSpam)
    }

    @Test
    fun `a known contact sending the Filimo campaign is never spam`() {
        val body = "اشتراک رایگان برای شما 🎁 با فیلیمو مدرسه درس‌هاتو راحت‌تر یاد بگیر 🎒 کد تخفیف: flmom r.filimo.com/fsb لغو 11"
        val result = spam("+989810004044", body, known = true)

        assertFalse(result.isSpam)
        assertTrue(result.reasons.isEmpty())
        assertEquals(0f, result.score, 0f)
    }

    // ── v3.11.31: live false-positive fixes ────────────────────────────────
    //
    // The first live backfill after v3.11.30 exposed two substring false positives: "وام" inside
    // "میخوام" and "سهام" inside "شرکت سهامی". Exact bodies are copied from the GOD AI live DB
    // and mirrored by the Go classifier tests, so both sides share one set of regression cases.

    @Test
    fun `وام and سهام match only as whole words`() {
        val shouldHit = listOf(
            "وام ۵ ساله",
            "وام‌ها",
            "سهام ارزشمند",
            "سهام‌دار",
            "وام، فوری",
            "(سهام)",
        )
        val shouldNotHit = listOf(
            "وامها را پرداخت کردم",
            "شرکت سهامی بیمه ایران",
            "نوامبر تمام شد",
            "سلام ببخشید یه اشتراک میخوام",
        )
        for (body in shouldHit) {
            assertTrue(
                "expected PHISHING for standalone word: $body",
                SpamHeuristics.Reason.PHISHING_LANGUAGE in spam("+989121234567", body).reasons
            )
        }
        for (body in shouldNotHit) {
            assertFalse(
                "ambiguous substring must not fire PHISHING: $body",
                SpamHeuristics.Reason.PHISHING_LANGUAGE in spam("+989121234567", body).reasons
            )
        }
    }

    @Test
    fun `a customer asking for a subscription with میخوام is not spam`() {
        // Live FP: "وام" inside "میخوام" scored PHISHING; promo "اشتراک" + mobile + 0.55 = 0.90.
        val result = spam("+989186517863", "سلام ببخشید یه اشتراک میخوام")

        assertFalse("customer message must not be spam, got ${result.score}", result.isSpam)
        assertEquals("0.25 promo (اشتراک) + 0.10 mobile", 0.35f, result.score, 0.005f)
        assertTrue(SpamHeuristics.Reason.PROMOTIONAL_LANGUAGE in result.reasons)
        assertFalse("میخوام is not the word وام", SpamHeuristics.Reason.PHISHING_LANGUAGE in result.reasons)
    }

    @Test
    fun `an insurance policy notice with شرکت سهامی is not spam`() {
        // Live FP: "سهام" inside "سهامی" scored PHISHING; "خریداری" contains promo/CTA "خرید".
        val body = "بیمه گزار محترم با توجه به طراحی پوشش جدید حذف استهلاک در بیمه های بدنه لطفا جهت آگاهی از شرایط خریداری و بهره مندی از مزایای پوشش به واحد صدور بیمه نامه خود مراجعه فرمائید شرکت سهامی بیمه ایران"
        val result = spam("+989840403907", body)

        assertFalse("insurance notice must not be spam, got ${result.score}", result.isSpam)
        assertEquals("0.25 promo + 0.15 CTA + 0.10 mobile - 0.35 بیمه نامه", 0.15f, result.score, 0.005f)
        assertTrue(SpamHeuristics.Reason.PROMOTIONAL_LANGUAGE in result.reasons)
        assertTrue(SpamHeuristics.Reason.CALL_TO_ACTION in result.reasons)
        assertFalse("سهامی is not the word سهام", SpamHeuristics.Reason.PHISHING_LANGUAGE in result.reasons)
    }

    @Test
    fun `an insurance premium receipt with وصول and a link is not spam`() {
        // Live FP: سهامی removed; "بیمه نامه" + "وصول" make it a service update, so the link is
        // discounted and the neutral message resets to 0.
        val body = "جناب آقای نوید عابدینی عزیز به استحضار می رساند حق بیمه بیمه نامه شماره 2151 رشته جامع عمر جنابعالی به مبلغ 11 229 200 ریال در تاریخ 1402 09 29 وصول گردید برای کسب اطلاعات بیشتر از وضعیت بیمه نامه خود به لینک https://life.example/status مراجعه فرمایید"
        val result = spam("+989830002171", body)

        assertFalse("premium receipt must not be spam, got ${result.score}", result.isSpam)
        assertEquals("service update discount takes it to 0", 0f, result.score, 0f)
        assertFalse(SpamHeuristics.Reason.PHISHING_LANGUAGE in result.reasons)
        assertTrue("linked https://life.example/status is a link", SpamHeuristics.Reason.LINK in result.reasons)
        assertTrue("CTA لینک is present", SpamHeuristics.Reason.CALL_TO_ACTION in result.reasons)
    }

    @Test
    fun `a store invoice with فاکتور and مبلغ خرید is not spam`() {
        // Live FP: invoice with bare domain; "فاکتور" + "مبلغ خرید" must be a service update.
        val body = "اسکچرز مرزداران مشاهده فاکتور club.dadehfa.ir/panel/dashboard مبلغ خرید 69 700 000 ریال"
        val result = spam("+989830006838", body)

        assertFalse("store invoice must not be spam, got ${result.score}", result.isSpam)
        assertEquals("0.25 promo + 0.20 link + 0.15 CTA + 0.10 mobile - 0.35 service update", 0.35f, result.score, 0.005f)
        assertTrue(SpamHeuristics.Reason.LINK in result.reasons)
        assertFalse("multi-segment /panel/dashboard is not a campaign short link", SpamHeuristics.Reason.SHORT_LINK in result.reasons)
        assertFalse(SpamHeuristics.Reason.PHISHING_LANGUAGE in result.reasons)
    }

    @Test
    fun `a credit-report consent mentioning وامها and اشتراک‌گذاری is not spam`() {
        // Live FP: "وام" inside "وامها" scored PHISHING; "اشتراک" inside "اشتراک‌گذاری" is promo.
        val body = "ارائه کد مجوز زیر به معنای موافقت شما با به اشتراک‌گذاری گزارش اعتباری خود بازپرداخت وامها با درخواستدهنده است کد مجوز 96075"
        val result = spam("+989830002187", body)

        assertFalse("credit consent must not be spam, got ${result.score}", result.isSpam)
        assertEquals("0.25 promo (اشتراک) + 0.10 mobile", 0.35f, result.score, 0.005f)
        assertTrue(SpamHeuristics.Reason.PROMOTIONAL_LANGUAGE in result.reasons)
        assertFalse("وامها is not the word وام", SpamHeuristics.Reason.PHISHING_LANGUAGE in result.reasons)
    }

    @Test
    fun `a loan advertisement with the word وام is still spam`() {
        val body = "وام 5 ساله خرید خودرو تا 1 میلیارد تومان تسهیلات خرید خودرو با بازپرداخت 60 ماهه https://ghesta.ir/car"
        val result = spam("+989890004983", body)

        assertTrue("loan ad must stay spam, got ${result.score}", result.isSpam)
        assertEquals(
            "0.25 promo + 0.55 PHISHING (وام) + 0.20 link + 0.15 short /car + 0.15 CTA + 0.10 mobile",
            1.0f, result.score, 0.005f
        )
        assertTrue(SpamHeuristics.Reason.PHISHING_LANGUAGE in result.reasons)
        assertTrue(SpamHeuristics.Reason.LINK in result.reasons)
        assertTrue(SpamHeuristics.Reason.SHORT_LINK in result.reasons)
        assertTrue(SpamHeuristics.Reason.CALL_TO_ACTION in result.reasons)
    }

    @Test
    fun `an investment advertisement with سهام and سرمایه‌گذاری is still spam`() {
        // "سهام" as a standalone word must still fire, even though "سهامی" no longer does.
        val body = "بیش از 132 بازدهی در 6 ماه گذشته با صندوق سهام ارزشمند سرمایه‌گذاری در بازار ipgd.ir/tpl"
        val result = spam("+989820009318", body)

        assertTrue("investment ad must stay spam, got ${result.score}", result.isSpam)
        assertEquals("0.55 PHISHING (سهام) + 0.20 link + 0.15 short /tpl + 0.10 mobile",
            1.0f, result.score, 0.005f)
        assertTrue(SpamHeuristics.Reason.PHISHING_LANGUAGE in result.reasons)
        assertTrue("bare ipgd.ir/tpl is a link", SpamHeuristics.Reason.LINK in result.reasons)
        assertTrue("/tpl is a campaign short link", SpamHeuristics.Reason.SHORT_LINK in result.reasons)
    }

    private fun assertEqualsZero(value: Float) {
        org.junit.Assert.assertEquals(0f, value, 0f)
    }
}
