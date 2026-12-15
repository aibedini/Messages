package com.autonomousone.messages.messaging

import com.autonomousone.messages.utils.DigitNormalizer
import java.security.MessageDigest

/**
 * User-controlled spam policy, shared by the classifier, notifications and the Spam folder.
 *
 * The phone never calls a server. A message is judged by, in order:
 *
 *  1. the user's **custom rules** (explicit and deterministic);
 *  2. the **smart heuristic** at the chosen level;
 *  3. learned **sender patterns** from conversations the user previously reported.
 *
 * Known contacts are exempt before any of this. A rule never deletes a message; it only moves the
 * conversation into the Spam folder, where it stays reviewable and reversible.
 */
enum class SpamFilterLevel(val threshold: Float) {
    /** Manual rules still apply; the automatic heuristic is disabled. */
    OFF(1.01f),

    /** Ad/pishing pattern with a link or call-to-action (score 70+). */
    NORMAL(0.70f),

    /** More aggressive: suspicious but less certain messages are quarantined (score 50+). */
    STRICT(0.50f),
}

enum class SpamRuleType {
    /** Sender address/ID contains the value (normalized, case-insensitive). */
    SENDER_CONTAINS,

    /** Any numeric short code (3–8 digits). */
    SHORT_CODE,

    /** Body contains one keyword. */
    KEYWORD,

    /** Body contains an exact phrase. */
    PHRASE,

    /** Body contains any URL. */
    HAS_LINK,

    /** Advanced: a case-insensitive regular expression over the normalized body. */
    REGEX,
}

data class SpamRule(
    val id: String,
    val type: SpamRuleType,
    val value: String = "",
    val enabled: Boolean = true,
) {
    val needsValue: Boolean get() = type.needsValue
}

/** Types that match a sender shape/link and therefore need no user-entered value. */
val SpamRuleType.needsValue: Boolean
    get() = this != SpamRuleType.SHORT_CODE && this != SpamRuleType.HAS_LINK

data class SpamPolicy(
    val level: SpamFilterLevel = SpamFilterLevel.NORMAL,
    val rules: List<SpamRule> = emptyList(),
    val learnedSenders: Set<String> = emptySet(),
    /** Hashed style tokens/domains learned from messages the user reported as spam. */
    val learnedFeatures: Set<String> = emptySet(),
)

/** Pure rule matching and Persian/English normalization. No Android, no I/O. */
object SpamRules {

    /** Scheme, `www`, Telegram/WhatsApp/Instagram and the classic shorteners. */
    private val schemeUrlPattern = Regex(
        "(?i)(https?://|www\\.|t\\.me/|telegram\\.me/|wa\\.me/|instagram\\.com/|" +
            "bit\\.ly/|cutt\\.ly/|tinyurl\\.com/|goo\\.gl/|s\\.id/)\\S+"
    )

    /**
     * TLDs a bare domain may end with. Deliberately curated: an unrestricted `[a-z]{2,}` would
     * treat `report.pdf` or `track.example` as a link. Mirrored by the GOD AI Go classifier.
     */
    private val BARE_DOMAIN_TLDS = setOf(
        // Iran + campaign/advertising TLDs
        "ir", "com", "net", "org", "info", "biz", "io", "co", "tel", "me", "tv", "cc",
        "app", "link", "site", "online", "shop", "store", "xyz", "top", "click", "live",
        "news", "today", "sale", "vip", "pro", "club", "dev", "ai", "so", "to", "ws",
        "tk", "ml", "ga", "cf", "work", "life", "world", "space", "website", "fun",
        "icu", "buzz", "lol", "sbs", "cyou", "cfd", "monster", "quest", "bond",
        // Shorteners / redirectors
        "ly", "gl", "id", "gd", "im", "sh", "gg", "fm", "be",
        // Common ccTLDs
        "us", "uk", "de", "fr", "ca", "au", "ru", "tr", "ae", "sa", "qa", "kw", "om",
        "bh", "iq", "af", "pk", "in", "cn", "jp", "kr", "br", "mx", "ar", "cl", "za",
        "eg", "jo", "lb", "sy", "ye", "ps", "kz", "by", "ua", "uz", "am", "ge", "az",
        "tm", "kg", "tj", "mn", "md", "rs", "ba", "mk", "al", "bg", "ro", "hu", "cz",
        "gr", "pt", "es", "nl", "se", "pl", "ch", "at", "dk", "no", "fi", "ie", "is",
        "eu", "nz", "sg", "my", "th", "vn", "ph", "hk", "tw",
    )

