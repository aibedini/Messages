package com.autonomousone.messages.sms

import android.app.Activity
import android.telephony.SmsManager
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import android.telephony.SmsMessage
import com.autonomousone.messages.data.MessagesDatabase
import com.autonomousone.messages.data.MessageEntity
import com.autonomousone.messages.data.MessageMutation
import com.autonomousone.messages.data.SegmentCallbackState
import com.autonomousone.messages.data.SendSegmentEntity
import com.autonomousone.messages.data.TelephonySyncCoordinator
import com.autonomousone.messages.event.SmsEventBus
import com.autonomousone.messages.gateway.GatewayDeliveryReports
import com.autonomousone.messages.gateway.WebhookDispatchPolicy
import com.autonomousone.messages.gateway.WebhookEngine
import com.autonomousone.messages.utils.DiagnosticLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Durable modem callbacks for outgoing SMS rows.
 *
 * This receiver is manifest-declared and targeted by an explicit PendingIntent,
 * so SENT/DELIVERED results still arrive after the screen or app process that
 * initiated the send has gone away. Multipart results are aggregated before a
 * message leaves PENDING or becomes DELIVERED.
 *
 * V2: Uses mutate(RefreshStatus) for O(1) targeted status update instead of
 * notifyResume() which triggered a full provider scan.
 */
class SmsStatusReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // Read resultCode BEFORE goAsync(): goAsync() detaches the pending result from the
        // receiver, and getResultCode() then answers 0 for every callback, RESULT_OK included.
        val callbackResultCode = resultCode
        // Keep the broadcast alive until provider + ledger persistence finish.
        val pendingResult = goAsync()
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val finishOnce = { if (finished.compareAndSet(false, true)) pendingResult.finish() }
        val work = appScope.launch {
            try {
                processStatusIntent(context.applicationContext, intent, callbackResultCode)
            } finally {
                finishOnce()
            }
        }
        // The system kills the process with an ANR if the broadcast is not finished in time. A
        // stalled DB writer must never cost the whole app: release the broadcast at the deadline and
        // let the work complete in the background.
        appScope.launch {
            kotlinx.coroutines.withTimeoutOrNull(BROADCAST_DEADLINE_MS) { work.join() }
            if (work.isActive) {
                DiagnosticLog.event("SMS_CALLBACK", "broadcast_deadline_released action=${intent.action}")
            }
            finishOnce()
        }
    }

    private suspend fun processStatusIntent(context: Context, intent: Intent, callbackResultCode: Int) {
        val rowId = intent.getLongExtra(EXTRA_ROW_ID, -1L)
        val partIndex = intent.getIntExtra(EXTRA_PART_INDEX, 0).coerceAtLeast(0)
        val partCount = intent.getIntExtra(EXTRA_PART_COUNT, 1).coerceAtLeast(1)
        val subscriptionId = intent.getIntExtra(EXTRA_SUBSCRIPTION_ID, -1)
        // The platform's own answer for the line that carried this part, when it supplies one. It is
        // NOT our send-time extra: a device that ignores the requested binding reports the default
        // line here, and that is the only durable evidence of a misrouted send.
        val platformSubscriptionId = intent.getIntExtra(PLATFORM_SUBSCRIPTION_EXTRA, -1)
        val sendAttemptId = intent.getLongExtra(EXTRA_SEND_ATTEMPT_ID, rowId)
        val delivered = intent.action == ACTION_SMS_DELIVERED
        val phase = if (delivered) SmsStatusPolicy.Phase.DELIVERED else SmsStatusPolicy.Phase.SENT
        val ok = callbackResultCode == Activity.RESULT_OK
        // PR-11.2 (v2.6.23): process the SEND-side ledger even when the
        // provider row id is missing/invalid (persistToSent fallback). The
        // callback still proves the modem accepted a segment, so the carrier
        // counter must record it under the synthetic id rather than losing it.
        val ledgerRowId = if (rowId > 0L) rowId else sendAttemptId
        // A SENT callback is the modem's local transport ACK, not a delivery
        // verdict. Affected Samsung/RIL combinations return multiple non-OK
        // codes after the SMSC has accepted and delivered the message. Never
        // write those vendor results into Telephony.Sms.STATUS as FAILED: that
        // poisons the shared provider and makes every SMS app show a false
        // "Not delivered". SmsSender still marks synchronous dispatch
        // exceptions as real failures before any callback exists.
        val deliveryParse = if (phase == SmsStatusPolicy.Phase.DELIVERED) {
            parseDeliveryEvidence(intent, ok)
        } else {
            null
        }
        val deliveryEvidence = deliveryParse?.evidence ?: SmsStatusPolicy.DeliveryEvidence.UNKNOWN
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (platformSubscriptionId >= 0 && subscriptionId >= 0 &&
            platformSubscriptionId != subscriptionId
        ) {
            DiagnosticLog.event(
                "SMS_SIM_ROUTE",
                "callback-on-other-sim row=$rowId sent=$subscriptionId platform=$platformSubscriptionId"
            )
        }
        DiagnosticLog.event(
            "SMS_CALLBACK",
            "row=$rowId phase=$phase part=${partIndex + 1}/$partCount sub=$subscriptionId " +
                "result=$callbackResultCode/${resultCodeName(callbackResultCode)} evidence=$deliveryEvidence " +
                "radioError=${intent.getIntExtra("errorCode", 0)} " +
                "pduBytes=${intent.getByteArrayExtra("pdu")?.size ?: 0}"
        )

        // v2.6.12: exact diagnostic for the "red ! but message WAS delivered"
        // report. RESULT_ERROR_GENERIC_FAILURE is modem-level and ambiguous:
        // the SMSC may still accept and deliver a UCS-2 (Persian) submit.
        // Logging the precise code + part lets us tune retry policy per code.
        if (!ok) {
            val verdict = if (phase == SmsStatusPolicy.Phase.SENT) {
                "TRANSPORT_UNCONFIRMED"
            } else {
                "DELIVERY_REPORT_GAP"
            }
            Log.w(
                TAG,
                "sms callback $verdict rowId=$rowId part=${partIndex + 1}/$partCount " +
                    "phase=${if (delivered) "DELIVERED" else "SENT"} resultCode=$callbackResultCode " +
                    "codeName=${resultCodeName(callbackResultCode)}"
            )
        }

        // ── Send-segment ledger (SENT callbacks only) ──────────────────────
        // ONE row per carrier-billable SEGMENT. v2.6.18: "confirmed" follows
        // the v2.6.15 AMBIGUOUS_ACCEPTED verdict, NOT raw RESULT_OK: on the
        // affected RIL/IR-MCI combinations the radio returns
        // GENERIC_FAILURE for submits the SMSC actually accepted. Counting
        // only RESULT_OK froze the Home chip at whatever it last honestly
        // reached (user report: "stuck on 71") while messages kept sending
        // and showing Sent. Explicit radio-level failures (NO_SERVICE,
        // RADIO_OFF, NULL_PDU) are NOT billable and stay success=false.
        val appContext = context.applicationContext
        val ledgerDao = MessagesDatabase.get(appContext).sendSegmentDao()
        if (!delivered) {
            // Per-part verdict from the raw modem result:
            //   RESULT_OK                         -> CONFIRMED
            //   NO_SERVICE / RADIO_OFF / NULL_PDU -> FAILED  (definite refusal)
            //   GENERIC_FAILURE / unknown         -> UNCONFIRMED (ambiguous)
            //
            // Deliberately NOT "non-OK == FAILED" (GENERIC_FAILURE is followed
            // by real delivery on affected RILs) and deliberately NOT "the API
            // returned, so it was sent": the second reading is what made a dead
            // SIM with no credit render as a successful single tick.
            val verdict = SmsSendPolicy.classifySentResult(callbackResultCode)
            val state = when (verdict) {
                SentPartVerdict.CONFIRMED -> SegmentCallbackState.CONFIRMED
                SentPartVerdict.UNCONFIRMED -> SegmentCallbackState.AMBIGUOUS
                SentPartVerdict.FAILED -> SegmentCallbackState.FAILED
            }
            // ── the transport gate learns the truth from THIS callback ───────
            //
            // Not from "SmsManager did not throw". Evidence is aggregated per logical send: a rate
            // limit on ANY part opens the SIM's cooldown, and only a fully confirmed multipart send
            // clears it. A callback for an older/already-timed-out row is ignored rather than allowed
            // to release the send that is currently in flight.
            SmsTransportGate.onSentCallback(
                subscriptionId = subscriptionId,
                rowId = rowId,
                partIndex = partIndex,
                resultCode = callbackResultCode,
                errorCode = intent.getIntExtra("errorCode", 0).takeIf { it != 0 }
            )
            // Only a stable CODE is persisted; user-facing text is generated at
            // render time, so no translated string is ever stored as state.
            val failureCode = when (verdict) {
                SentPartVerdict.CONFIRMED -> null
                SentPartVerdict.UNCONFIRMED -> SmsSendPolicy.ambiguousReason(callbackResultCode).code
                SentPartVerdict.FAILED -> SmsSendPolicy.hardFailure(callbackResultCode)?.code
            }
            val callbackAt = System.currentTimeMillis()
            try {
                val dao = ledgerDao
                // Targeted UPDATE of the callback columns only. It never
                // REPLACEs the row, so the immutable submittedAt — and with it
                // the calendar day this segment is counted in — cannot be
                // changed, deleted or doubled by a late/duplicate callback.
                val updated = dao.applyCallback(
                    rowId = ledgerRowId,
                    partIndex = partIndex,
                    callbackAt = callbackAt,
                    callbackResult = callbackResultCode,
                    callbackState = state,
                    callbackFailureCode = failureCode
                )
                if (updated == 0) {
                    // The callback beat the native submission write. Park the
                    // row with an unknown submission time and re-apply: which-
                    // ever writer lands second, the final row is identical.
                    dao.insertSubmission(
                        SendSegmentEntity(
                            rowId = ledgerRowId,
                            partIndex = partIndex,
                            partCount = partCount,
                            submittedAt = null,
                            subscriptionId = subscriptionId,
                            callbackAt = callbackAt,
                            callbackResult = callbackResultCode,
                            callbackState = state,
                            callbackFailureCode = failureCode
                        )
                    )
                    dao.applyCallback(
                        rowId = ledgerRowId,
                        partIndex = partIndex,
                        callbackAt = callbackAt,
                        callbackResult = callbackResultCode,
                        callbackState = state,
                        callbackFailureCode = failureCode
                    )
                }
            } catch (e: Exception) {
                // Telemetry must never break status processing.
                Log.w(TAG, "send ledger callback update failed id=" + rowId + " part=" + partIndex, e)
                DiagnosticLog.event(
                    "SMS_LEDGER",
                    "callback-update-failed row=" + rowId + " part=" + (partIndex + 1) + "/" + partCount,
                    e
                )
            }
        }

        // Provider status mutations require a real provider row. The ledger
        // above remains valid when Telephony failed to return one.
        if (rowId <= 0L) return

        // SENT-side verdicts come from the DURABLE LEDGER, not from a set of part
        // indices: the ledger is what knows whether each part was confirmed,
        // ambiguous or refused, and it survives process death and reboot. If the
        // ledger write above failed, the message stays PENDING — fail-safe, never
        // a false success tick.
        val ledgerStates = runCatching { ledgerDao.callbackStatesForRow(rowId) }
            .getOrDefault(emptyList())
        val sentConfirmed = ledgerStates.count { it == SegmentCallbackState.CONFIRMED }
        val sentUnconfirmed = ledgerStates.count { it == SegmentCallbackState.AMBIGUOUS }
        val sentFailed = ledgerStates.count { it == SegmentCallbackState.FAILED }

        val nextStatus = synchronized(LOCK) {
            // DELIVERED evidence is tracked separately and is monotonic: it can
            // only UPGRADE a message, never downgrade it. Versioned keys
            // deliberately ignore callback state written by the pre-PDU policies
            // in v2.6.13..16.
            val dlvDoneKey = "v2617_${rowId}_dlv_parts"
            val dlvPendingKey = "v2617_${rowId}_dlv_pending"
            val dlvFailedKey = "v2617_${rowId}_dlv_failed"
        // Its own key, so a NOT_CONFIRMED part is never miscounted as failed or done. Adding a key is
        // additive: an in-flight ledger written by an older build simply starts this set empty.
        val dlvUnconfirmedKey = "v2617_${rowId}_dlv_unconfirmed"
            val edit = prefs.edit()

            if (phase == SmsStatusPolicy.Phase.DELIVERED && !ok) {
                Log.w(
                    TAG,
                    "delivery-report gap: rowId=$rowId part=${partIndex + 1}/$partCount " +
                        "resultCode=$callbackResultCode codeName=${resultCodeName(callbackResultCode)} — " +
                        "message stays SENT (delivery may have happened; reports are lossy)"
                )
            }

            val dlvDone = prefs.getStringSet(dlvDoneKey, emptySet()).orEmpty().toMutableSet()
            val dlvPending = prefs.getStringSet(dlvPendingKey, emptySet()).orEmpty().toMutableSet()
            val dlvFailed = prefs.getStringSet(dlvFailedKey, emptySet()).orEmpty().toMutableSet()
            val dlvUnconfirmed = prefs.getStringSet(dlvUnconfirmedKey, emptySet()).orEmpty().toMutableSet()
            // Per-part delivery evidence is monotonic: DELIVERED is strongest
            // and can never be downgraded by a duplicate/stale report; TEMPORARY
            // may advance to FAILED or DELIVERED; UNKNOWN leaves prior evidence
            // untouched.
            if (phase == SmsStatusPolicy.Phase.DELIVERED) {
                val part = partIndex.toString()
                when (deliveryEvidence) {
                    SmsStatusPolicy.DeliveryEvidence.DELIVERED -> {
                        dlvPending.remove(part)
                        dlvFailed.remove(part)
                        dlvDone += part
                    }
                    SmsStatusPolicy.DeliveryEvidence.FAILED -> if (part !in dlvDone) {
                        dlvPending.remove(part)
                        dlvFailed += part
                    }
                    SmsStatusPolicy.DeliveryEvidence.NOT_CONFIRMED ->
                        // The network's FINAL answer is "delivery not confirmed" (0x01 forwarded but
                        // unconfirmed, 0x02 replaced by the SC). That is not a success and not a failure,
                        // so the part leaves the pending set without joining the failed set — recording it
                        // as failed would tell the user the message was rejected, which the network did
                        // not say.
                        if (part !in dlvDone && part !in dlvFailed) {
                            dlvPending.remove(part)
                            dlvUnconfirmed += part
                        }
                    SmsStatusPolicy.DeliveryEvidence.TEMPORARY ->
                        if (part !in dlvDone && part !in dlvFailed) dlvPending += part
                    SmsStatusPolicy.DeliveryEvidence.UNKNOWN -> Unit
                }
            }
            edit.putStringSet(dlvDoneKey, dlvDone)
                .putStringSet(dlvPendingKey, dlvPending)
                .putStringSet(dlvFailedKey, dlvFailed)
                .putStringSet(dlvUnconfirmedKey, dlvUnconfirmed)
            if (delivered) edit.commit() else edit.apply()

            SmsStatusPolicy.nextStatus(
                sentConfirmedParts = sentConfirmed,
                sentUnconfirmedParts = sentUnconfirmed,
                sentFailedParts = sentFailed,
                dlvPartsDone = dlvDone.size,
                dlvPartsPending = dlvPending.size,
                dlvPartsFailed = dlvFailed.size,
                dlvPartsNotConfirmed = dlvUnconfirmed.size,
                partCount = partCount
            )
        }


        if (delivered && deliveryEvidence != SmsStatusPolicy.DeliveryEvidence.UNKNOWN &&
            deliveryEvidence != SmsStatusPolicy.DeliveryEvidence.TEMPORARY &&
            nextStatus in listOf(Telephony.Sms.STATUS_COMPLETE, Telephony.Sms.STATUS_FAILED)) {
            // Persist the report before the provider/UI write: an app death in
            // between must not lose the carrier evidence needed by GMweb.
            //
            // The part/SIM metadata travels WITH the aggregate verdict: GMweb needs to know that a
            // `delivered` verdict covers all N parts, and which line actually carried them — and the
            // subscription recorded here is the SEND-TIME one (from the PendingIntent), never a
            // re-read of the current default after the fact.
            val persisted = runCatching {
                GatewayDeliveryReports.recordFinal(
                    context = context,
                    rowId = rowId,
                    providerStatus = nextStatus,
                    at = System.currentTimeMillis(),
                    segmentIndex = partIndex,
                    segmentCount = partCount,
                    subscriptionId = subscriptionId.takeIf { it >= 0 },
                    carrierResultCode = callbackResultCode
                )
            }.onFailure { Log.w(TAG, "GMweb delivery-report persistence failed", it) }
                .getOrDefault(false)
            DiagnosticLog.event(
                "GM_DELIVERY",
                "persisted=$persisted row=$rowId part=${partIndex + 1}/$partCount " +
                    "status=${if (nextStatus == Telephony.Sms.STATUS_COMPLETE) "delivered" else "failed"} " +
                    "evidence=$deliveryEvidence sub=$subscriptionId code=$callbackResultCode"
            )
        }
        // Decided before anything says "failed": a message that will be resent after a call stays
        // pending, so that no linked device sees a failure that is not one.
        val queuedForResend = !delivered && try {
            SmsCallRetry.onSentCallback(appContext, ledgerDao, rowId, partCount, subscriptionId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Unknown is "not queued": the status, verdict and refresh below must still happen.
            Log.w(TAG, "call-retry check failed row=$rowId", e)
            false
        }
        val resendPending = queuedForResend && nextStatus == Telephony.Sms.STATUS_FAILED
        if (!resendPending) {
            updateProvider(context, rowId, nextStatus, delivered && nextStatus == Telephony.Sms.STATUS_COMPLETE)
        }
        DiagnosticLog.event(
            "SMS_STATE",
            "row=$rowId providerStatus=$nextStatus evidence=$deliveryEvidence resendPending=$resendPending"
        )
        // ── APP-OWNED TRANSPORT VERDICT ─────────────────────────────────────
        //
        // The provider status above cannot carry this: STATUS_PENDING means both "still collecting
        // callbacks" and "an ambiguous result arrived", and a restart that cannot tell them apart
        // reports a possibly-sent message as still in progress (or worse, as sent). This is the write
        // that makes an ambiguous outcome survive process death and reboot.
        // SENT callbacks only: a delivery report's result code is not the send result, and writing it
        // here would replace the recorded send result and its failure reason.
        if (!delivered && !resendPending) {
            recordTransportState(
                context = context,
                ledgerDao = ledgerDao,
                rowId = rowId,
                partCount = partCount,
                callbackResultCode = callbackResultCode,
                radioErrorCode = intent.getIntExtra("errorCode", 0).takeIf { it != 0 }
            )
        }

        // ── APP-OWNED DELIVERY EVIDENCE ─────────────────────────────────────
        //
        // The provider's STATUS cannot carry this: it is the handset's own delivery field, it holds no
        // TP-Status, and a negative report and a missing report can look alike. Before this write, the
        // carrier's verdict reached only logcat and `GatewayDeliveryReports` (gateway sends only), so a
        // LOCAL message the carrier reported as undelivered could not be explained after a restart —
        // the app knew at callback time and forgot.
        if (phase == SmsStatusPolicy.Phase.DELIVERED && deliveryParse != null) {
            recordDeliveryEvidence(
                context = context,
                rowId = rowId,
                tpStatus = deliveryParse.tpStatus,
                evidence = deliveryParse.evidence,
                resultCode = callbackResultCode
            )
        }
        // One line per callback, so the durable log shows the carrier evidence arriving even when it
        // does not (yet) complete the aggregate verdict — a missing DLR is otherwise invisible.
        DiagnosticLog.event(
            "GM_DELIVERY",
            "callback_received row=$rowId part=${partIndex + 1}/$partCount " +
                "phase=${if (delivered) "DELIVERED" else "SENT"} evidence=$deliveryEvidence " +
                "code=$callbackResultCode sub=$subscriptionId aggregate=$nextStatus"
        )

        // v2.6.13: targeted status mutation — only refresh this message.
        if (!resendPending) {
            TelephonySyncCoordinator.get(context).mutate(
                MessageMutation.RefreshStatus(
                    source = MessageEntity.SOURCE_SMS,
                    providerId = rowId
                )
            )
        }

        if (!delivered) {
            reportSentToWebhook(appContext, rowId, sentConfirmed, sentUnconfirmed, sentFailed, partCount)
        }
    }

    /**
     * Live sync of outgoing SMS. Every send of the app ends in this receiver, so this is the one place
     * that covers the composer, suggestions, notification replies, schedules and the web/gateway.
     * Never throws: the webhook is best-effort and must not break status processing.
     */
    private fun reportSentToWebhook(
        context: Context,
        rowId: Long,
        confirmed: Int,
        ambiguous: Int,
        failed: Int,
        partCount: Int
    ) {
        val status = WebhookDispatchPolicy.sentStatus(confirmed, ambiguous, failed, partCount) ?: return
        runCatching {
            val row = SmsProviderRow.read(context, rowId) ?: return
            WebhookEngine.sendSentWebhook(context, row.address, row.body, row.date, row.threadId, status)
        }.onFailure { Log.w(TAG, "sent webhook failed: ${it.javaClass.simpleName}") }
    }

    /**
     * Persists the APP-OWNED transport verdict for this message from the durable ledger.
     *
     * Reads the same `send_segments` rows the provider-status derivation reads, plus the immutable
     * submission fact, and then writes ONE verdict onto the mirror row. Doing it here — rather than
     * deriving it inside each UI surface — is what keeps the bubble, the conversation list and the
     * details screen telling the same story about the same message.
     *
     * Never throws: a status broadcast must not fail because a bookkeeping write did. A missing
     * verdict leaves the previous one in place, which is the conservative direction — the ledger still
     * holds the truth and the next callback (or the next read) re-derives it.
     */
    private suspend fun recordTransportState(
        context: android.content.Context,
        ledgerDao: com.autonomousone.messages.data.SendSegmentDao,
        rowId: Long,
        partCount: Int,
        callbackResultCode: Int,
        radioErrorCode: Int?
    ) {
        try {
            val states = ledgerDao.callbackStatesForRow(rowId)
            val submittedParts = ledgerDao.submittedPartsForRow(rowId)
            val verdicts = states.map { state ->
                when (state) {
                    SegmentCallbackState.CONFIRMED -> SegmentCallbackVerdict.CONFIRMED
                    SegmentCallbackState.AMBIGUOUS -> SegmentCallbackVerdict.AMBIGUOUS
                    SegmentCallbackState.FAILED -> SegmentCallbackVerdict.FAILED
                    SegmentCallbackState.PENDING -> SegmentCallbackVerdict.PENDING
                }
            }
            // The most severe recorded cause, so the "Not sent" detail has a reason. A confirmed part
            // contributes nothing; an ambiguous or failed one names why.
            val failureCode = states.indices
                .mapNotNull { index -> states[index] to index }
                .firstOrNull { (state, _) ->
                    state == SegmentCallbackState.FAILED || state == SegmentCallbackState.AMBIGUOUS
                }
                ?.let { (state, _) ->
                    if (state == SegmentCallbackState.FAILED) {
                        SmsSendPolicy.hardFailure(callbackResultCode)?.code
                            ?: SmsSendFailure.CarrierRejected.code
                    } else {
                        SmsSendPolicy.ambiguousReason(callbackResultCode).code
                    }
                }
            val transport = resolveSendTransportState(
                callbackStates = verdicts,
                submittedPartsCount = submittedParts,
                partCount = partCount,
                failureCode = failureCode
            )
            val updated = MessagesDatabase.get(context.applicationContext)
                .messageDao()
                .recordSendState(
                    source = MessageEntity.SOURCE_SMS,
                    providerId = rowId,
                    state = transport.name,
                    failureCode = failureCode,
                    resultCode = callbackResultCode,
                    radioErrorCode = radioErrorCode,
                    updatedAt = System.currentTimeMillis()
                )
            DiagnosticLog.event(
                "SMS_STATE",
                "row=$rowId sendTransportState=${transport.name} code=${failureCode ?: "none"} " +
                    "parts=${verdicts.size} submitted=$submittedParts mirrored=${updated > 0}"
            )
        } catch (e: Exception) {
            Log.w(TAG, "transport-state write failed row=$rowId", e)
        }
    }

    /**
     * Persists the carrier's DELIVERY evidence durably.
     *
     * ## What is stored, and why all of it
     *
     * The raw TP-Status, its classification, the callback result code and the timestamp, plus a
     * monotonic rank. A user asking "why was this not delivered?" needs the exact number the network
     * sent, not a re-derivation from evidence that may no longer exist — and a classification alone
     * cannot be re-examined if the interpretation turns out to be wrong.
     *
     * ## Monotonicity
     *
     * The rank is enforced inside the UPDATE (see [MessageDao.recordDeliveryEvidence]), so a late or
     * duplicate UNKNOWN report cannot overwrite a confirmed DELIVERED one. That ordering is the whole
     * point: without it, one duplicated report turns a delivered message into "unknown" and the user
     * is told the opposite of what the carrier said.
     *
     * Never throws: a status broadcast must not fail because a bookkeeping write did. The previous
     * evidence stays in place, which is the conservative direction.
     */
    private suspend fun recordDeliveryEvidence(
        context: android.content.Context,
        rowId: Long,
        tpStatus: Int?,
        evidence: SmsStatusPolicy.DeliveryEvidence,
        resultCode: Int
    ) {
        try {
            val rank = when (evidence) {
                SmsStatusPolicy.DeliveryEvidence.DELIVERED ->
                    DeliveryEvidenceRank.DELIVERED
                SmsStatusPolicy.DeliveryEvidence.FAILED ->
                    DeliveryEvidenceRank.FAILED
                SmsStatusPolicy.DeliveryEvidence.NOT_CONFIRMED ->
                    DeliveryEvidenceRank.NOT_CONFIRMED
                SmsStatusPolicy.DeliveryEvidence.TEMPORARY ->
                    DeliveryEvidenceRank.TEMPORARY
                SmsStatusPolicy.DeliveryEvidence.UNKNOWN ->
                    DeliveryEvidenceRank.UNKNOWN
            }
            val dao = MessagesDatabase.get(context.applicationContext).messageDao()
            // The delivery report can beat the mirror row. Before this loop the verdict was
            // simply dropped in that window (the provider row carries no delivery evidence at
            // all), so a message the carrier confirmed as delivered could stay "Send status
            // unknown" for ever. A short bounded retry covers the real race: the sender's own
            // ingest lands in milliseconds, and a confirmed verdict is worth waiting for.
            var updated = 0
            var attempt = 0
            while (updated == 0 && attempt < EVIDENCE_WRITE_ATTEMPTS) {
                if (attempt > 0) delay(EVIDENCE_WRITE_RETRY_MS)
                attempt++
                updated = dao.recordDeliveryEvidence(
                    source = MessageEntity.SOURCE_SMS,
                    providerId = rowId,
                    at = System.currentTimeMillis(),
                    tpStatus = tpStatus,
                    evidence = evidence.name,
                    resultCode = resultCode,
                    rank = rank.ordinal
                )
            }
            DiagnosticLog.event(
                "SMS_DELIVERY_EVIDENCE",
                "row=$rowId evidence=${evidence.name} tpStatus=${tpStatus ?: "none"} " +
                    "rank=${rank.ordinal} mirrored=${updated > 0} attempts=$attempt"
            )
            if (updated == 0) {
                // The mirror row never appeared: the verdict is lost rather than misapplied,
                // and the diagnostic names the row so the missing identity can be traced.
                Log.w(
                    TAG,
                    "delivery evidence not applied: no mirror row for rowId=$rowId after " +
                        "$attempt attempts ($EVIDENCE_WRITE_RETRY_MS ms apart)"
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "delivery-evidence write failed row=$rowId", e)
        }
    }

    /**
     * Human-readable name for a SmsManager result code (diagnostics only).
     *
     * Delegates to [SmsResultCodes], the ONE canonical mapping. This file used to carry its own
     * five-constant copy that fell through to `CUSTOM_<code>`, so `106`
     * (`RESULT_RIL_REQUEST_RATE_LIMITED` — "the radio refused because requests were too frequent")
     * was printed as an unknown vendor value. A rate limit that reads as "CUSTOM_106" is invisible,
     * and invisible is how it gets mistaken for a carrier or balance problem. Two mappers over the
     * same code is how the diagnostics screen and the transport classifier come to disagree.
     */
    private fun resultCodeName(code: Int): String = SmsResultCodes.name(code)

    /**
     * deliveryIntent carries the raw SMS-STATUS-REPORT PDU. Parse TP-Status;
     * only fall back to the successful delivery callback when a vendor omits
     * or mangles the PDU. A failed callback without a parseable report is
     * UNKNOWN and must never manufacture STATUS_FAILED.
     */
    private fun parseDeliveryEvidence(
        intent: Intent,
        callbackOk: Boolean
    ): DeliveryParse {
        val pdu = intent.getByteArrayExtra("pdu")
        val declaredFormat = intent.getStringExtra("format")
        if (pdu != null && pdu.isNotEmpty()) {
            val formats = listOfNotNull(
                declaredFormat,
                SmsMessage.FORMAT_3GPP,
                SmsMessage.FORMAT_3GPP2
            ).distinct()
            for (format in formats) {
                val report = kotlin.runCatching { SmsMessage.createFromPdu(pdu, format) }.getOrNull()
                if (report != null && report.isStatusReportMessage) {
                    val evidence = if (format == SmsMessage.FORMAT_3GPP2) {
                        SmsStatusPolicy.classify3gpp2Status(report.status)
                    } else {
                        SmsStatusPolicy.classify3gppTpStatus(report.status)
                    }
                    DiagnosticLog.event(
                        "SMS_DELIVERY_PDU",
                        "format=$format tpStatus=${report.status} evidence=$evidence bytes=${pdu.size}"
                    )
                    // The RAW TP-Status travels out with the classification. It is the carrier's own
                    // statement, and a user inspecting a failed delivery needs the exact number the
                    // network sent — not only the app's broad reading of it. The PDU bytes themselves
                    // are deliberately NOT persisted: bulky, sensitive, and unnecessary once parsed.
                    return DeliveryParse(evidence = evidence, tpStatus = report.status)
                }
            }
        }
        return DeliveryParse(
            evidence = if (callbackOk) {
                SmsStatusPolicy.DeliveryEvidence.DELIVERED
            } else {
                SmsStatusPolicy.DeliveryEvidence.UNKNOWN
            },
            // No parseable report: null, NOT zero. Zero is a real 3GPP "delivered" code, so writing
            // it here would fabricate the strongest possible evidence out of a missing report.
            tpStatus = null
        )
    }

    /**
     * A parsed delivery callback: the classification AND the raw evidence behind it.
     *
     * Returned together because they must be persisted together — a stored classification with no raw
     * code cannot be re-examined, and a raw code with no classification forces every reader to
     * re-interpret it.
     */
    private data class DeliveryParse(
        val evidence: SmsStatusPolicy.DeliveryEvidence,
        val tpStatus: Int?
    )

    private fun updateProvider(context: Context, rowId: Long, status: Int, delivered: Boolean) {
        try {
            val values = ContentValues().apply {
                put(Telephony.Sms.STATUS, status)
                if (delivered) put(Telephony.Sms.DATE_SENT, System.currentTimeMillis())
            }
            context.contentResolver.update(
                Telephony.Sms.CONTENT_URI,
                values,
                "${Telephony.Sms._ID} = ?",
                arrayOf(rowId.toString())
            )
            Log.d(TAG, "SMS callback persisted: id=$rowId status=$status")
        } catch (error: Exception) {
            Log.w(TAG, "Unable to persist SMS callback for id=$rowId", error)
            DiagnosticLog.event("SMS_PROVIDER", "status-update-failed row=$rowId status=$status", error)
        }
    }

    companion object {
        const val ACTION_SMS_SENT = "com.autonomousone.messages.intent.SMS_SENT"
        const val ACTION_SMS_DELIVERED = "com.autonomousone.messages.intent.SMS_DELIVERED"
        const val EXTRA_ROW_ID = "row_id"
        const val EXTRA_PART_INDEX = "part_index"
        const val EXTRA_PART_COUNT = "part_count"
        const val EXTRA_SUBSCRIPTION_ID = "subscription_id"
        const val EXTRA_SEND_ATTEMPT_ID = "send_attempt_id"

        /** Set by the telephony stack on the sent/delivery intent; absent on builds that omit it. */
        private const val PLATFORM_SUBSCRIPTION_EXTRA = "subscription"

        private const val PREFS = "sms_status_callbacks"
        private const val BROADCAST_DEADLINE_MS = 8_000L

        /**
         * How long to wait for the mirror row before giving up on a delivery verdict.
         *
         * A delivery report names a provider row id; the mirror row for it is created by the
         * sender's own ingest milliseconds later. The retry is bounded because the verdict is
         * worth a couple of seconds, not because the wait is expected.
         */
        private const val EVIDENCE_WRITE_ATTEMPTS = 6
        private const val EVIDENCE_WRITE_RETRY_MS = 300L
        private const val TAG = "SMS_STATUS"
        private val LOCK = Any()

        /** Ledger writes must survive the receiver's 10s window; a dropped
         *  telemetry write is repaired by the next callback (PK REPLACE). */
        private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
