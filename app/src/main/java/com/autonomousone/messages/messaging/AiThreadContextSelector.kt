package com.autonomousone.messages.messaging

/** One message as the pure context selector sees it — Android-free mirror of model/Sms.kt. */
data class AiThreadMessage(
    val id: Long,
    val type: Int,
    val sender: String,
    val body: String
) {
    override fun toString(): String =
        "AiThreadMessage(id=" + id + ", type=" + type + ", hasBody=" + body.isNotEmpty() + ")"
}

/**
 * The two local-context bodies sent with a suggestion request (v0.45b, privacy-safe v0.49).
 *
 * [inboundId] doubles as the fetch/cache key: when it is null there is no inbound message whose
 * body may leave the device, and the caller must not fetch or render a row (today's behaviour).
 *
 * [toString] never contains a body or a sender: message text must not be printable.
 */
data class AiThreadContext(
    val inboundId: Long? = null,
    val inboundBody: String? = null,
    val outboundBody: String? = null
) {
    /** True when at least one inbound body was found that is NOT LOCAL_ONLY. */
    val hasUsableInbound: Boolean get() = inboundId != null && inboundBody != null

    override fun toString(): String =
        "AiThreadContext(inboundId=" + inboundId +
            ", hasInboundBody=" + (inboundBody != null) +
            ", hasOutboundBody=" + (outboundBody != null) + ")"
}

/**
 * v0.49 — privacy-safe local thread context for the GOD AI suggestion request.
 *
 * Why: v0.45b sent the single NEWEST inbound/outbound bodies. If a bank-transfer receipt (or any
 * OTP/financial SMS) arrived after the customer's real message, that LOCAL_ONLY body became
 * last_inbound — the conversation row was hidden (fail-closed check) and the server intent was
 * poisoned. Owner feedback: the customer follow-up («زحمت تمدید با شما») produced no suggestion at
 * all while the bank receipt sat on top.
 *
 * What: walk back from the newest row and pick the newest inbound AND the newest outbound whose
 * body passes the caller's LOCAL_ONLY predicate (the SAME ThreadLocalOnlyPolicy firewall used by
 * the message path). A bank/OTP body can therefore never be the sent context, and when no usable
 * inbound exists the result is empty -> the caller behaves exactly as today.
 *
 * Pure and dependency-injected so it is unit-tested on the JVM without Android.
 */
object AiThreadContextSelector {

    /**
     * @param messages the open thread, oldest -> newest (the ViewModel's canonical order).
     * @param isLocalOnly the ADR-006 verdict for ONE message (sender + body), evaluated only for
     *   the rows the scan has to look at.
     */
    fun select(
        messages: List<AiThreadMessage>,
        isLocalOnly: (AiThreadMessage) -> Boolean
    ): AiThreadContext {
        var inbound: AiThreadMessage? = null
        var outbound: AiThreadMessage? = null
        for (index in messages.indices.reversed()) {
            val message = messages[index]
            when (message.type) {
                AiSuggestionsProtocol.SMS_TYPE_INBOX ->
                    if (inbound == null && !isLocalOnly(message)) inbound = message
                AiSuggestionsProtocol.SMS_TYPE_SENT ->
                    if (outbound == null && !isLocalOnly(message)) outbound = message
            }
            if (inbound != null && outbound != null) break
        }
        return AiThreadContext(
            inboundId = inbound?.id,
            inboundBody = inbound?.body,
            outboundBody = outbound?.body
        )
    }
}
