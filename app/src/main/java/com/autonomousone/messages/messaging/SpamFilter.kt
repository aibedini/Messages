package com.autonomousone.messages.messaging

import com.autonomousone.messages.utils.DigitNormalizer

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
)

/** Pure rule matching and Persian/English normalization. No Android, no I/O. */
object SpamRules {

    private val urlPattern = Regex(
        "(?i)(https?://|www\\.|t\\.me/|telegram\\.me/|wa\\.me/|instagram\\.com/|" +
            "bit\\.ly/|cutt\\.ly/|tinyurl\\.com/|goo\\.gl/|s\\.id/)\\S+"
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

            SpamRuleType.HAS_LINK -> urlPattern.containsMatchIn(body)

            SpamRuleType.REGEX -> value.isNotBlank() && runCatching {
                Regex(value, RegexOption.IGNORE_CASE).containsMatchIn(body)
            }.getOrDefault(false)
        }
    }

    fun firstMatch(policy: SpamPolicy, rawSender: String, rawBody: String): SpamRule? =
        policy.rules.firstOrNull { matches(it, rawSender, rawBody) }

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
}