    /**
     * A bare domain such as `r.filimo.com/fsb` or `tpfd.ir/pqAUVQ` — the form campaign SMS actually
     * use, with no `http://` and no `www.`.
     *
     * The TLD must be one of [BARE_DOMAIN_TLDS] (so plain numbers, prices, dates, IP addresses and
     * file names such as `report.pdf` cannot match, and non-TLDs like `track.example` are left to
     * the scheme regex), and the lookbehind keeps e-mail addresses (`info@shop.ir`) out.
     *
     * MSG-GA-002: kept in sync with `SpamHeuristics` (the heuristic and the `HAS_LINK` rule must
     * agree on what a link is) and mirrored by the GOD AI Go classifier.
     */
    private val bareDomainPattern = Regex(
        "(?i)(?<![a-z0-9._%+@/-])(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+" +
            "(?:" + BARE_DOMAIN_TLDS.joinToString("|") + ")" +
            "(?![a-z0-9-])(?::\\d{1,5})?(?:/[^\\s]*)?"
    )

    /** Known URL shorteners / campaign redirectors. */
    private val knownShortLinkMarkers = listOf(
        "bit.ly/", "cutt.ly/", "tinyurl.com/", "goo.gl/", "s.id/", "t.me/",
    )

    fun normalizeText(raw: String): String = DigitNormalizer.toAsciiDigits(raw)
        .replace('ي', 'ی')
        .replace('ى', 'ی')
        .replace('ك', 'ک')
        .replace('ة', 'ه')
        .replace('\u200C', ' ')
        .lowercase()
        .replace(Regex("\\s+"), " ")
        .trim()

    fun matches(rule: SpamRule, rawSender: String, rawBody: String): Boolean {
        if (!rule.enabled) return false
        val sender = normalizedSenderKey(rawSender)
        val body = normalizeText(rawBody)
        val value = normalizedSenderKey(rule.value)

        return when (rule.type) {
            SpamRuleType.SENDER_CONTAINS ->
                value.isNotBlank() && sender.contains(value)

            SpamRuleType.SHORT_CODE -> isShortCodeNormalized(sender)

            SpamRuleType.KEYWORD ->
                value.isNotBlank() && body.contains(value)

            SpamRuleType.PHRASE ->
                value.isNotBlank() && body.contains(value)

            SpamRuleType.HAS_LINK -> containsLink(body)

            SpamRuleType.REGEX -> value.isNotBlank() && runCatching {
                Regex(value, RegexOption.IGNORE_CASE).containsMatchIn(body)
            }.getOrDefault(false)
        }
    }

    fun firstMatch(policy: SpamPolicy, rawSender: String, rawBody: String): SpamRule? =
        policy.rules.firstOrNull { matches(it, rawSender, rawBody) }

    // ── Link detection (shared with SpamHeuristics and style learning) ──────

    /**
     * True when [body] contains a link in ANY supported form: `scheme://`, `www.`, a Telegram /
     * WhatsApp / Instagram link, a known shortener, or a bare domain.
     */
    fun containsLink(body: String): Boolean = links(body).isNotEmpty()

    /**
     * Every link match in [body], source order, de-duplicated. Takes an already-normalized body
     * (both callers normalize first: `SpamRules.matches` folds Persian characters, `SpamHeuristics`
     * only folds digits — ASCII links are identical under either form).
     */
    fun links(body: String): List<String> {
        if (body.isEmpty()) return emptyList()
        val found = LinkedHashSet<String>()
        schemeUrlPattern.findAll(body).forEach { found += it.value }
        bareDomainPattern.findAll(body).forEach { found += it.value }
        return found.toList()
    }

    /**
     * True when a link is a known shortener OR a campaign link whose path is a short token
     * (`/fsb`, `/pqAUVQ`, `/yj1892`).
     */
    fun containsShortLink(body: String): Boolean {
        if (body.isEmpty()) return false
        if (knownShortLinkMarkers.any { body.contains(it) }) return true
        return links(body).any { campaignShortToken(it) != null }
    }

    /**
     * The campaign code of [link] when its path is one short token, else null.
     *
     * The path must be a single segment (query/fragment ignored) of 2–12 ASCII alphanumerics. A
     * multi-segment path, a long slug or a token with separators is a normal page, not a campaign
     * redirect. Deliberately pure so both repos and the JVM tests can pin it.
     */
    fun campaignShortToken(link: String): String? {
        val withoutScheme = link.lowercase()
            .removePrefix("https://")
            .removePrefix("http://")
        val slash = withoutScheme.indexOf('/')
        if (slash < 0) return null
        val path = withoutScheme.substring(slash + 1)
            .substringBefore('?')
            .substringBefore('#')
            .trim('/')
            .trim { !it.isLetterOrDigit() }
        if (path.length !in MIN_CAMPAIGN_TOKEN_LENGTH..MAX_CAMPAIGN_TOKEN_LENGTH) return null
        if (path.contains('/')) return null
        return path.takeIf { token -> token.all { it in 'a'..'z' || it in '0'..'9' } }
    }

