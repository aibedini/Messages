package com.autonomousone.messages

import com.autonomousone.messages.messaging.AiThreadContext
import com.autonomousone.messages.messaging.AiThreadContextSelector
import com.autonomousone.messages.messaging.AiThreadMessage
import com.autonomousone.messages.messaging.AiSuggestionsProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.49 privacy-safe local thread context selection — pure-JVM proof:
 *
 * - the sent last_inbound/last_outbound are the NEWEST bodies that are NOT LOCAL_ONLY
 *   (bank/OTP receipts are LOCAL_ONLY per ADR-006 and must never leave the phone),
 * - a bank receipt on top of the thread no longer hides or poisons the customer follow-up,
 * - when no usable inbound exists the result is empty, so the conversation screen behaves
 *   exactly as before (no fetch, no row).
 */
class AiSuggestionsThreadContextTest {

    private val inbound = AiSuggestionsProtocol.SMS_TYPE_INBOX
    private val sent = AiSuggestionsProtocol.SMS_TYPE_SENT

    private fun message(id: Long, type: Int, body: String, sender: String = "09120000000") =
        AiThreadMessage(id = id, type = type, sender = sender, body = body)

    /** Predicate standing in for ThreadLocalOnlyPolicy: fixtures mark LOCAL_ONLY bodies. */
    private val localOnly: (AiThreadMessage) -> Boolean = { it.body.startsWith("LOCAL_ONLY:") }

    @Test
    fun emptyThreadHasNoUsableInbound() {
        val context = AiThreadContextSelector.select(emptyList(), localOnly)
        assertNull(context.inboundId)
        assertNull(context.inboundBody)
        assertNull(context.outboundBody)
        assertFalse(context.hasUsableInbound)
    }

    @Test
    fun picksTheNewestNonLocalInboundAndOutbound() {
        val messages = listOf(
            message(1, inbound, "پیام قدیمی"),
            message(2, sent, "پاسخ قدیمی"),
            message(3, inbound, "زحمت تمدید با شما"),
            message(4, sent, "پاسخ جدید")
        )
        val context = AiThreadContextSelector.select(messages, localOnly)
        assertEquals("پاسخ جدید", context.outboundBody)
        assertEquals(3L, context.inboundId)
        assertEquals("زحمت تمدید با شما", context.inboundBody)
        assertTrue(context.hasUsableInbound)
    }

    @Test
    fun aBankReceiptOnTopIsSkippedForTheCustomerFollowUp() {
        // Owner scenario: the bank-transfer receipt is the NEWEST inbound; the real customer
        // message and our previous reply sit just below it. The receipt is LOCAL_ONLY, so the
        // selector must send the customer message instead — never the bank body.
        val messages = listOf(
            message(10, sent, "حجم تمدید می‌فرمایید؟"),
            message(11, inbound, "زحمت تمدید با شما 🙏", sender = "09121111111"),
            message(12, inbound, "LOCAL_ONLY: مبلغ ۱٬۲۰۰٬۰۰۰ ریال به کارت ****۸۷۲۸ واریز شد", sender = "Bank")
        )
        val context = AiThreadContextSelector.select(messages, localOnly)
        assertEquals(11L, context.inboundId)
        assertEquals("زحمت تمدید با شما 🙏", context.inboundBody)
        assertEquals("حجم تمدید می‌فرمایید؟", context.outboundBody)
        assertFalse(context.inboundBody!!.contains("LOCAL_ONLY"))
    }

    @Test
    fun bankOnlyThreadHasNoUsableInboundAndSendsNothing() {
        var checked = 0
        val counting: (AiThreadMessage) -> Boolean = { message ->
            checked++
            localOnly(message)
        }
        val messages = listOf(
            message(1, inbound, "LOCAL_ONLY: رمز پویا ۱۲۳۴۵"),
            message(2, sent, "LOCAL_ONLY: کارت من ****۱۲۳۴"),
            message(3, inbound, "LOCAL_ONLY: مبلغ ۵۰۰٬۰۰۰ ریال برداشت شد")
        )
        val context = AiThreadContextSelector.select(messages, counting)
        assertNull(context.inboundId)
        assertNull(context.inboundBody)
        assertNull(context.outboundBody)
        assertFalse(context.hasUsableInbound)
        assertEquals(3, checked)
    }

    @Test
    fun localOnlyOutboundIsSkippedAndAnOlderSafeOneIsUsed() {
        val messages = listOf(
            message(1, inbound, "سلام"),
            message(2, sent, "سلام، وقت بخیر"),
            message(3, sent, "LOCAL_ONLY: شماره کارت من 1234 است")
        )
        val context = AiThreadContextSelector.select(messages, localOnly)
        assertEquals("سلام، وقت بخیر", context.outboundBody)
        assertEquals(1L, context.inboundId)
    }

    @Test
    fun aNewerCustomerFollowUpAfterABankReceiptBecomesTheKey() {
        // The bank receipt arrived first, then the customer follow-up: the follow-up wins (new
        // key -> the conversation screen re-arms its debounced fetch and refreshes the suggestion).
        val before = listOf(
            message(1, inbound, "LOCAL_ONLY: واریز ۱٬۲۰۰٬۰۰۰ ریال", sender = "Bank"),
            message(2, sent, "پاسخ قبلی")
        )
        val after = before + message(3, inbound, "زحمت تمدید با شما 🙏", sender = "09121111111")

        val contextBefore = AiThreadContextSelector.select(before, localOnly)
        assertNull(contextBefore.inboundId)

        val contextAfter = AiThreadContextSelector.select(after, localOnly)
        assertEquals(3L, contextAfter.inboundId)
        assertEquals("زحمت تمدید با شما 🙏", contextAfter.inboundBody)
    }

    @Test
    fun scanningStopsOnceBothContextsAreFound() {
        var checked = 0
        val counting: (AiThreadMessage) -> Boolean = { message ->
            checked++
            localOnly(message)
        }
        val messages = listOf(
            message(1, inbound, "قدیمی"),
            message(2, inbound, "جدیدترین پیام مشتری"),
            message(3, sent, "جدیدترین پاسخ")
        )
        AiThreadContextSelector.select(messages, counting)
        // newest row (outbound) + one inbound are enough: the older inbound is never classified.
        assertEquals(2, checked)
    }

    @Test
    fun contextToStringNeverContainsABodyOrSender() {
        val messages = listOf(
            message(1, inbound, "متن حساس مشتری", sender = "09121111111"),
            message(2, sent, "متن حساس پاسخ")
        )
        val context = AiThreadContextSelector.select(messages, localOnly)
        val text: String = context.toString()
        assertFalse(text.contains("متن حساس"))
        assertFalse(text.contains("09121111111"))
        val emptyText: String = AiThreadContext().toString()
        assertTrue(emptyText.contains("inboundId=null"))
    }
}
