package com.autonomousone.messages.messaging

import com.autonomousone.messages.companion.CompanionState
import android.content.Context
import android.provider.Telephony
import com.autonomousone.messages.data.ProviderRead
import com.autonomousone.messages.gateway.GatewayPreferences
import com.autonomousone.messages.repository.ArchiveRepository
import com.autonomousone.messages.repository.SmsRepository
import com.autonomousone.messages.repository.WebVisibilityRepository
import com.autonomousone.messages.security.ThreadLocalOnlyPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/** Terminal outcome of one complete-history upload pass. Codes only, no content. */
enum class HistorySyncOutcome {
    /** Every local SMS page was processed and acknowledged. */
    COMPLETED,

    /** Stopped on a transient error; the durable cursor resumes next time. */
    RESUME_LATER,

    /** Consent/webhook configuration is missing - nothing was uploaded. */
    NOT_READY,

    /** The SMS provider could not be read; nothing advanced. */
    PROVIDER_UNAVAILABLE,

    /** The signed receiver rejected the batch (bad secret, cap, server error). */
    SERVER_REJECTED,
}

/** Monotonic progress snapshot for the settings UI. Counts only. */
data class HistorySyncProgress(
    val processed: Long = 0L,
    val total: Long = 0L,
    val stored: Long = 0L,
    val duplicates: Long = 0L,
    val skipped: Long = 0L,
    val invalid: Long = 0L,
    val batches: Long = 0L,
    val complete: Boolean = false,
) {
    /** Known total -> 0..100; unknown -> null (indeterminate UI). */
    val percent: Int? get() = HistorySyncProtocol.percentOrNull(processed, total)
}

/** Result of one pass. [progress] is always the last durable state. */
data class HistorySyncResult(
    val outcome: HistorySyncOutcome,
    val progress: HistorySyncProgress,
    val errorCode: String = "",
)

/**
 * v0.50 complete SMS history uploader (contract section B, Messages-app half).
 *
 * A FOREGROUND coroutine only: it runs from the settings screen while the user
 * is there, paginates the local SMS provider (inbound + outbound, ascending
 * `_ID`), filters LOCAL_ONLY / hidden-from-web / archived conversations, packs
 * <=100-message and <=200 KiB batches, signs each POST with the auto-provisioned
 * Gateway webhook secret (same HMAC contract as the live receiver) and posts to
 * the derived `…/history` URL.
 *
 * Durable resume: after every successful batch/page the highest processed SMS
 * `_ID` is persisted, so closing the screen (cancellation) or a network failure
 * resumes exactly there next time. There is NO worker, alarm or background poll;
 * bounded retry/backoff applies per batch inside this coroutine.
 *
 * Privacy: LOCAL_ONLY (OTP/bank) and hidden-from-web messages are filtered here
 * before batching; the server re-checks both. Nothing logs a body, a phone number
 * or the secret, and no content is persisted.
 */
object HistoryUploader {

    private sealed interface PostResult {
        data class Ok(val counts: HistorySyncProtocol.BatchCounts) : PostResult
        data class Transient(val code: String) : PostResult
        data class Permanent(val code: String) : PostResult
    }

    /** Runs one full (or resumed) pass. Never throws; every failure is a result code. */
    suspend fun run(
        context: Context,
        onProgress: suspend (HistorySyncProgress) -> Unit,
    ): HistorySyncResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (CompanionState.get(appContext).isCompanion) {
            return@withContext HistorySyncResult(
                outcome = HistorySyncOutcome.NOT_READY,
                progress = HistorySyncProgress(),
                errorCode = "LINKED_TABLET",
            )
        }
        val gateway = GatewayPreferences(appContext)
        val readiness = HistorySyncProtocol.uploadReadiness(
            hasConsent = gateway.hasGatewayConsent,
            webhookUrl = gateway.webhookUrl,
            webhookSecret = gateway.webhookSecret,
        )
        if (readiness != HistorySyncProtocol.Readiness.READY) {
            return@withContext HistorySyncResult(
                outcome = HistorySyncOutcome.NOT_READY,
                progress = HistorySyncProgress(),
                errorCode = readiness.name,
            )
        }
        val historyUrl = HistorySyncProtocol.historyUrl(gateway.webhookUrl)
            ?: return@withContext HistorySyncResult(
                outcome = HistorySyncOutcome.NOT_READY,
                progress = HistorySyncProgress(),
                errorCode = HistorySyncProtocol.Readiness.INVALID_URL.name,
            )
        val secret = gateway.webhookSecret
        val store = HistorySyncPreferences(appContext)
        var state = store.state()
        if (state.complete) {
            // A finished run is restarted from the head on explicit/manual request:
            // the server fingerprint dedupe turns the replay into duplicate counts.
            state = store.save(
                state.copy(
                    cursor = 0L, processed = 0L, stored = 0L, duplicates = 0L,
                    skipped = 0L, invalid = 0L, batches = 0L, complete = false,
                )
            )
        }

