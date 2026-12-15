package com.autonomousone.messages.messaging

import com.autonomousone.messages.utils.DigitNormalizer
import kotlin.math.min

/**
 * On-device spam heuristics for SMS.
 *
 * Google Messages has a server-side reputation graph. This app deliberately does not: the phone
 * classifies locally, from two things it can actually prove:
 *
 *  - **the sender shape** — a service short code or an alphanumeric originator is a broadcast
 *    channel, while a known contact is never spam;
 *  - **the copy** — promotional wording, phishing language, links and a call to action.
 *
 * The bar is deliberately high. A plain “50% off” is a promotion, not spam; a promotion with a link
 * and a “buy/click” action from a service sender is spam. A known contact always wins. OTP and
 * transaction messages are handled by [MessageClassifier] BEFORE this object is consulted, so a
 * bank receipt or a verification code can never be quarantined by a stray word.
 *
 * MSG-GA-002 — campaign SMS (Filimo, Tapsi Food, Snapfood, …) arrive as bare domains
 * (`r.filimo.com/fsb`, `tpfd.ir/pqAUVQ`) with a Persian discount offer, a CTA and a bulk-ad
 * opt-out footer (`لغو 11`). The shared algorithm mirrored by the GOD AI Go classifier therefore:
 *
 *  - detects bare domains in addition to scheme/`www`/known-shortener links, and recognises a
 *    campaign short link by its 2–12 alphanumeric path token;
 *  - counts a percentage-discount regex as one extra promotional hit;
 *  - adds a +0.25 bulk-ad opt-out bonus ONLY when a link AND promotional copy are present (a plain
 *    unsubscribe footer without a link stays below the threshold, as an existing test pins).
 *
 * MSG-GA-002 follow-up (v3.11.31): two short phishing words also occur inside ordinary Persian
 * words (`وام` in `میخوام`/`نوامبر`/`وامها`, `سهام` in `سهامی`). They are matched as WHOLE WORDS
 * only (a ZWNJ is a boundary, so `وام‌ها` still matches); every other phishing marker stays a
 * substring. Insurance/receipt wording (`فاکتور`, `مبلغ خرید`, `وصول`, `بیمه نامه`) is a
 * service-update signal so those notices are not mistaken for advertising.
 *
 * A [SpamPolicy] supplies the user's level, custom rules and learned sender keys. Manual rules are
 * deterministic and run even when the level is OFF; learned keys only boost an already-suspicious
 * message. Everything here is pure and local: no network, no body logged, no model download.
 */
object SpamHeuristics {

    /** Score at or above which the conversation is treated as spam. */
    const val THRESHOLD = 0.70f

    /**
     * Version of the on-device spam algorithm (heuristics + link detection).
     *
     * Bump this whenever a change can move an EXISTING message between categories: stored
     * classifications are derived data from the version that was installed at ingest time, and
     * [com.autonomousone.messages.classification.SpamHeuristicRescan] reclassifies them once per
     * version at app start. Version 2 = MSG-GA-002 (bare domains, campaign short links, expanded
     * Persian promo/CTA, bulk-ad opt-out bonus). Version 3 = the v3.11.31 false-positive fix
     * (word-boundary `وام`/`سهام`, service-update markers for invoices/insurance) so installs that
     * already classified messages under version 2 re-judge them once.
     */
    const val ALGORITHM_VERSION = 3

    const val KIND_UNKNOWN = "UNKNOWN"
    const val KIND_PROMOTION = "PROMOTION"
    const val KIND_PHISHING = "PHISHING"
    const val KIND_CUSTOM = "CUSTOM_RULE"
    const val KIND_LEARNED = "LEARNED_SENDER"
    const val KIND_LEARNED_STYLE = "LEARNED_STYLE"

    enum class Reason {
        PROMOTIONAL_LANGUAGE,
        PHISHING_LANGUAGE,
        LINK,
        SHORT_LINK,
        CALL_TO_ACTION,
        SERVICE_SENDER,
        OPT_OUT,
        /** A link + promo + bulk-ad footer (`لغو 11`, `پیامک تبلیغاتی`, …) — campaign pattern. */
        BULK_OPT_OUT,
        CUSTOM_RULE,
        LEARNED_SENDER,
        LEARNED_STYLE,
    }

    data class Assessment(
        val score: Float,
        val reasons: List<Reason>,
        /** Policy threshold this assessment was judged against. */
        val threshold: Float = THRESHOLD,
    ) {
        val isSpam: Boolean get() = score >= threshold
    }