    /** True when the sender is a learned sender/prefix from a prior report. */
    fun learnedMatch(learnedSenders: Set<String>, rawSender: String): Boolean {
        if (learnedSenders.isEmpty()) return false
        val sender = normalizedSenderKey(rawSender)
        if (sender.isBlank()) return false
        if (sender in learnedSenders) return true
        // Alphanumeric IDs are the ones that rotate suffixes (PROMO-A, PROMO-B); only prefix-match
        // those. A phone number is matched exactly so first-six-digits learning cannot sweep an
        // entire mobile range into Spam.
        if (sender.any { it.isLetter() }) {
            return learnedSenders.any { learned ->
                learned.length >= 4 && sender.startsWith(learned)
            }
        }
        return false
    }

    fun isShortCode(rawSender: String): Boolean = isShortCodeNormalized(normalizeText(rawSender))

    private fun isShortCodeNormalized(sender: String): Boolean {
        if (sender.isEmpty()) return false
        val digits = sender.filter { it.isDigit() }
        return digits.length in 3..8 &&
            digits.length == sender.length &&
            sender.all { it.isDigit() }
    }

    /** Stable key for a learned sender: full normalized address, or a 6-character alpha prefix. */
    fun learnedKey(rawSender: String): String? {
        val sender = normalizedSenderKey(rawSender)
        if (sender.isBlank()) return null
        return if (sender.any { it.isLetter() }) sender.take(6) else sender
    }

    /**
     * Phone numbers are folded to the local form so a learned `+98912…` pattern still matches a
     * later `0912…` spelling. Alphanumeric IDs are kept as text.
     */
    private fun normalizedSenderKey(rawSender: String): String {
        val normalized = normalizeText(rawSender)
        val digits = normalized.filter { it.isDigit() }
        if (!normalized.any { it.isLetter() } &&
            digits.length > 10 &&
            digits.startsWith("98")
        ) {
            return "0" + digits.drop(2)
        }
        return normalized
    }

    /**
     * Privacy-safe style fingerprint: hashed meaningful tokens plus URL domains. Raw bodies are never
     * stored. The same function is used when learning a reported message and when scoring a new one.
     */
    fun featureKeys(rawBody: String): Set<String> {
        val body = normalizeText(rawBody)
        if (body.isBlank()) return emptySet()
        val keys = linkedSetOf<String>()

        body.split(TOKEN_SPLIT)
            .asSequence()
            .map { it.trim() }
            .filter { token ->
                token.length >= 3 &&
                    token !in STOP_WORDS &&
                    !token.all { it.isDigit() }
            }
            .take(MAX_STYLE_TOKENS)
            .forEach { token -> keys += "t:" + sha256(token) }

        links(body).forEach { match ->
            domainOf(match)?.let { keys += "d:$it" }
        }
        return keys
    }

    /**
     * How strongly a message resembles the user's previously reported spam style.
     *
     * A matching domain is the strongest signal. Three shared meaningful tokens are enough to cross
     * the Normal threshold on their own; two only nudge a message for Strict.
     */
    fun learnedStyleScore(learnedFeatures: Set<String>, rawBody: String): Float {
        if (learnedFeatures.isEmpty()) return 0f
        val keys = featureKeys(rawBody)
        if (keys.isEmpty()) return 0f
        val domainHit = keys.any { it.startsWith("d:") && it in learnedFeatures }
        if (domainHit) return 0.80f
        val tokenHits = keys.count { it.startsWith("t:") && it in learnedFeatures }
        return when {
            tokenHits >= 3 -> 0.75f
            tokenHits == 2 -> 0.50f
            else -> 0f
        }
    }

    private fun domainOf(url: String): String? {
        val cleaned = url.lowercase()
            .removePrefix("https://")
            .removePrefix("http://")
            .removePrefix("www.")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .trim()
            .trimEnd { !it.isLetterOrDigit() }
        return cleaned.takeIf { it.contains('.') && it.length >= 4 }
    }

    private fun sha256(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private val TOKEN_SPLIT = Regex("""[\s.,!?:؛،«»()\[\]"'/\-]+""")

    private const val MAX_STYLE_TOKENS = 16

    private const val MIN_CAMPAIGN_TOKEN_LENGTH = 2
    private const val MAX_CAMPAIGN_TOKEN_LENGTH = 12

    private val STOP_WORDS = setOf(
        "سلام", "درود", "خوب", "خوبی", "برای", "است", "هست", "بود", "شود", "شد",
        "شما", "من", "ما", "این", "آن", "های", "هایی", "لطف", "لطفا", "ممنون",
        "تشکر", "باشید", "دارد", "دارم", "کنید", "بکنید", "می", "هم", "یا",
        "که", "را", "از", "به", "در", "با", "تا", "بر", "و", "ای",
        "the", "and", "for", "you", "your", "are", "with", "this", "that", "from", "have",
    )
}