        val repository = SmsRepository(appContext)
        val archivedThreads = ArchiveRepository(appContext).getArchivedIds()
        val messaging = MessagingPreferences(appContext)
        // Snapshot the LOCAL_ONLY policy inputs once: one preference read instead
        // of one per historical message on a 300k-row scan.
        val localOnlySenders = messaging.localOnlySenders
        val syncAllowlist = messaging.syncAllowlistSenders
        val financialPolicy = messaging.financialNotificationPolicy
        val ambiguityMode = messaging.ambiguityMode
        val visibility = WebVisibilityRepository.get(appContext)
        val hiddenThreadCache = HashMap<Long, Boolean>()
        val seenFingerprints = HashSet<String>()
        val total = providerSmsCount(appContext)

        var progress = HistorySyncProgress(
            processed = state.processed,
            total = total,
            stored = state.stored,
            duplicates = state.duplicates,
            skipped = state.skipped,
            invalid = state.invalid,
            batches = state.batches,
        )
        onProgress(progress)

        var outcome = HistorySyncOutcome.RESUME_LATER
        var errorCode = ""
        while (true) {
            val pageResult = repository.readSmsStrict(
                selection = Telephony.Sms._ID + " > ?",
                selectionArgs = arrayOf(state.cursor.toString()),
                sortOrder = Telephony.Sms._ID + " ASC",
                limit = HistorySyncProtocol.PAGE_SIZE,
                offset = 0,
                // Do NOT trust the provider's `limit=` URI parameter: several
                // Telephony providers return the whole mailbox regardless. Bound
                // the page here so the cursor/progress advances every page.
                maxRows = HistorySyncProtocol.PAGE_SIZE,
            )
            val page = when (pageResult) {
                is ProviderRead.Success -> pageResult.value
                is ProviderRead.Failure -> {
                    errorCode = "provider_" + pageResult.reason.name.lowercase()
                    outcome = HistorySyncOutcome.PROVIDER_UNAVAILABLE
                    break
                }
            }
            if (page.isEmpty()) {
                state = store.save(state.copy(complete = true))
                outcome = HistorySyncOutcome.COMPLETED
                progress = progress.copy(complete = true)
                onProgress(progress)
                break
            }

            val wire = ArrayList<HistorySyncProtocol.WireMessage>(page.size)
            var skippedPage = 0L
            for (sms in page) {
                val direction = HistorySyncProtocol.directionForType(sms.type)
                val hiddenThread = hiddenThreadCache.getOrPut(sms.threadId) {
                    // The opaque conversation id hide needs a Room lookup; the
                    // repository takes a prefs fast path when nothing is hidden.
                    runCatching { visibility.isHiddenThread(sms.threadId) }.getOrDefault(false)
                }
                val localOnly = ThreadLocalOnlyPolicy.isLocalOnly(
                    sender = sms.sender,
                    body = sms.message,
                    localOnlySenders = localOnlySenders,
                    syncAllowlistSenders = syncAllowlist,
                    financialPolicy = financialPolicy,
                    ambiguityMode = ambiguityMode,
                )
                val skip = HistorySyncProtocol.skipReason(
                    sender = sms.sender,
                    body = sms.message,
                    direction = direction,
                    archived = sms.threadId in archivedThreads,
                    hiddenFromWeb = hiddenThread || messaging.isHiddenFromWebAddress(sms.sender),
                    localOnly = localOnly,
                )
                if (skip != null) {
                    skippedPage++
                    continue
                }
                // direction is non-null here (skipReason returned null).
                val inboundDirection = direction ?: continue
                val fingerprint = HistorySyncProtocol.fingerprintHex(
                    sender = sms.sender,
                    direction = inboundDirection,
                    timestampMillis = sms.date,
                    body = sms.message,
                )
                if (!seenFingerprints.add(fingerprint)) {
                    skippedPage++
                    continue
                }
                wire.add(
                    HistorySyncProtocol.WireMessage(
                        sender = sms.sender,
                        direction = inboundDirection,
                        message = sms.message,
                        timestamp = sms.date,
                        threadId = sms.threadId,
                    )
                )
            }

            var batchesCompleted = true
            for (batch in HistorySyncProtocol.batch(wire)) {
                val payload = HistorySyncProtocol.buildPayload(batch)
                when (val result = postWithRetry(historyUrl, secret, payload)) {
                    is PostResult.Ok -> {
                        state = store.save(
                            state.copy(
                                stored = state.stored + result.counts.stored,
                                duplicates = state.duplicates + result.counts.duplicates,
                                invalid = state.invalid + result.counts.invalid,
                                skipped = state.skipped +
                                    result.counts.skippedLocalOnly + result.counts.hiddenIgnored,
                                batches = state.batches + 1,
                            )
                        )
                        progress = progress.copy(
                            stored = state.stored,
                            duplicates = state.duplicates,
                            skipped = state.skipped,
                            invalid = state.invalid,
                            batches = state.batches,
                        )
                        onProgress(progress)
                    }
                    is PostResult.Permanent -> {
                        errorCode = result.code
                        outcome = HistorySyncOutcome.SERVER_REJECTED
                        batchesCompleted = false
                        break
                    }
                    is PostResult.Transient -> {
                        errorCode = result.code
                        outcome = HistorySyncOutcome.RESUME_LATER
                        batchesCompleted = false
                        break
                    }
                }
            }
            if (!batchesCompleted) break

            // Only after every batch of the page committed do we advance the
            // durable cursor; a crash before this re-reads the page, and the
            // server dedupe makes the overlap harmless.
            state = store.save(
                state.copy(
                    cursor = page.last().id,
                    processed = state.processed + page.size,
                    skipped = state.skipped + skippedPage,
                )
            )
            progress = progress.copy(
                processed = state.processed,
                skipped = state.skipped,
            )
            onProgress(progress)
        }
        HistorySyncResult(outcome = outcome, progress = progress, errorCode = errorCode)
    }

    private suspend fun postWithRetry(
        historyUrl: String,
        secret: String,
        payload: String,
    ): PostResult {
        var attempt = 0
        var lastCode = "network"
        while (attempt < HistorySyncProtocol.MAX_RETRIES) {
            when (val result = postOnce(historyUrl, secret, payload)) {
                is PostResult.Ok -> return result
                is PostResult.Permanent -> return result
                is PostResult.Transient -> {
                    lastCode = result.code
                    attempt++
                    if (attempt >= HistorySyncProtocol.MAX_RETRIES) break
                    delay(HistorySyncProtocol.RETRY_BASE_DELAY_MS * attempt)
                }
            }
        }
        return PostResult.Transient(lastCode)
    }

    private fun postOnce(
        historyUrl: String,
        secret: String,
        payload: String,
    ): PostResult = try {
        val timestamp = System.currentTimeMillis().toString()
        val signature = HistorySyncProtocol.hmacSha256Hex(secret, timestamp + "." + payload)
        val connection = (URL(historyUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 30_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("User-Agent", "Android-SMS-Gateway/" + com.autonomousone.messages.BuildConfig.APP_VERSION)
            setRequestProperty("X-Timestamp", timestamp)
            setRequestProperty("X-Signature", signature)
        }
        connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
        val status = connection.responseCode
        val body = if (status in 200..299) {
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } else {
            ""
        }
        connection.disconnect()
        when {
            status !in 200..299 -> {
                if (status == 429 || status >= 500) {
                    PostResult.Transient("http_" + status)
                } else {
                    PostResult.Permanent("http_" + status)
                }
            }
            else -> HistorySyncProtocol.parseCounts(body)
                ?.let { PostResult.Ok(it) }
                ?: PostResult.Transient("invalid_response")
        }
    } catch (e: Exception) {
        // Class-only: an exception message could echo the URL; nothing else is logged.
        PostResult.Transient("network_" + e.javaClass.simpleName.lowercase())
    }

    /**
     * Provider row count for the progress denominator. Best effort: 0 makes the
     * UI indeterminate instead of lying.
     */
    private fun providerSmsCount(context: Context): Long = try {
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms._ID),
            null,
            null,
            null,
        )?.use { it.count.toLong() } ?: 0L
    } catch (e: Exception) {
        0L
    }
}