    /**
     * @param knownContact a sender in the address book. Such a sender is never classified as spam,
     *   even when they forward an advertisement.
     * @param policy the user's level and custom rules. Manual rules run even when the heuristic
     *   level is OFF; learned senders only boost an already-suspicious message.
     */
    fun assess(
        rawSender: String,
        rawBody: String,
        knownContact: Boolean,
        policy: SpamPolicy = SpamPolicy(),
    ): Assessment {
        if (knownContact) return Assessment(0f, emptyList(), policy.level.threshold)

        val sender = DigitNormalizer.toAsciiDigits(rawSender).trim()
        val body = DigitNormalizer.toAsciiDigits(rawBody).lowercase()
        if (body.isBlank()) return Assessment(0f, emptyList(), policy.level.threshold)

        // An explicit user rule is deterministic and applies even in OFF mode. Known contacts were
        // exempted above so a broad keyword cannot silence a real conversation.
        if (SpamRules.firstMatch(policy, rawSender, rawBody) != null) {
            return Assessment(1f, listOf(Reason.CUSTOM_RULE), threshold = 0f)
        }

        if (policy.level == SpamFilterLevel.OFF) {
            return Assessment(0f, emptyList(), threshold = 1.01f)
        }

        val compactSender = sender.filter { it.isDigit() || it.isLetter() }
        val digits = compactSender.count { it.isDigit() }
        val hasLetter = compactSender.any { it.isLetter() }
        val shortCode = !hasLetter && digits in SHORT_CODE_MIN_DIGITS..SHORT_CODE_MAX_DIGITS &&
            compactSender.length == digits
        val personLike = !hasLetter && digits in MSISDN_MIN_DIGITS..MSISDN_MAX_DIGITS
        val serviceSender = shortCode || hasLetter || (digits > 0 && !personLike)

        // A percentage discount ("50%", "۵۰٪", "۵۰ درصد") is one extra promotional hit on top of the
        // vocabulary markers. It alone also counts as promotional copy, so "50% off" is not neutral.
        val percentDiscount = if (PERCENT_DISCOUNT_PATTERN.containsMatchIn(body)) 1 else 0
        val promoHits = PROMO_MARKERS.count { body.contains(it) } + percentDiscount
        // Ambiguous short markers (وام, سهام) must match as whole words: "میخوام" is not a loan and
        // "شرکت سهامی" is not a stock offer. Every other phishing phrase stays a substring match.
        val phishingHits = PHISHING_MARKERS.count { body.contains(it) } +
            PHISHING_WORD_MARKERS.count { containsWord(body, it) }
        val hasLink = SpamRules.containsLink(body)
        val hasShortLink = SpamRules.containsShortLink(body)
        val hasCallToAction = CTA_MARKERS.any { body.contains(it) }
        val hasOptOut = OPT_OUT_MARKERS.any { body.contains(it) }
        val hasBulkOptOutFooter = BULK_OPT_OUT_MARKERS.any { body.contains(it) }
        val serviceUpdate = SERVICE_UPDATE_MARKERS.any { body.contains(it) }
        val appPromo = APP_PROMO_MARKERS.any { body.contains(it) }
        val appStoreLink = APP_STORE_DOMAINS.any { body.contains(it) }
        val suspiciousLink = SUSPICIOUS_TLDS.any { body.contains(it) } ||
            IP_URL_PATTERN.containsMatchIn(body)

        val reasons = ArrayList<Reason>(6)
        var score = 0f

        if (promoHits > 0) {
            score += 0.25f + min(0.20f, (promoHits - 1) * 0.07f)
            reasons += Reason.PROMOTIONAL_LANGUAGE
        }
        if (phishingHits > 0) {
            // Phishing language is more dangerous than a discount, so one strong phrase gets most
            // of the way to the threshold on its own. A bank's "never share your dynamic password"
            // warning has no link or CTA and deliberately stays below it.
            score += 0.55f + min(0.20f, (phishingHits - 1) * 0.08f)
            reasons += Reason.PHISHING_LANGUAGE
        }
        if (hasLink) {
            score += 0.20f
            reasons += Reason.LINK
        }
        if (hasShortLink) {
            score += 0.15f
            reasons += Reason.SHORT_LINK
        }
        if (hasCallToAction) {
            score += 0.15f
            reasons += Reason.CALL_TO_ACTION
        }
        if (serviceSender) {
            score += 0.10f
            reasons += Reason.SERVICE_SENDER
        }
        if (appPromo) {
            score += 0.25f
            reasons += Reason.PROMOTIONAL_LANGUAGE
        }
        if (hasLink && appStoreLink) {
            score += 0.15f
            reasons += Reason.LINK
        }
        if (hasLink && suspiciousLink) {
            score += 0.15f
            reasons += Reason.LINK
        }
        if (hasOptOut) {
            score -= 0.15f
            reasons += Reason.OPT_OUT
        }
        // A bulk-ad footer (`لغو 11`, `پیامک تبلیغاتی`, `unsubscribe`, …) is only campaign evidence
        // when the message ALSO carries a link and promotional copy. Otherwise "Big sale this week
        // only! Reply STOP to unsubscribe" (no link) would be pushed over the bar by its own
        // unsubscribe line, which is the opposite of what an opt-out footer means.
        if (hasBulkOptOutFooter && hasLink && promoHits > 0) {
            score += 0.25f
            reasons += Reason.BULK_OPT_OUT
        }
        // An unknown mobile number is not automatically a service, but when it pairs promotional
        // copy with a link/CTA it is the same unsolicited-ad pattern. A known contact returned
        // above, so this cannot silence a real conversation.
        if (personLike) score += 0.10f

        // A link or a CTA on a neutral personal message is not spam.
        if (promoHits == 0 && phishingHits == 0) score = 0f

        // Transactional/service updates ("your order shipped", "payment successful") often carry a
        // tracking link and words like "order" or "purchase". They are not advertising. Phishing
        // messages deliberately never get this discount.
        if (serviceUpdate && phishingHits == 0) score -= 0.35f

        // A sender the user previously reported gets a boost. It is deliberately applied AFTER the
        // neutral-message reset, so learning alone cannot turn a harmless message into spam.
        if (SpamRules.learnedMatch(policy.learnedSenders, rawSender)) {
            score += 0.30f
            reasons += Reason.LEARNED_SENDER
        }

        // Style learning: hashed token/domain overlap with messages the user explicitly reported.
        // This is the part that catches new sender IDs running the same campaign copy.
        val learnedStyle = SpamRules.learnedStyleScore(policy.learnedFeatures, rawBody)
        if (learnedStyle > 0f) {
            score += learnedStyle
            reasons += Reason.LEARNED_STYLE
        }

        return Assessment(
            score = score.coerceIn(0f, 1f),
            reasons = reasons.distinct(),
            threshold = policy.level.threshold,
        )
    }

