package com.autonomousone.messages.security

/**
 * The message text a conversation summary sealed with the ordinary key may carry. Every linked device
 * can read that key, so protected text must not be in it.
 */
object SummaryPreview {

    /**
     * @param snippet the conversation's stored preview.
     * @param latestBody the full text of its newest message, or null when it cannot be read.
     * @param sender that message's address, as the message path classifies it.
     * @return [snippet], or null when the message path would protect or withhold the message, or when
     *   the snippet is not certainly the whole text that was classified.
     */
    fun text(
        snippet: String,
        latestBody: String?,
        sender: String,
        localOnlySenders: Set<String>,
        syncAllowlist: Set<String>,
        financialPolicy: SensitiveMessageFirewall.Policy,
        ambiguityMode: SensitiveMessageFirewall.AmbiguityMode,
    ): String? {
        if (latestBody == null || latestBody != snippet) return null
        val verdict = SensitiveMessageFirewall.classify(sender, latestBody)
        if (verdict.category != SensitiveMessageFirewall.Category.NORMAL) return null
        val policy = SensitiveMessageFirewall.resolvePolicy(
            verdict, sender, localOnlySenders, syncAllowlist, financialPolicy, ambiguityMode,
        )
        return snippet.takeIf { policy != SensitiveMessageFirewall.Policy.LOCAL_ONLY }
    }
}
