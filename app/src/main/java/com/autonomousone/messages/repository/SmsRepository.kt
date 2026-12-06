package com.autonomousone.messages.repository

import android.content.ContentValues
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.provider.Telephony
import android.util.Log
import com.autonomousone.messages.data.LocalProviderWrites
import com.autonomousone.messages.data.MessageEntity
import com.autonomousone.messages.data.TrashedThreadEntity
import com.autonomousone.messages.model.Sms
import com.autonomousone.messages.data.ProviderExistence
import com.autonomousone.messages.data.ProviderRead
import com.autonomousone.messages.data.map
import com.autonomousone.messages.data.mmsSecondaryFailure
import com.autonomousone.messages.repository.ContactRepository

/**
 * Progress emitted while a bulk SMS/MMS read is in flight.
 *
 * @param phase one of "sms", "mms" or "contacts" so the UI can show a friendly label.
 * @param loaded how many rows have been read so far.
 * @param total  total rows the provider reported for this phase (0 when unknown).
 */
data class LoadProgress(
    val phase: String,
    val loaded: Int,
    val total: Int
)

/** Receives [LoadProgress] updates while the repository iterates a content cursor. */
fun interface ProgressListener {
    fun onProgress(progress: LoadProgress)
}

class SmsRepository(
    private val context: Context
) {

    private companion object {
        /**
         * Rows scanned by [newestMessagePerThread]. The reconcile only needs to
         * see recent traffic — a thread whose newest message is older than this
         * window is not the stale-snippet case.
         */
        const val MAX_RECONCILE_SCAN = 600
    }

    /** Fast path: one row per SMS/MMS thread instead of materializing every message. */
    fun getConversationsFast(
        progress: ProgressListener? = null,
        onPartial: ((List<Sms>) -> Unit)? = null
    ): List<Sms> {
        val result = mutableListOf<Sms>()
        try {
            val canonicalAddresses = loadCanonicalAddresses()
            var providerResponded = false
            val projection = arrayOf(
                Telephony.Threads._ID,
                Telephony.Threads.DATE,
                Telephony.Threads.RECIPIENT_IDS,
                Telephony.Threads.SNIPPET,
                Telephony.Threads.READ
            )
            context.contentResolver.query(
                Telephony.Threads.CONTENT_URI,
                projection,
                null,
                null,
                "${Telephony.Threads.DATE} DESC"
            )?.use { cursor ->
                providerResponded = true
                val idIndex = cursor.getColumnIndexOrThrow(Telephony.Threads._ID)
                val dateIndex = cursor.getColumnIndexOrThrow(Telephony.Threads.DATE)
                val recipientsIndex = cursor.getColumnIndexOrThrow(Telephony.Threads.RECIPIENT_IDS)
                val snippetIndex = cursor.getColumnIndexOrThrow(Telephony.Threads.SNIPPET)
                val readIndex = cursor.getColumnIndexOrThrow(Telephony.Threads.READ)
                val total = cursor.count
                var loaded = 0
                while (cursor.moveToNext()) {
                    loaded++
                    val threadId = cursor.getLong(idIndex)
                    val recipients = cursor.getString(recipientsIndex).orEmpty()
                        .split(' ')
                        .mapNotNull { it.toLongOrNull()?.let(canonicalAddresses::get) }
                        .filter { it.isNotBlank() }
                    val sender = recipients.joinToString(", ").ifBlank {
                        resolveSmsAddressForThread(threadId)
                    }
                    result += Sms(
                        id = threadId,
                        threadId = threadId,
                        sender = sender.ifBlank { "Unknown" },
                        message = cursor.getString(snippetIndex).orEmpty(),
                        date = cursor.getLong(dateIndex),
                        unread = cursor.getInt(readIndex) == 0,
                        type = 1
                    )
                    if (loaded == total || loaded % 25 == 0) {
                        progress?.onProgress(LoadProgress("threads", loaded, total))
                        onPartial?.invoke(result.toList())
                    }
                }
                if (total == 0) progress?.onProgress(LoadProgress("threads", 0, 0))
            }
            if (!providerResponded) return getConversations(progress, onPartial)
            return result
        } catch (error: Exception) {
            Log.w("SMS_DEBUG", "Thread provider unavailable; using compatibility scan", error)
            return getConversations(progress, onPartial)
        }
    }

    private fun loadCanonicalAddresses(): Map<Long, String> {
        // Cached process-wide: this table changes only when a NEW recipient is
        // seen for the first time, but the query used to run on EVERY list
        // refresh (i.e. on every incoming SMS) and dominated the refresh cost.
        AddressCache.canonical?.let { return it }
        val result = mutableMapOf<Long, String>()
        try {
            context.contentResolver.query(
                Uri.parse("content://mms-sms/canonical-addresses"),
                arrayOf("_id", "address"),
                null,
                null,
                null
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow("_id")
                val addressIndex = cursor.getColumnIndexOrThrow("address")
                while (cursor.moveToNext()) {
                    result[cursor.getLong(idIndex)] = cursor.getString(addressIndex).orEmpty()
                }
            }
        } catch (error: Exception) {
            Log.w("SMS_DEBUG", "Canonical addresses unavailable", error)
        }
        AddressCache.canonical = result
        return result
    }

    private fun resolveSmsAddressForThread(threadId: Long): String {
        // Per-thread address is stable for the life of the thread; without this
        // cache a list refresh fired one extra query PER thread with blank
        // recipient ids, which is what made refreshes feel like "hangs".
        AddressCache.perThread[threadId]?.let { return it }
        val resolved = try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS),
                "${Telephony.Sms.THREAD_ID} = ?",
                arrayOf(threadId.toString()),
                "${Telephony.Sms.DATE} DESC LIMIT 1"
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else ""
            }.orEmpty()
        } catch (error: Exception) {
            ""
        }
        if (resolved.isNotBlank()) AddressCache.perThread[threadId] = resolved
        return resolved
    }

    /**
     * Process-wide address caches for the conversation-list fast path.
     * Cleared by [invalidateAddressCaches] when the provider gains rows that
     * could introduce a brand-new recipient.
     */
    private object AddressCache {
        @Volatile
        var canonical: Map<Long, String>? = null
        val perThread = java.util.concurrent.ConcurrentHashMap<Long, String>()
    }

    /**
     * Drops the address caches. Call when a message from a NEW recipient may
     * have landed (incoming SMS / first send to a number), so the next list
     * refresh re-resolves names instead of showing "Unknown".
     */
    fun invalidateAddressCaches() {
        AddressCache.canonical = null
        AddressCache.perThread.clear()
    }

    /**
     * Newest SMS row per thread id, in ONE provider query.
     *
     * The Home list is built from `Telephony.Threads`, whose SNIPPET/DATE the
     * platform maintains. When an outgoing row lands without a THREAD_ID (or the
     * provider associates it late) that thread row keeps its OLD snippet and
     * sort position, so the list disagrees with the conversation screen. This
     * gives the list the newest message it can reconcile against.
     *
     * Cost: a single DATE-DESC scan taking the first row seen per thread — no
     * per-thread query, so it stays cheap on large inboxes.
     */
    fun newestMessagePerThread(threadIds: List<Long>): Map<Long, Sms> {
        if (threadIds.isEmpty()) return emptyMap()
        val wanted = threadIds.toHashSet()
        val newest = HashMap<Long, Sms>(threadIds.size)
        try {
            val projection = arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.THREAD_ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
                Telephony.Sms.DATE_SENT,
                Telephony.Sms.READ,
                Telephony.Sms.TYPE,
                Telephony.Sms.STATUS
            )
            // Bounded window: the newest MAX_SCAN rows are more than enough to
            // catch a thread row that lags behind its own latest message, and it
            // keeps this off the critical path on very large inboxes.
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI.buildUpon()
                    .appendQueryParameter("limit", "0,$MAX_RECONCILE_SCAN")
                    .build(),
                projection,
                null,
                null,
                "${Telephony.Sms.DATE} DESC"
            )?.use { cursor ->
                val threadIdx = cursor.getColumnIndexOrThrow(Telephony.Sms.THREAD_ID)
                while (cursor.moveToNext()) {
                    val tid = cursor.getLong(threadIdx)
                    if (tid !in wanted || newest.containsKey(tid)) continue
                    newest[tid] = smsFromCursor(cursor)
                    // Every wanted thread resolved → stop early.
                    if (newest.size == wanted.size) break
                }
            }
        } catch (e: Exception) {
            Log.w("SMS_DEBUG", "newestMessagePerThread failed", e)
        }
        return newest
    }

    fun getAllSms(): List<Sms> {
        return getSmsWithFilters()
    }

    /**
     * Raw paged SMS query used by [ThreadPager]: supports LIMIT/OFFSET so a
     * conversation can be windowed instead of fully loaded.
     */
    fun querySmsRaw(
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String,
        limit: Int = Int.MAX_VALUE,
        offset: Int = 0
    ): List<Sms> {
        val out = mutableListOf<Sms>()
        try {
            val projection = arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.THREAD_ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
                Telephony.Sms.DATE_SENT,
                Telephony.Sms.READ,
                Telephony.Sms.TYPE,
                Telephony.Sms.STATUS
            )
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI.buildUpon()
                    .appendQueryParameter("limit", "$offset,$limit")
                    .build(),
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    out += smsFromCursor(cursor)
                }
            }
        } catch (e: Exception) {
            Log.e("SMS_DEBUG", "querySmsRaw failed", e)
        }
        return out
    }

    // ── STRICT sync-critical reads ─────────────────────────────────────────
    //
    // Destructive reconciliation (absence proof / delete) MUST use these.
    // The forgiving querySmsRaw/queryMmsRaw above stay for non-destructive UI
    // reads: they turn every failure into an empty list, which is exactly the
    // "provider error looks like a deleted row" bug.

    private fun classifyFailure(e: Exception): ProviderRead.Failure = when (e) {
        is android.os.DeadObjectException -> ProviderRead.Failure(ProviderRead.Reason.BINDER, e)
        is android.os.RemoteException -> ProviderRead.Failure(ProviderRead.Reason.BINDER, e)
        is SecurityException -> ProviderRead.Failure(ProviderRead.Reason.SECURITY, e)
        is java.io.FileNotFoundException ->
            ProviderRead.Failure(ProviderRead.Reason.PROVIDER_UNAVAILABLE, e)
        is IllegalStateException -> ProviderRead.Failure(ProviderRead.Reason.PROVIDER_UNAVAILABLE, e)
        else -> ProviderRead.Failure(ProviderRead.Reason.UNEXPECTED, e)
    }

    /**
     * Strict paged SMS read.
     * Success(list) -> the provider ANSWERED (an empty list is real absence).
     * Failure       -> UNKNOWN; the caller must never treat it as absence.
     */
    fun readSmsStrict(
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String,
        limit: Int = Int.MAX_VALUE,
        offset: Int = 0,
        /**
         * Hard client-side row cap. Some Telephony providers ignore the `limit=`
         * URI parameter and return the entire mailbox; a history page must never
         * map 400k rows into memory or wait for the whole mailbox before advancing
         * its durable cursor. The cursor is closed as soon as [maxRows] rows were
         * read, so each call remains a bounded page even on those providers.
         */
        maxRows: Int = Int.MAX_VALUE
    ): ProviderRead<List<Sms>> = try {
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.THREAD_ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.DATE_SENT,
            Telephony.Sms.READ,
            Telephony.Sms.TYPE,
            Telephony.Sms.STATUS
        )
        val cursor = context.contentResolver.query(
            Telephony.Sms.CONTENT_URI.buildUpon()
                .appendQueryParameter("limit", offset.toString() + "," + limit)
                .build(),
            projection,
            selection,
            selectionArgs,
            sortOrder
        ) ?: return ProviderRead.Failure(ProviderRead.Reason.QUERY_RETURNED_NULL)
        cursor.use {
            val out = mutableListOf<Sms>()
            while (it.moveToNext() && out.size < maxRows) out += smsFromCursor(it)
            ProviderRead.Success(out)
        }
    } catch (e: Exception) {
        Log.e("SMS_DEBUG", "readSmsStrict failed", e)
        classifyFailure(e)
    }

    /**
     * Exact SMS row read for a destructive decision.
     * Success(null) is a PROOF OF ABSENCE; Failure is UNKNOWN.
     */
    fun readSmsExactStrict(id: Long): ProviderRead<Sms?> = readSmsStrict(
        selection = Telephony.Sms._ID + " = ?",
        selectionArgs = arrayOf(id.toString()),
        sortOrder = Telephony.Sms.DATE + " DESC",
        limit = 1
    ).map { it.firstOrNull() }

    /** Strict bounded thread read for SMS. */
    fun querySmsThreadStrict(threadId: Long, limit: Int): ProviderRead<List<Sms>> = readSmsStrict(
        selection = Telephony.Sms.THREAD_ID + " = ?",
        selectionArgs = arrayOf(threadId.toString()),
        sortOrder = Telephony.Sms.DATE + " DESC, " + Telephony.Sms._ID + " DESC",
        limit = limit
    )

    // ── strict MMS reads ───────────────────────────────────────────────────

    internal data class MmsRow(
        val id: Long,
        val threadId: Long,
        val date: Long,
        val box: Int,
        val read: Int,
        val subject: String?
    )

    /** Forgiving MMS read: unchanged behaviour for UI paths. */
    fun queryMmsRaw(
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String,
        limit: Int = Int.MAX_VALUE,
        offset: Int = 0
    ): List<Sms> = when (val read = readMmsRowsStrict(selection, selectionArgs, sortOrder, limit, offset)) {
        is ProviderRead.Success -> mmsRowsToSms(read.value)
        is ProviderRead.Failure -> {
            Log.e("SMS_DEBUG", "queryMmsRaw failed: " + read.reason, read.cause)
            emptyList()
        }
    }

    /**
     * Strict paged MMS read (see [readSmsStrict] for the contract).
     *
     * STRICT applies to the secondary tables too. This used to route through the
     * forgiving `mmsRowsToSms`, so a failed Addr/Part lookup silently produced a
     * row whose body was the literal "[MMS]" and whose sender was "Unknown" —
     * and the sync layer then wrote that placeholder OVER the good Room row.
     * Authoritative callers now get a Failure instead, which keeps Room intact
     * and schedules a retry.
     *
     * Rendering-only callers keep the forgiving [queryMmsRaw].
     */
    fun readMmsStrict(
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String,
        limit: Int = Int.MAX_VALUE,
        offset: Int = 0
    ): ProviderRead<List<Sms>> =
        when (val rows = readMmsRowsStrict(selection, selectionArgs, sortOrder, limit, offset)) {
            is ProviderRead.Failure -> rows
            is ProviderRead.Success -> {
                val ids = rows.value.map { it.id }
                mmsRowsToSmsStrict(
                    rows.value,
                    loadMmsAddressesStrict(ids),
                    loadMmsBodiesStrict(ids)
                )
            }
        }

    /**
     * Is this MMS row really there? ONE provider query, no secondary tables.
     *
     * Deliberately does NOT touch Addr/Part: a body or address lookup failure
     * says nothing about whether the message exists, and must never be mistaken
     * for absence.
     */
    fun readMmsExistenceStrict(id: Long): ProviderRead<ProviderExistence> =
        when (val rows = readMmsRowsStrict(
            selection = Telephony.Mms._ID + " = ?",
            selectionArgs = arrayOf(id.toString()),
            sortOrder = Telephony.Mms.DATE + " DESC",
            limit = 1,
            offset = 0
        )) {
            is ProviderRead.Failure -> rows
            is ProviderRead.Success ->
                ProviderRead.Success(
                    if (rows.value.isEmpty()) ProviderExistence.Absent else ProviderExistence.Exists
                )
        }

    /**
     * The full MMS row for an AUTHORITATIVE Room write.
     *
     * Success(row) -> base row plus a successfully read address and body.
     * Success(null) -> the base read proved the row is gone.
     * Failure      -> the base row OR a secondary table failed. The caller must
     *                 keep the existing Room row and retry; it must never write
     *                 a placeholder.
     */
    fun readMmsMaterializedStrict(id: Long): ProviderRead<Sms?> = readMmsStrict(
        selection = Telephony.Mms._ID + " = ?",
        selectionArgs = arrayOf(id.toString()),
        sortOrder = Telephony.Mms.DATE + " DESC",
        limit = 1
    ).map { it.firstOrNull() }

    /** Exact MMS row read for a destructive decision (see [readMmsMaterializedStrict]). */
    fun readMmsExactStrict(id: Long): ProviderRead<Sms?> = readMmsMaterializedStrict(id)

    /** Strict bounded thread read for MMS. */
    fun queryMmsThreadStrict(threadId: Long, limit: Int): ProviderRead<List<Sms>> = readMmsStrict(
        selection = Telephony.Mms.THREAD_ID + " = ?",
        selectionArgs = arrayOf(threadId.toString()),
        sortOrder = Telephony.Mms.DATE + " DESC, " + Telephony.Mms._ID + " DESC",
        limit = limit
    )

    private fun readMmsRowsStrict(
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String,
        limit: Int,
        offset: Int
    ): ProviderRead<List<MmsRow>> = try {
        val projection = arrayOf(
            Telephony.Mms._ID,
            Telephony.Mms.THREAD_ID,
            Telephony.Mms.DATE,
            Telephony.Mms.MESSAGE_BOX,
            Telephony.Mms.READ,
            Telephony.Mms.SUBJECT
        )
        val rows = mutableListOf<MmsRow>()
        val cursor = context.contentResolver.query(
            Uri.parse("content://mms").buildUpon()
                .appendQueryParameter("limit", offset.toString() + "," + limit)
                .build(),
            projection,
            selection,
            selectionArgs,
            sortOrder
        ) ?: return ProviderRead.Failure(ProviderRead.Reason.QUERY_RETURNED_NULL)
        cursor.use {
            val idI = it.getColumnIndexOrThrow(Telephony.Mms._ID)
            val thI = it.getColumnIndexOrThrow(Telephony.Mms.THREAD_ID)
            val dtI = it.getColumnIndexOrThrow(Telephony.Mms.DATE)
            val bxI = it.getColumnIndexOrThrow(Telephony.Mms.MESSAGE_BOX)
            val rdI = it.getColumnIndexOrThrow(Telephony.Mms.READ)
            val sbI = it.getColumnIndexOrThrow(Telephony.Mms.SUBJECT)
            while (it.moveToNext()) {
                rows += MmsRow(
                    it.getLong(idI), it.getLong(thI), it.getLong(dtI) * 1000L,
                    it.getInt(bxI), it.getInt(rdI), it.getString(sbI)
                )
            }
        }
        ProviderRead.Success(rows)
    } catch (e: Exception) {
        Log.e("SMS_DEBUG", "readMmsRowsStrict failed", e)
        classifyFailure(e)
    }

    /** The forgiving MMS -> UI mapping, used only by the rendering path. */
    private fun mmsRowsToSms(rows: List<MmsRow>): List<Sms> {
        if (rows.isEmpty()) return emptyList()
        val addressMap = loadMmsAddresses(rows.map { it.id })
        val bodyMap = loadMmsBodies(rows.map { it.id })
        return rows.map { mmsRowToSms(it, addressMap, bodyMap) }
    }

    /**
     * Strict MMS materialization: BOTH secondary reads must have succeeded.
     *
     * This is the whole point of the existence/materialization split. It used to
     * be impossible to distinguish "the provider answered and this message has
     * no text body" (where "[MMS]" is a legitimate rendering choice) from "the
     * Part table could not be read" (where "[MMS]" is a lie that then OVERWRITES
     * the good body already in Room).
     *
     * Pure and Android-free: the caller passes the already-completed secondary
     * results, so the invariant is unit-testable without a device.
     */
    internal fun mmsRowsToSmsStrict(
        rows: List<MmsRow>,
        addressResult: ProviderRead<Map<Long, String>>,
        bodyResult: ProviderRead<Map<Long, String>>
    ): ProviderRead<List<Sms>> {
        // A failure in EITHER secondary table wins over everything else: the
        // caller must keep the existing Room row rather than write a placeholder.
        val failure = mmsSecondaryFailure(addressResult, bodyResult)
        if (failure != null) return failure
        if (rows.isEmpty()) return ProviderRead.Success(emptyList())
        // Both succeeded (mmsSecondaryFailure returns null only in that case).
        val addresses = (addressResult as ProviderRead.Success).value
        val bodies = (bodyResult as ProviderRead.Success).value
        // A successful EMPTY map is real data: no address/body to show, and the
        // mapping below is then allowed to fall back to its placeholders.
        return ProviderRead.Success(rows.map { mmsRowToSms(it, addresses, bodies) })
    }

    /**
     * ONE MMS row -> UI row mapping, shared by every reader.
     *
     * Reached only when the caller either succeeded at BOTH secondary reads
     * (authoritative) or explicitly chose the forgiving path (rendering).
     */
    private fun mmsRowToSms(
        r: MmsRow,
        addressMap: Map<Long, String>,
        bodyMap: Map<Long, String>
    ): Sms = Sms(
        id = -r.id,
        threadId = r.threadId,
        sender = (addressMap[r.id] ?: "").let {
            if (it.isBlank() || it.equals("insert-address-token", true)) "" else it
        }.ifBlank { phoneFallbackForThread(r.threadId) },
        message = bodyMap[r.id] ?: r.subject?.takeIf { s -> s.isNotBlank() } ?: "[MMS]",
        date = r.date,
        unread = r.read == 0,
        type = if (r.box == Telephony.Mms.MESSAGE_BOX_INBOX) 1 else 2
    )

    private fun phoneFallbackForThread(threadId: Long): String =
        resolveSmsAddressForThread(threadId).ifBlank { "Unknown" }

    private fun smsFromCursor(cursor: android.database.Cursor): Sms =
        Sms(
            id = cursor.getLong(cursor.getColumnIndexOrThrow(Telephony.Sms._ID)),
            threadId = cursor.getLong(cursor.getColumnIndexOrThrow(Telephony.Sms.THREAD_ID)),
            sender = cursor.getString(cursor.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)) ?: "Unknown",
            message = cursor.getString(cursor.getColumnIndexOrThrow(Telephony.Sms.BODY)) ?: "",
            date = cursor.getLong(cursor.getColumnIndexOrThrow(Telephony.Sms.DATE)),
            unread = cursor.getInt(cursor.getColumnIndexOrThrow(Telephony.Sms.READ)) == 0,
            type = cursor.getInt(cursor.getColumnIndexOrThrow(Telephony.Sms.TYPE)),
            status = cursor.getInt(cursor.getColumnIndexOrThrow(Telephony.Sms.STATUS)),
            dateSent = cursor.getLong(cursor.getColumnIndexOrThrow(Telephony.Sms.DATE_SENT))
        )

    fun getSmsWithFilters(
        limit: Int? = null,
        offset: Int? = null,
        type: String? = null,
        phone: String? = null,
        fromDate: Long? = null,
        toDate: Long? = null
    ): List<Sms> {
        val smsList = mutableListOf<Sms>()

        try {
            val projection = arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.THREAD_ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
                Telephony.Sms.DATE_SENT,
                Telephony.Sms.READ,
                Telephony.Sms.TYPE,
                Telephony.Sms.STATUS
            )

            val selectionParts = mutableListOf<String>()
            val selectionArgs = mutableListOf<String>()

            if (type != null) {
                when (type.lowercase()) {
                    "received" -> {
                        selectionParts.add("${Telephony.Sms.TYPE} = ?")
                        selectionArgs.add("1")
                    }
                    "sent" -> {
                        selectionParts.add("${Telephony.Sms.TYPE} = ?")
                        selectionArgs.add("2")
                    }
                }
            }

            if (phone != null && phone.isNotBlank()) {
                selectionParts.add("${Telephony.Sms.ADDRESS} LIKE ?")
                selectionArgs.add("%$phone%")
            }

            if (fromDate != null) {
                selectionParts.add("${Telephony.Sms.DATE} >= ?")
                selectionArgs.add(fromDate.toString())
            }

            if (toDate != null) {
                selectionParts.add("${Telephony.Sms.DATE} <= ?")
                selectionArgs.add(toDate.toString())
            }

            val selection = if (selectionParts.isNotEmpty()) {
                selectionParts.joinToString(" AND ")
            } else null

            val selectionArgsArray = if (selectionArgs.isNotEmpty()) {
                selectionArgs.toTypedArray()
            } else null

            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                selection,
                selectionArgsArray,
                "${Telephony.Sms.DATE} DESC"
            )?.use { cursor ->

                val idIndex = cursor.getColumnIndexOrThrow(Telephony.Sms._ID)
                val threadIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.THREAD_ID)
                val addressIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                val bodyIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.BODY)
                val dateIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.DATE)
                val dateSentIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.DATE_SENT)
                val readIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.READ)
                val typeIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.TYPE)
                val statusIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.STATUS)

                var count = 0
                val skipCount = offset ?: 0
                val takeCount = limit

                while (cursor.moveToNext()) {
                    if (count < skipCount) {
                        count++
                        continue
                    }

                    if (takeCount != null && count >= skipCount + takeCount) {
                        break
                    }

                    smsList.add(
                        Sms(
                            id = cursor.getLong(idIndex),
                            threadId = cursor.getLong(threadIndex),
                            sender = cursor.getString(addressIndex) ?: "Unknown",
                            message = cursor.getString(bodyIndex) ?: "",
                            date = cursor.getLong(dateIndex),
                            unread = cursor.getInt(readIndex) == 0,
                            type = cursor.getInt(typeIndex),
                            status = cursor.getInt(statusIndex),
                            dateSent = cursor.getLong(dateSentIndex)
                        )
                    )
                    count++
                }
            }

            Log.d("SMS_DEBUG", "SMS Read with filters = ${smsList.size}")

        } catch (e: Exception) {
            Log.e("SMS_DEBUG", "Error reading SMS with filters", e)
        }

        return smsList
    }

    /**
     * Deletes SMS messages sent/received BEFORE (true) or AFTER (false) [cutoffMillis].
     * Requires default-SMS-app status. Returns the number of deleted rows.
     */
    fun deleteSmsByRange(cutoffMillis: Long, before: Boolean): Int {
        return try {
            val selection =
                if (before) "${Telephony.Sms.DATE} <= ?" else "${Telephony.Sms.DATE} >= ?"
            context.contentResolver.delete(
                Telephony.Sms.CONTENT_URI,
                selection,
                arrayOf(cutoffMillis.toString())
            )
        } catch (e: Exception) {
            Log.e("SMS_DEBUG", "deleteSmsByRange failed", e)
            -1
        }
    }

    /**
     * MMS counterpart of [deleteSmsByRange]. Note: Telephony.Mms.DATE is in SECONDS.
     */
    fun deleteMmsByRange(cutoffMillis: Long, before: Boolean): Int {
        return try {
            val cutoffSeconds = cutoffMillis / 1000L
            val selection =
                if (before) "${Telephony.Mms.DATE} <= ?" else "${Telephony.Mms.DATE} >= ?"
            context.contentResolver.delete(
                Uri.parse("content://mms"),
                selection,
                arrayOf(cutoffSeconds.toString())
            )
        } catch (e: Exception) {
            Log.e("SMS_DEBUG", "deleteMmsByRange failed", e)
            -1
        }
    }

    /**
     * Group conversations by normalized phone address to eliminate duplicates.
     * Merges SMS + MMS so MMS-only threads appear and the latest message per
     * conversation (whether SMS or MMS) is shown.
     */
    fun getConversations(
        progress: ProgressListener? = null,
        onPartial: ((List<Sms>) -> Unit)? = null
    ): List<Sms> {
        val conversationMap = mutableMapOf<String, Sms>()

        try {
            scanSmsConversations(conversationMap, progress, onPartial)
            // Bounded MMS merge: only the NEWEST rows matter for a conversation
            // list (one snippet per thread), and this fallback runs when the
            // Threads provider is dead — an unbounded queryMms here used to
            // full-scan every MMS row plus addr/part joins per Home refresh.
            // The primary path is the Room shadow (isShadowReady) anyway.
            for (sms in queryMmsRaw(null, null, "${Telephony.Mms.DATE} DESC", limit = 500)) {
                val norm = ContactRepository.normalizePhone(sms.sender)
                val key = if (sms.threadId > 0) "thread:${sms.threadId}"
                else if (norm.isNotBlank()) "address:$norm" else "address:${sms.sender}"
                val existing = conversationMap[key]
                if (existing == null || sms.date > existing.date) {
                    conversationMap[key] = sms
                }
            }
            onPartial?.invoke(conversationMap.values.sortedByDescending { it.date })

            Log.d("SMS_DEBUG", "Total Conversations = ${conversationMap.size}")

        } catch (e: Exception) {
            Log.e("SMS_DEBUG", "Error reading conversations", e)
        }

        return conversationMap.values.sortedByDescending { it.date }
    }

    private fun scanSmsConversations(
        conversationMap: MutableMap<String, Sms>,
        progress: ProgressListener?,
        onPartial: ((List<Sms>) -> Unit)?
    ) {
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.THREAD_ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.READ,
            Telephony.Sms.TYPE
        )
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            projection,
            null,
            null,
            "${Telephony.Sms.DATE} DESC"
        )?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(Telephony.Sms._ID)
            val threadIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.THREAD_ID)
            val addressIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
            val bodyIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.BODY)
            val dateIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.DATE)
            val readIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.READ)
            val typeIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.TYPE)
            val total = cursor.count
            var loaded = 0
            while (cursor.moveToNext()) {
                loaded++
                val sms = Sms(
                    id = cursor.getLong(idIndex),
                    threadId = cursor.getLong(threadIndex),
                    sender = cursor.getString(addressIndex) ?: "Unknown",
                    message = cursor.getString(bodyIndex).orEmpty(),
                    date = cursor.getLong(dateIndex),
                    unread = cursor.getInt(readIndex) == 0,
                    type = cursor.getInt(typeIndex)
                )
                val normalized = ContactRepository.normalizePhone(sms.sender)
                val key = if (sms.threadId > 0) "thread:${sms.threadId}" else "address:$normalized"
                if (!conversationMap.containsKey(key)) conversationMap[key] = sms

                val shouldEmit = loaded == 250 || loaded == total || loaded % 20_000 == 0
                if (shouldEmit) {
                    progress?.onProgress(LoadProgress("sms", loaded, total))
                    onPartial?.invoke(conversationMap.values.sortedByDescending { it.date })
                }
            }
            if (total == 0) progress?.onProgress(LoadProgress("sms", 0, 0))
        }
    }

    fun getMessagesByThread(threadId: Long, progress: ProgressListener? = null): List<Sms> {
        if (threadId <= 0) return emptyList()
        val sms = querySms(
            selection = "${Telephony.Sms.THREAD_ID} = ?",
            selectionArgs = arrayOf(threadId.toString()),
            sortOrder = "${Telephony.Sms.DATE} ASC",
            progress = progress
        )
        // Merge MMS rows belonging to the same thread (provider-filtered).
        val mms = queryMms(
            selection = "${Telephony.Mms.THREAD_ID} = ?",
            selectionArgs = arrayOf(threadId.toString()),
            sortOrder = "${Telephony.Mms.DATE} ASC",
            progress = progress
        )
        return (sms + mms).sortedBy { it.date }
    }

    fun getMessagesByPhone(phone: String, progress: ProgressListener? = null, threadIdHint: Long = 0L): List<Sms> {
        if (phone.isBlank()) return emptyList()
        val normalized = ContactRepository.normalizePhone(phone)
        val lastDigits = if (normalized.length >= 7) normalized.takeLast(7) else normalized

        val sms = querySms(
            selection = "(${Telephony.Sms.ADDRESS} LIKE ? OR ${Telephony.Sms.ADDRESS} = ?)",
            selectionArgs = arrayOf("%$lastDigits%", phone),
            sortOrder = "${Telephony.Sms.DATE} ASC",
            progress = progress
        )
        // MMS for this contact, filtered AT THE PROVIDER: resolve the thread
        // ids from the SMS rows we just read (same conversation), then query
        // Mms by THREAD_ID IN (…). The old fallback scanned EVERY Mms row and
        // filtered in memory — the unbounded MMS scan this path must avoid.
        val mmsThreadIds = (sms.map { it.threadId } + if (threadIdHint > 0) listOf(threadIdHint) else emptyList())
            .filter { it > 0L }.distinct()
        val mms = if (mmsThreadIds.isEmpty()) emptyList() else queryMmsRaw(
            selection = "${Telephony.Mms.THREAD_ID} IN (${mmsThreadIds.joinToString(",") { "?" }})",
            selectionArgs = mmsThreadIds.map(Long::toString).toTypedArray(),
            sortOrder = "${Telephony.Mms.DATE} ASC"
        ).filter { mmsMsg ->
            val n = ContactRepository.normalizePhone(mmsMsg.sender)
            n.isBlank() || n == normalized || n.endsWith(lastDigits) || lastDigits.endsWith(n)
        }
        return (sms + mms).sortedBy { it.date }
    }

    /**
     * Shared low-level query: read SMS rows matching [selection] into [Sms] models.
     */
    private fun querySms(
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String,
        progress: ProgressListener? = null
    ): List<Sms> {
        val smsList = mutableListOf<Sms>()
        try {
            val projection = arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.THREAD_ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
                Telephony.Sms.DATE_SENT,
                Telephony.Sms.READ,
                Telephony.Sms.TYPE,
                Telephony.Sms.STATUS
            )

            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(Telephony.Sms._ID)
                val threadIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.THREAD_ID)
                val addressIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                val bodyIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.BODY)
                val dateIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.DATE)
                val dateSentIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.DATE_SENT)
                val readIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.READ)
                val typeIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.TYPE)
                val statusIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.STATUS)

                val total = cursor.count
                var lastEmitted = -1
                while (cursor.moveToNext()) {
                    smsList.add(
                        Sms(
                            id = cursor.getLong(idIndex),
                            threadId = cursor.getLong(threadIndex),
                            sender = cursor.getString(addressIndex) ?: "Unknown",
                            message = cursor.getString(bodyIndex) ?: "",
                            date = cursor.getLong(dateIndex),
                            unread = cursor.getInt(readIndex) == 0,
                            type = cursor.getInt(typeIndex),
                            status = cursor.getInt(statusIndex),
                            dateSent = cursor.getLong(dateSentIndex)
                        )
                    )
                    if (progress != null && (smsList.size == total || smsList.size - lastEmitted >= 50)) {
                        lastEmitted = smsList.size
                        progress.onProgress(LoadProgress("sms", smsList.size, total))
                    }
                }
                if (progress != null && total == 0) {
                    progress.onProgress(LoadProgress("sms", 0, 0))
                }
            }
        } catch (e: Exception) {
            Log.e("SMS_DEBUG", "Error querying SMS", e)
        }
        return smsList
    }

    /**
     * Shared low-level query for MMS: reads Telephony.Mms rows and resolves each
     * message's counterpart address (from Telephony.Mms.Addr) and body/subject
     * (from Telephony.Mms.Part) into an [Sms] model.
     *
     * MMS row ids are negated so they never collide with real SMS ids when both
     * sources are merged. Reading MMS requires READ_SMS (or default-SMS status);
     * failures degrade gracefully to an empty list.
     */
    private fun queryMms(
        selection: String? = null,
        selectionArgs: Array<String>? = null,
        sortOrder: String = "${Telephony.Mms.DATE} ASC",
        progress: ProgressListener? = null
    ): List<Sms> {
        val mmsList = mutableListOf<Sms>()
        try {
            val projection = arrayOf(
                Telephony.Mms._ID,
                Telephony.Mms.THREAD_ID,
                Telephony.Mms.DATE,
                Telephony.Mms.MESSAGE_BOX,
                Telephony.Mms.READ,
                Telephony.Mms.SUBJECT
            )

            data class Row(
                val id: Long,
                val threadId: Long,
                val date: Long,
                val box: Int,
                val read: Int,
                val subject: String?
            )

            val rows = mutableListOf<Row>()
            context.contentResolver.query(
                Telephony.Mms.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(Telephony.Mms._ID)
                val threadIndex = cursor.getColumnIndexOrThrow(Telephony.Mms.THREAD_ID)
                val dateIndex = cursor.getColumnIndexOrThrow(Telephony.Mms.DATE)
                val boxIndex = cursor.getColumnIndexOrThrow(Telephony.Mms.MESSAGE_BOX)
                val readIndex = cursor.getColumnIndexOrThrow(Telephony.Mms.READ)
                val subIndex = cursor.getColumnIndexOrThrow(Telephony.Mms.SUBJECT)
                val total = cursor.count
                var lastEmitted = -1
                while (cursor.moveToNext()) {
                    rows.add(
                        Row(
                            id = cursor.getLong(idIndex),
                            threadId = cursor.getLong(threadIndex),
                            date = cursor.getLong(dateIndex),
                            box = cursor.getInt(boxIndex),
                            read = cursor.getInt(readIndex),
                            subject = cursor.getString(subIndex)
                        )
                    )
                    if (progress != null && (rows.size == total || rows.size - lastEmitted >= 50)) {
                        lastEmitted = rows.size
                        progress.onProgress(LoadProgress("mms", rows.size, total))
                    }
                }
                if (progress != null && total == 0) {
                    progress.onProgress(LoadProgress("mms", 0, 0))
                }
            }

            // The MMS cursor is now closed. Resolve addresses and bodies in bulk with
            // one query each — per-message nested queries inside the cursor loop can
            // deadlock the MMS provider and hang the conversation load.
            if (rows.isNotEmpty()) {
                val ids = rows.map { it.id }
                val addressMap = loadMmsAddresses(ids)
                val bodyMap = loadMmsBodies(ids)
                for (row in rows) {
                    mmsList.add(
                        Sms(
                            id = -row.id,
                            threadId = row.threadId,
                            sender = (addressMap[row.id] ?: "").ifBlank { "Unknown" },
                            message = bodyMap[row.id]
                                ?: row.subject?.takeIf { it.isNotBlank() }
                                ?: "[MMS]",
                            date = row.date * 1_000L,
                            unread = row.read == 0,
                            type = if (row.box == Telephony.Mms.MESSAGE_BOX_INBOX) 1 else 2
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.e("SMS_DEBUG", "Error querying MMS", e)
        }
        return mmsList
    }

    /**
     * Bulk-resolve counterpart phone numbers for a set of MMS ids from the Addr
     * table. Prefers the FROM address (TYPE 137) and falls back to TO (151).
     *
     * Forgiving facade for RENDERING paths only: a failed query degrades to an
     * empty map. Authoritative writers use [loadMmsAddressesStrict], which keeps
     * failure and "genuinely empty" apart. Both share [parseMmsAddresses] so the
     * two can never disagree about what the provider data means.
     */
    private fun loadMmsAddresses(msgIds: List<Long>): Map<Long, String> =
        when (val read = loadMmsAddressesStrict(msgIds)) {
            is ProviderRead.Success -> read.value
            is ProviderRead.Failure -> {
                Log.e("SMS_DEBUG", "Error loading MMS addresses: " + read.reason, read.cause)
                emptyMap()
            }
        }

    /**
     * Strict Addr read.
     *
     * Success(map) is the provider ANSWERING — an empty map is real data for a
     * message that genuinely has no usable address. A null cursor or an
     * exception is Failure: UNKNOWN, never "no address".
     */
    private fun loadMmsAddressesStrict(msgIds: List<Long>): ProviderRead<Map<Long, String>> {
        if (msgIds.isEmpty()) return ProviderRead.Success(emptyMap())
        return try {
            val selection = Telephony.Mms.Addr.MSG_ID + " IN (" + msgIds.joinToString(",") + ")"
            val cursor = context.contentResolver.query(
                Uri.parse("content://mms/addr"),
                arrayOf(
                    Telephony.Mms.Addr.MSG_ID,
                    Telephony.Mms.Addr.ADDRESS,
                    Telephony.Mms.Addr.TYPE
                ),
                selection,
                null,
                null
            ) ?: return ProviderRead.Failure(ProviderRead.Reason.QUERY_RETURNED_NULL)
            ProviderRead.Success(cursor.use { parseMmsAddresses(it) })
        } catch (e: Exception) {
            Log.e("SMS_DEBUG", "loadMmsAddressesStrict failed", e)
            classifyFailure(e)
        }
    }

    /** The single Addr parser. Pure cursor -> map, no provider access. */
    private fun parseMmsAddresses(cursor: android.database.Cursor): Map<Long, String> {
        val result = mutableMapOf<Long, String>()
        val msgIdIndex = cursor.getColumnIndexOrThrow(Telephony.Mms.Addr.MSG_ID)
        val addrIndex = cursor.getColumnIndexOrThrow(Telephony.Mms.Addr.ADDRESS)
        val typeIndex = cursor.getColumnIndexOrThrow(Telephony.Mms.Addr.TYPE)
        val from = mutableMapOf<Long, String>()
        val to = mutableMapOf<Long, String>()
        val other = mutableMapOf<Long, String>()
        while (cursor.moveToNext()) {
            val id = cursor.getLong(msgIdIndex)
            var addr = cursor.getString(addrIndex)?.trim() ?: ""
            if (addr.isBlank()) continue
            // Skip the placeholder token some stacks store for the FROM
            // address, and strip stray '+' separators that make headers
            // render like "+98+991+716+6…".
            if (addr.equals("insert-address-token", ignoreCase = true)) continue
            addr = ContactRepository.normalizePhone(addr)
            when (cursor.getInt(typeIndex)) {
                137 -> if (!from.containsKey(id)) from[id] = addr
                151 -> if (!to.containsKey(id)) to[id] = addr
                else -> if (!other.containsKey(id)) other[id] = addr
            }
        }
        val allIds = (from.keys + to.keys + other.keys).distinct()
        for (id in allIds) {
            val addr = from[id] ?: to[id] ?: other[id] ?: ""
            if (addr.isNotBlank()) result[id] = addr
        }
        return result
    }

    /**
     * Bulk-resolve the display body for a set of MMS ids from the Part table.
     * Prefers the text/plain part, then an attachment placeholder.
     *
     * Forgiving facade for RENDERING paths only. Authoritative writers use
     * [loadMmsBodiesStrict]: treating a FAILED Part read the same as "this
     * message has no text part" is exactly what let a local "[MMS]" placeholder
     * overwrite the real body already stored in Room. Both share
     * [parseMmsBodies] so the two can never disagree.
     */
    private fun loadMmsBodies(msgIds: List<Long>): Map<Long, String> =
        when (val read = loadMmsBodiesStrict(msgIds)) {
            is ProviderRead.Success -> read.value
            is ProviderRead.Failure -> {
                Log.e("SMS_DEBUG", "Error loading MMS bodies: " + read.reason, read.cause)
                emptyMap()
            }
        }

    /**
     * Strict Part read.
     *
     * Success(map) is the provider ANSWERING: an empty map means the message
     * genuinely has no text/plain part (an image-only MMS), and the caller may
     * still render "[MMS]" as a display choice. A null cursor or an exception is
     * Failure, which must never be written to Room as if it were content.
     */
    private fun loadMmsBodiesStrict(msgIds: List<Long>): ProviderRead<Map<Long, String>> {
        if (msgIds.isEmpty()) return ProviderRead.Success(emptyMap())
        return try {
            val selection = Telephony.Mms.Part.MSG_ID + " IN (" + msgIds.joinToString(",") + ")"
            val cursor = context.contentResolver.query(
                Uri.parse("content://mms/part"),
                arrayOf(
                    Telephony.Mms.Part.MSG_ID,
                    Telephony.Mms.Part.CONTENT_TYPE,
                    Telephony.Mms.Part.TEXT
                ),
                selection,
                null,
                null
            ) ?: return ProviderRead.Failure(ProviderRead.Reason.QUERY_RETURNED_NULL)
            ProviderRead.Success(cursor.use { parseMmsBodies(it) })
        } catch (e: Exception) {
            Log.e("SMS_DEBUG", "loadMmsBodiesStrict failed", e)
            classifyFailure(e)
        }
    }

    /** The single Part parser. Pure cursor -> map, no provider access. */
    private fun parseMmsBodies(cursor: android.database.Cursor): Map<Long, String> {
        val result = mutableMapOf<Long, String>()
        val msgIdIndex = cursor.getColumnIndexOrThrow(Telephony.Mms.Part.MSG_ID)
        val ctIndex = cursor.getColumnIndexOrThrow(Telephony.Mms.Part.CONTENT_TYPE)
        val textIndex = cursor.getColumnIndexOrThrow(Telephony.Mms.Part.TEXT)
        val text = mutableMapOf<Long, String>()
        val attachments = mutableSetOf<Long>()
        while (cursor.moveToNext()) {
            val id = cursor.getLong(msgIdIndex)
            val ct = cursor.getString(ctIndex)?.lowercase() ?: ""
            when {
                ct == "text/plain" -> {
                    val body = cursor.getString(textIndex)
                    if (!body.isNullOrBlank() && !text.containsKey(id)) text[id] = body
                }
                ct.startsWith("image/") || ct.startsWith("audio/") || ct.startsWith("video/") -> {
                    attachments.add(id)
                }
            }
        }
        val allIds = (text.keys + attachments).distinct()
        for (id in allIds) {
            val body = text[id]
            when {
                body != null -> result[id] = body
                id in attachments -> result[id] = "[MMS]"
            }
        }
        return result
    }

    /**
     * One bulk mark-read per OPEN, never two provider passes.
     *
     * A thread-scoped UPDATE already covers every unread row of the
     * conversation; the old code then ALSO ran an address LIKE '%digits%'
     * sweep for the same read flag — doubling provider writes, firing the
     * ContentObserver burst twice, and (on big threads) LIKE-scanning the
     * whole SMS table by phone. Address is only a fallback when the thread
     * id is unknown (threadId == 0).
     */
    fun markThreadAsReadStrict(
        threadId: Long,
        phone: String = "",
        /**
         * Whether an absent horizon may fall back to reading the whole thread.
         *
         * True only for an EXPLICIT user action or an authenticated remote command: those are
         * decisions about the conversation itself. A screen-authorised read passes false, so that an
         * unknown boundary refuses the write instead of swallowing messages that arrived after the
         * user left.
         */
        allowUnbounded: Boolean = false
    ): MarkReadProviderResult {
        // ── READ HORIZON ─────────────────────────────────────────────────────
        //
        // A bulk `UPDATE ... WHERE thread = ? AND read = 0` runs as one statement but is not
        // instantaneous with respect to the world: a message can land between the user's decision to
        // read and the statement executing, and the blind form would swallow it — the new SMS would
        // be marked read although nobody saw it. The horizon is the highest row id that existed when
        // the decision was taken; anything newer stays unread (it will be read by the RESUMED screen
        // through the INCOMING_WHILE_VISIBLE authority if the user is genuinely looking).
        val smsHorizon = if (threadId > 0) highestRowId(Telephony.Sms.CONTENT_URI, threadId) else null

        val smsResult: SourceWriteResult = try {
            val values = ContentValues().apply { put(Telephony.Sms.READ, 1) }
            val updated = when {
                threadId > 0 -> {
                    LocalProviderWrites.noteMarkRead(threadId)
                    val (selection, args) = readHorizonSelection(
                        threadColumn = Telephony.Sms.THREAD_ID,
                        readColumn = Telephony.Sms.READ,
                        idColumn = Telephony.Sms._ID,
                        threadId = threadId,
                        horizonId = smsHorizon,
                        allowUnbounded = allowUnbounded
                    )
                    context.contentResolver.update(
                        Telephony.Sms.CONTENT_URI,
                        values,
                        selection,
                        args
                    )
                }
                phone.isNotBlank() -> {
                    val normalized = ContactRepository.normalizePhone(phone)
                    val lastDigits = if (normalized.length >= 7) normalized.takeLast(7) else normalized
                    context.contentResolver.update(
                        Telephony.Sms.CONTENT_URI,
                        values,
                        "(${Telephony.Sms.ADDRESS} LIKE ? OR ${Telephony.Sms.ADDRESS} = ?) AND ${Telephony.Sms.READ} = 0",
                        arrayOf("%$lastDigits%", phone)
                    )
                }
                else -> 0
            }
            SourceWriteResult.Success(updated)
        } catch (e: Exception) {
            Log.e("SMS_DEBUG", "Error marking SMS thread as read", e)
            SourceWriteResult.Failure(e.javaClass.simpleName, e)
        }

        val mmsResult: SourceWriteResult = if (threadId > 0) {
            try {
                val mmsHorizon = highestRowId(Telephony.Mms.CONTENT_URI, threadId)
                val (selection, args) = readHorizonSelection(
                    threadColumn = Telephony.Mms.THREAD_ID,
                    readColumn = Telephony.Mms.READ,
                    idColumn = Telephony.Mms._ID,
                    threadId = threadId,
                    horizonId = mmsHorizon,
                    allowUnbounded = allowUnbounded
                )
                SourceWriteResult.Success(
                    context.contentResolver.update(
                        Telephony.Mms.CONTENT_URI,
                        ContentValues().apply { put(Telephony.Mms.READ, 1) },
                        selection,
                        args
                    )
                )
            } catch (e: Exception) {
                Log.e("SMS_DEBUG", "Error marking MMS thread as read", e)
                SourceWriteResult.Failure(e.javaClass.simpleName, e)
            }
        } else SourceWriteResult.NotApplicable

        return MarkReadProviderResult(smsResult, mmsResult)
    }

    /**
     * The highest provider row id in [threadId] right now, or null when it cannot be established.
     *
     * Null means "no horizon could be captured", and the caller then falls back to the plain
     * thread-scoped update: refusing to read at all because a bounds query failed would break the
     * user's explicit action, and a bound that cannot be read is not a bound.
     */
    private fun highestRowId(uri: android.net.Uri, threadId: Long): Long? = try {
        context.contentResolver.query(
            uri,
            arrayOf(android.provider.BaseColumns._ID),
            "${Telephony.Sms.THREAD_ID} = ?",
            arrayOf(threadId.toString()),
            "${android.provider.BaseColumns._ID} DESC LIMIT 1"
        )?.use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
    } catch (e: Exception) {
        Log.w("SMS_DEBUG", "read horizon query failed for thread $threadId", e)
        null
    }

    /** Compatibility facade; correctness callers consume the strict result above. */
    fun markThreadAsRead(threadId: Long, phone: String = "") {
        markThreadAsReadStrict(threadId, phone)
    }

    fun markAllAsReadStrict(): MarkReadProviderResult {
        val smsResult: SourceWriteResult = try {
            SourceWriteResult.Success(
                context.contentResolver.update(
                    Telephony.Sms.CONTENT_URI,
                    ContentValues().apply { put(Telephony.Sms.READ, 1) },
                    "${Telephony.Sms.READ} = 0",
                    null
                )
            )
        } catch (e: Exception) {
            Log.e("SMS_DEBUG", "Error marking all SMS as read", e)
            SourceWriteResult.Failure(e.javaClass.simpleName, e)
        }
        val mmsResult: SourceWriteResult = try {
            SourceWriteResult.Success(
                context.contentResolver.update(
                    Telephony.Mms.CONTENT_URI,
                    ContentValues().apply { put(Telephony.Mms.READ, 1) },
                    "${Telephony.Mms.READ} = 0",
                    null
                )
            )
        } catch (e: Exception) {
            Log.e("SMS_DEBUG", "Error marking all MMS as read", e)
            SourceWriteResult.Failure(e.javaClass.simpleName, e)
        }
        return MarkReadProviderResult(smsResult, mmsResult)
    }

    /** Compatibility facade; correctness callers consume the strict result above. */
    fun markAllAsRead() {
        markAllAsReadStrict()
    }

    /** Exact, typed READ repair used by the Room→Provider integrity direction. */
    fun markProviderRowReadStrict(source: String, providerId: Long): SourceWriteResult {
        if (providerId <= 0L) return SourceWriteResult.NotApplicable
        return try {
            val values = ContentValues().apply { put(Telephony.Sms.READ, 1) }
            val updated = when (source) {
                com.autonomousone.messages.data.MessageEntity.SOURCE_SMS -> context.contentResolver.update(
                    Telephony.Sms.CONTENT_URI,
                    values,
                    "${Telephony.Sms._ID} = ? AND ${Telephony.Sms.READ} = 0",
                    arrayOf(providerId.toString())
                )
                com.autonomousone.messages.data.MessageEntity.SOURCE_MMS -> context.contentResolver.update(
                    Telephony.Mms.CONTENT_URI,
                    ContentValues().apply { put(Telephony.Mms.READ, 1) },
                    "${Telephony.Mms._ID} = ? AND ${Telephony.Mms.READ} = 0",
                    arrayOf(providerId.toString())
                )
                else -> return SourceWriteResult.Failure("UNSUPPORTED_SOURCE")
            }
            SourceWriteResult.Success(updated)
        } catch (e: Exception) {
            Log.e("SMS_DEBUG", "Error marking provider row read $source:$providerId", e)
            SourceWriteResult.Failure(e.javaClass.simpleName, e)
        }
    }

    /**
     * Permanently delete all messages belonging to [threadId] from the system SMS ContentProvider.
     * If [threadId] is 0 (unknown), falls back to deleting by [phone] address.
     */
    fun deleteThread(threadId: Long, phone: String = "") {        try {
            if (threadId > 0) {
                context.contentResolver.delete(
                    Telephony.Sms.CONTENT_URI,
                    "${Telephony.Sms.THREAD_ID} = ?",
                    arrayOf(threadId.toString())
                )
                context.contentResolver.delete(
                    Telephony.Mms.CONTENT_URI,
                    "${Telephony.Mms.THREAD_ID} = ?",
                    arrayOf(threadId.toString())
                )
                Log.d("SMS_DEBUG", "Deleted thread $threadId")
            } else if (phone.isNotBlank()) {
                val normalized = ContactRepository.normalizePhone(phone)
                val lastDigits = if (normalized.length >= 7) normalized.takeLast(7) else normalized
                context.contentResolver.delete(
                    Telephony.Sms.CONTENT_URI,
                    "${Telephony.Sms.ADDRESS} LIKE ? OR ${Telephony.Sms.ADDRESS} = ?",
                    arrayOf("%$lastDigits%", phone)
                )
                Log.d("SMS_DEBUG", "Deleted messages for phone $phone")
            }
        } catch (e: Exception) {
            Log.e("SMS_DEBUG", "Error deleting thread $threadId", e)
        }
    }

    // ── STRICT, RANGE-BOUNDED provider delete (TRASH purge, v3.4.0) ────────
    //
    // [deleteThread] is the whole-thread, failure-swallowing convenience delete
    // the old 4-second Undo Delete used. A TRASH purge needs the opposite
    // properties, so it uses the separate path below:
    //
    //  1. RANGE, not thread: only rows at-or-before the tombstone cutoff
    //     ([TrashProviderRange]) — a message that arrived after the conversation
    //     was deleted must survive a purge.
    //  2. STRICT: a provider failure returns Failure and the caller keeps the
    //     trash state for a retry. Silence is never success.
    //  3. VERIFIED: after the delete, the same range is re-read. A provider that
    //     silently refuses (or a partially applied delete) is reported as a
    //     failure instead of "deleted".

    /**
     * Permanently deletes the canonical range [tombstone] stands for, from BOTH
     * provider sources.
     *
     * Requires default-SMS-app status; without it the provider throws and this
     * returns a Failure, which leaves Trash intact.
     *
     * @return Success(deletedRows) only when both sources were deleted AND the
     *         range was proven empty. Failure otherwise — nothing may be reported
     *         as destroyed on a Failure.
     */
    fun deleteThreadSnapshotStrict(tombstone: TrashedThreadEntity): SourceWriteResult {
        if (tombstone.threadId <= 0L) return SourceWriteResult.NotApplicable
        val sms = deleteSourceSnapshotStrict(MessageEntity.SOURCE_SMS, tombstone)
        if (sms is SourceWriteResult.Failure) return sms
        val mms = deleteSourceSnapshotStrict(MessageEntity.SOURCE_MMS, tombstone)
        if (mms is SourceWriteResult.Failure) return mms
        val deleted = (sms as SourceWriteResult.Success).updatedRows +
            (mms as SourceWriteResult.Success).updatedRows
        return SourceWriteResult.Success(deleted)
    }

    private fun deleteSourceSnapshotStrict(
        source: String,
        tombstone: TrashedThreadEntity
    ): SourceWriteResult {
        val range = TrashProviderRange.selectionFor(
            source = source,
            threadId = tombstone.threadId,
            cutoffDate = tombstone.cutoffDate,
            cutoffSource = tombstone.cutoffSource,
            cutoffProviderId = tombstone.cutoffProviderId
        ) ?: return SourceWriteResult.NotApplicable

        return try {
            val uri = when (source) {
                MessageEntity.SOURCE_MMS -> Telephony.Mms.CONTENT_URI
                else -> Telephony.Sms.CONTENT_URI
            }
            val deleted = context.contentResolver.delete(uri, range.selection, range.selectionArgs)
            when (val remaining = sourceSnapshotExistsStrict(source, range)) {
                is ProviderRead.Failure ->
                    SourceWriteResult.Failure("PURGE_VERIFY_" + remaining.reason.name, remaining.cause)
                is ProviderRead.Success ->
                    if (remaining.value) SourceWriteResult.Failure("PURGE_INCOMPLETE")
                    else SourceWriteResult.Success(deleted)
            }
        } catch (e: Exception) {
            Log.e("SMS_DEBUG", "deleteSourceSnapshotStrict failed for $source", e)
            SourceWriteResult.Failure(e.javaClass.simpleName, e)
        }
    }

    /**
     * Does the provider still hold ANY row inside [range]?
     *
     * Bounded by construction: a thread-scoped range with `LIMIT 1`, not a
     * thread materialization and not a table scan. `Failure` means UNKNOWN and is
     * never treated as "gone".
     */
    private fun sourceSnapshotExistsStrict(
        source: String,
        range: TrashProviderRange.Selection
    ): ProviderRead<Boolean> = when (source) {
        MessageEntity.SOURCE_MMS -> readMmsRowsStrict(
            selection = range.selection,
            selectionArgs = range.selectionArgs,
            sortOrder = "${Telephony.Mms.DATE} DESC, ${Telephony.Mms._ID} DESC",
            limit = 1,
            offset = 0
        ).map { it.isNotEmpty() }

        else -> readSmsStrict(
            selection = range.selection,
            selectionArgs = range.selectionArgs,
            sortOrder = "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC",
            limit = 1
        ).map { it.isNotEmpty() }
    }

    /**
     * Observe SMS database changes
     */
    private var registeredObserver: ContentObserver? = null

    /**
     * Cheap change-detection: does any SMS/MMS row exist with a date newer
     * than [newestKnownDateMillis]? One indexed single-row query instead of a
     * full conversation scan — used to decide whether a resume needs a sync.
     */
    fun hasProviderChangedSince(newestKnownDateMillis: Long): Boolean {
        if (newestKnownDateMillis <= 0L) return true
        return try {
            // Any SMS newer than what we know?
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms._ID),
                "${Telephony.Sms.DATE} > ?",
                arrayOf(newestKnownDateMillis.toString()),
                "LIMIT 1"
            )?.use { if (it.moveToFirst()) return true }
            // Any MMS newer? (MMS dates are seconds)
            context.contentResolver.query(
                Uri.parse("content://mms"),
                arrayOf(Telephony.Mms._ID),
                "${Telephony.Mms.DATE} > ?",
                arrayOf((newestKnownDateMillis / 1000L).toString()),
                "LIMIT 1"
            )?.use { if (it.moveToFirst()) return true }
            false
        } catch (_: Exception) {
            true // be safe: assume changed when the check itself fails
        }
    }

    /** Nudges the ContentObserver after bulk external writes (e.g. restore). */
    fun notifyExternalChange() {
        registeredObserver?.dispatchChange(false, null)
    }

    fun registerObserver(
        observer: ContentObserver
    ) {
        registeredObserver = observer
        context.contentResolver.registerContentObserver(
            Telephony.Sms.CONTENT_URI,
            true,
            observer
        )
        // Also react to MMS database changes so MMS appear live in the UI
        try {
            context.contentResolver.registerContentObserver(
                Telephony.Mms.CONTENT_URI,
                true,
                observer
            )
        } catch (e: Exception) {
            Log.e("SMS_DEBUG", "Error registering MMS observer", e)
        }
    }

    /**
     * Stop observing SMS database
     */
    fun unregisterObserver(
        observer: ContentObserver
    ) {
        if (registeredObserver === observer) registeredObserver = null
        context.contentResolver.unregisterContentObserver(
            observer
        )
    }
}

/**
 * The selection/args for a bounded mark-read (the READ HORIZON).
 *
 * Pure and top-level so the boundary is asserted by a test rather than trusted: with a horizon the
 * provider update can never touch a row that arrived after the user's read decision, and without one
 * it degrades to exactly the previous thread-scoped behaviour (a bounds query that failed is not a
 * reason to refuse the user's explicit action).
 */
internal fun readHorizonSelection(
    threadColumn: String,
    readColumn: String,
    idColumn: String,
    threadId: Long,
    horizonId: Long?,
    /**
     * Whether a read with NO established boundary may fall back to the whole thread.
     *
     * Defaults to false, and that default is the point: an unbounded automatic read can consume a
     * message that arrived after the user left the conversation, which is indistinguishable from the
     * bug this horizon exists to prevent. Only an EXPLICIT user action or an authenticated remote
     * command — decisions about the conversation itself rather than about a snapshot of it — may pass
     * true.
     *
     * Returning a selection that matches nothing is deliberate for the false case: the read simply does
     * not happen, and the conversation stays unread, which is the recoverable direction.
     */
    allowUnbounded: Boolean = false
): Pair<String, Array<String>> = if (horizonId != null && horizonId > 0L) {
    "$threadColumn = ? AND $readColumn = 0 AND $idColumn <= ?" to
        arrayOf(threadId.toString(), horizonId.toString())
} else if (allowUnbounded) {
    "$threadColumn = ? AND $readColumn = 0" to arrayOf(threadId.toString())
} else {
    // Bound to nothing rather than to everything: a 1 = 0 predicate cannot mark a row read.
    "1 = 0" to emptyArray()
}