    /** Human/diagnostic label for the strongest pattern, never the message body. */
    fun kind(assessment: Assessment): String = when {
        Reason.CUSTOM_RULE in assessment.reasons -> KIND_CUSTOM
        Reason.PHISHING_LANGUAGE in assessment.reasons -> KIND_PHISHING
        Reason.LEARNED_STYLE in assessment.reasons -> KIND_LEARNED_STYLE
        Reason.LEARNED_SENDER in assessment.reasons -> KIND_LEARNED
        Reason.PROMOTIONAL_LANGUAGE in assessment.reasons -> KIND_PROMOTION
        else -> KIND_UNKNOWN
    }

    private const val SHORT_CODE_MIN_DIGITS = 3
    private const val SHORT_CODE_MAX_DIGITS = 8
    private const val MSISDN_MIN_DIGITS = 10
    private const val MSISDN_MAX_DIGITS = 15

    /**
     * Advertising/discount vocabulary (Persian + English). Kept specific: “sale” alone must not
     * match “salary”, and “off” is deliberately absent because it occurs inside ordinary words.
     *
     * `تخفیف ویژه` and `تخفیف بیشتر` are compound campaign markers on top of the bare `تخفیف`;
     * they are distinct hits because a message that says "تخفیف ویژه" has two independent promo
     * signals. MSG-GA-002 keeps this list in sync with the GOD AI Go classifier.
     */
    private val PROMO_MARKERS = listOf(
        "تخفیف", "تخفیف ویژه", "تخفیف بیشتر", "حراج", "فروش ویژه", "جشنواره",
        "کد تخفیف", "پیشنهاد ویژه",
        "فقط امروز", "رایگان", "هدیه", "خرید", "فروشگاه",
        "اشتراک", "پکیج", "بسته اینترنت", "تبلیغ", "لغو تبلیغ",
        "discount", "sale", "free", "offer", "shop", "buy now", "order now",
        "limited time", "promo", "coupon", "deal",
    )

    /**
     * A percentage discount: `50%`, `۵۰٪`, `۵۰ درصد`. Counted as ONE extra promotional hit (see
     * [assess]); the body is digit-normalized before matching, so Persian numerals already read as
     * ASCII.
     */
    private val PERCENT_DISCOUNT_PATTERN = Regex("""(?:\d{1,2}\s*[%٪])|درصد""")

    /**
     * Phishing / scam vocabulary. These words are common in fraud and rare in legitimate personal
     * messages; the score still needs a call to action, link or service sender to cross the line.
     *
     * The two ambiguous short words (`وام`, `سهام`) are deliberately NOT in this substring list;
     * they live in [PHISHING_WORD_MARKERS] and match only as whole words.
     */
    private val PHISHING_MARKERS = listOf(
        "رمز دوم", "رمز پویا", "رمز یکبار مصرف", "cvv2", "cv2", "کارت به کارت",
        "اطلاعات کارت", "شماره کارت", "برنده", "جایزه", "قرعه کشی",
        "یارانه", "بورس", "سیگنال", "ارز دیجیتال", "سود تضمینی",
        "سرمایه گذاری", "حساب شما مسدود", "مسدود شده", "واریز معوقه",
        "winner", "prize", "lottery", "loan", "crypto", "guaranteed profit",
        "card number", "cvv", "account suspended",
    )

    /**
     * Short phishing words that also occur inside ordinary Persian words: `وام` in
     * `میخوام`/`نوامبر`/`وامها`, `سهام` in `سهامی`. Matched only as whole words by [containsWord]:
     * neither adjacent character may be a letter or digit. ZWNJ is not a letter/digit, so `وام‌ها`
     * and `سهام‌دار` still match, while `وامها`, `سهامی`, `نوامبر` and `میخوام` do not.
     */
    private val PHISHING_WORD_MARKERS = listOf("وام", "سهام")

    private val CTA_MARKERS = listOf(
        "کلیک", "ثبت نام", "ثبتنام", "خرید", "سفارش", "دانلود", "نصب", "عضویت",
        "دریافت", "ارسال", "پاسخ", "تماس", "شماره را", "لینک",
        // MSG-GA-002 campaign verbs ("یاد بگیر", "تماشا کن", "استفاده کنید", "بخر").
        "بگیر", "بگیرید", "بخر", "بخرید", "یاد بگیر", "تماشا", "استفاده کن",
        "استفاده کنید",
        "click", "buy", "order", "claim", "subscribe", "register", "download",
        "reply", "call",
    )

    /** App-install / referral campaigns, the most common Iranian SMS ad pattern. */
    private val APP_PROMO_MARKERS = listOf(
        "نصب اپلیکیشن", "دانلود اپلیکیشن", "نصب برنامه", "دانلود برنامه",
        "اپلیکیشن ما", "نسخه جدید اپلیکیشن", "کد معرف", "دعوت دوستان",
        "کافه بازار", "مایکت", "سیب اپ", "سیبچه", "نصب رایگان",
        "install our app", "download the app", "referral code", "invite friends",
    )

    private val APP_STORE_DOMAINS = listOf(
        "cafebazaar.ir", "myket.ir", "play.google.com", "sibapp.com", "sibche.com",
        "anardoni.com", "iapps.ir", "app.link", "onelink.me",
    )

    private val SUSPICIOUS_TLDS = listOf(
        ".xyz", ".top", ".click", ".tk", ".ml", ".ga", ".cf", ".work",
    )

    private val IP_URL_PATTERN = Regex("""(?i)https?://\d{1,3}(\.\d{1,3}){3}""")

    private val OPT_OUT_MARKERS = listOf(
        "لغو", "unsubscribe", "reply stop", "stop to", "لغو 11", "لغو تبلیغ",
    )

    /**
     * Bulk-ad footers (Iranian "لغو 11" / "پیامک تبلیغاتی" and English unsubscribe lines). Only a
     * campaign hint when a link and promotional copy are present; see the bonus in [assess].
     */
    private val BULK_OPT_OUT_MARKERS = listOf(
        "لغو 11", "لغو11", "لغو تبلیغ", "لغو تبلیغات", "پیامک تبلیغاتی",
        "unsubscribe", "reply stop", "stop to",
    )

    /** Receipts, order tracking and security notices — not advertising. */
    private val SERVICE_UPDATE_MARKERS = listOf(
        "سفارش شما", "خرید شما", "ارسال شد", "تحویل", "رهگیری", "پیگیری",
        "پرداخت موفق", "تراکنش", "واریز", "برداشت", "قبض", "صورتحساب",
        "مانده", "موجودی", "فاکتور", "مبلغ خرید", "وصول", "بیمه نامه",
        "order shipped", "out for delivery", "tracking",
        "payment successful", "transaction",
    )

    /**
     * True when [word] occurs in [text] as a standalone word: the characters immediately before
     * and after the occurrence are not letters or digits (start/end of text are boundaries).
     *
     * Mirrors the shared Go `containsWord`: ZWNJ and punctuation are boundaries, so `وام‌ها` and
     * `(وام)` match, while `وامها` and `سهامی` do not.
     */
    private fun containsWord(text: String, word: String): Boolean {
        if (word.isEmpty()) return false
        var from = 0
        while (from <= text.length - word.length) {
            val index = text.indexOf(word, from)
            if (index < 0) return false
            val beforeOK = index == 0 || !text[index - 1].isLetterOrDigit()
            val end = index + word.length
            val afterOK = end == text.length || !text[end].isLetterOrDigit()
            if (beforeOK && afterOK) return true
            from = index + 1
        }
        return false
    }

}
