package com.autonomousone.messages.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface MessageDao {

    /**
     * The history backfill's page read (mission §33/§34).
     *
     * Newest-first with a COMPOUND cursor `(date, providerId)`: `date` alone is not unique — a
     * phone can hold many messages in the same millisecond (bulk imports, multi-part bursts), and
     * a date-only cursor either skips rows or loops forever on them. `providerId` breaks the tie,
     * and it is compared only within the equal-date case so the index on `(date, providerId)` is
     * usable.
     *
     * Shared as a constant so the backfill benchmark executes the SHIPPED statement rather than a
     * retyped copy that can drift from it.
     */
    companion object {
        const val CLOUD_HISTORY_PAGE_SQL =
            "SELECT * FROM messages " +
                "WHERE source = :source AND " +
                "(date < :beforeDate OR (date = :beforeDate AND providerId < :beforeId)) " +
                "ORDER BY date DESC, source DESC, providerId DESC LIMIT :limit"
    }

    @Query(MessageDao.CLOUD_HISTORY_PAGE_SQL)
    suspend fun cloudHistoryPage(source: String, beforeDate: Long, beforeId: Long, limit: Int): List<MessageEntity>

    /** Newest-first window of one conversation (the hot read path). */
    @Query(
        """
        SELECT * FROM messages
        WHERE threadId = :threadId
        ORDER BY date DESC, source DESC, providerId DESC
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun pageForThread(threadId: Long, limit: Int, offset: Int): List<MessageEntity>

    /**
     * Hot-path newest window for instant-open. Same indexed scan as
     * pageForThread but with no OFFSET clause — the conversation open path
     * always wants offset 0, and an OFFSET of 0 makes SQLite planners (and
     * reviewers) ask unnecessary questions. Kept separate so a future
     * migration/rebuild that genuinely pages can still use pageForThread.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE threadId = :threadId
        ORDER BY date DESC, source DESC, providerId DESC
        LIMIT :limit
        """
    )
    suspend fun newestWindowForThread(threadId: Long, limit: Int): List<MessageEntity>

    /** Reactive tail for the open conversation (Room invalidation drives UI). */
    @Query(
        """
        SELECT * FROM messages
        WHERE threadId = :threadId
        ORDER BY date DESC, source DESC, providerId DESC
        LIMIT :limit
        """
    )
    fun observeThread(threadId: Long, limit: Int): Flow<List<MessageEntity>>

    /**
     * ACTIVE-UI twin of [observeThread] (v3.4.0 FEATURE 8, TRASH).
     *
     * The conversation window is part of the ACTIVE UI, so its reactive tail must
     * not carry a row the user trashed — individually, or as part of a trashed
     * conversation's snapshot. [observeThread] stays RAW for sync/repair callers
     * that must keep seeing the complete mirror.
     */
    @Query(
        """
        SELECT m.* FROM messages m
        WHERE m.threadId = :threadId AND ${MessageCutoff.ACTIVE_MESSAGE_FILTER_SQL}
        ORDER BY m.date DESC, m.source DESC, m.providerId DESC
        LIMIT :limit
        """
    )
    fun observeActiveThread(threadId: Long, limit: Int): Flow<List<MessageEntity>>

    @Query(
        """
        SELECT * FROM messages
        WHERE normalizedAddress = :address
        ORDER BY date DESC, source DESC, providerId DESC
        LIMIT :limit
        """
    )
    suspend fun newestForAddress(address: String, limit: Int): List<MessageEntity>

    /**
     * Newest message per thread — used to rebuild conversations in one pass.
     * The old MAX(date)+GROUP BY form picked an ARBITRARY row among equal-date
     * ties (a send and its delivery receipt share a timestamp constantly);
     * the correlated rowid subquery makes the pick deterministic: date, then
     * direction (outgoing type=2 wins over incoming), then provider id.
     */
    @Query(
        """
        SELECT m.*
        FROM messages m
        WHERE m.rowid = (
            SELECT m2.rowid
            FROM messages m2
            WHERE m2.threadId = m.threadId
            ORDER BY m2.date DESC, m2.source DESC, m2.providerId DESC
            LIMIT 1
        )
        """
    )
    suspend fun newestPerThread(): List<MessageEntity>

    /** Deterministic single-thread newest row for projection rebuilds. */
    @Query(
        """
        SELECT *
        FROM messages
        WHERE threadId = :threadId
        ORDER BY date DESC, source DESC, providerId DESC
        LIMIT 1
        """
    )
    suspend fun newestForThread(threadId: Long): MessageEntity?

    // ── ACTIVE-UI twins (v3.4.0 FEATURE 8, TRASH) ───────────────────────────
    //
    // `conversations` is the ACTIVE UI — what Home renders — so a projection
    // builder must NEVER read `newestForThread` (RAW MIRROR): it still holds the
    // rows of a trashed conversation, and rebuilding from it would resurrect
    // exactly the item the user deleted. These twins apply the ONE shared
    // ACTIVE-UI predicate, so "hidden" and "not projected" cannot drift.
    //
    // The RAW queries above stay untouched: sync, the integrity audit and the
    // repair queue must keep seeing the complete provider mirror.

    /**
     * NEWEST ACTIVE row of one thread, or null when every row is hidden by user
     * state (individually trashed, or inside a trashed-conversation snapshot).
     * A null answers "this conversation must leave Home"; a row answers "this is
     * the snippet Home shows".
     */
    @Query(NEWEST_ACTIVE_FOR_THREAD_SQL)
    suspend fun newestActiveForThread(threadId: Long): MessageEntity?

    /** Incoming unread count of the ACTIVE rows of one thread. */
    @Query(COUNT_ACTIVE_UNREAD_SQL)
    suspend fun countActiveUnread(threadId: Long): Int

    /** Newest ACTIVE row per thread, for the recovery projection rebuild. */
    @Query(NEWEST_ACTIVE_PER_THREAD_SQL)
    suspend fun newestActivePerThread(): List<MessageEntity>

    /** ACTIVE incoming unread count per thread, for the same rebuild. */
    @Query(UNREAD_ACTIVE_COUNTS_BY_THREAD_SQL)
    suspend fun unreadActiveCountsByThread(): List<ThreadUnreadCount>

    /**
     * PERMANENT purge of one tombstone's Room range (TRASH).
     *
     * Called ONLY after the provider delete for the same range was CONFIRMED, and
     * only while the tombstone row still exists. Returns the number of removed
     * rows. It never touches a message newer than the tombstone cutoff.
     */
    @Query(DELETE_TRASHED_SNAPSHOT_SQL)
    suspend fun deleteTrashedSnapshot(threadId: Long): Int

    @Query("SELECT MAX(date) FROM messages WHERE source = :source")
    suspend fun newestDateFor(source: String): Long?

    /** Source-scoped Room keyset for integrity audit; never OFFSETs through history. */
    @Query("""
        SELECT * FROM messages
        WHERE source = :source
          AND (date < :beforeDate OR (date = :beforeDate AND providerId < :beforeId))
        ORDER BY date DESC, providerId DESC
        LIMIT :limit
    """)
    suspend fun auditPageForSource(source: String, beforeDate: Long, beforeId: Long, limit: Int): List<MessageEntity>

    /** Room rows provably inside a bounded provider thread page. */
    @Query("""
        SELECT * FROM messages
        WHERE source = :source AND threadId = :threadId
          AND (date > :boundaryDate OR (date = :boundaryDate AND providerId >= :boundaryProviderId))
        ORDER BY date DESC, providerId DESC
    """)
    suspend fun rowsInCoveredThreadRange(
        source: String,
        threadId: Long,
        boundaryDate: Long,
        boundaryProviderId: Long
    ): List<MessageEntity>

    /** Small bounded overlap set for a generic provider notification. */
    @Query("""
        SELECT threadId FROM messages
        WHERE threadId > 0
        GROUP BY threadId
        ORDER BY MAX(date) DESC
        LIMIT :limit
    """)
    suspend fun recentThreadIds(limit: Int): List<Long>

    /**
     * Provider DIRECTION of one message (FEATURE 14 eligibility).
     *
     * `message_classification` deliberately does not duplicate provider truth, so
     * the OTP cleanup must read `type` from the mirror. Point lookup on the
     * composite primary key; null when the row is not mirrored (in which case
     * cleanup refuses to act — never trash on missing data).
     */
    @Query("SELECT type FROM messages WHERE source = :source AND providerId = :providerId")
    suspend fun typeOf(source: String, providerId: Long): Int?

    /** Own timestamp of one message (FEATURE 14 wrong-clock healing). */
    @Query("SELECT date FROM messages WHERE source = :source AND providerId = :providerId")
    suspend fun dateOf(source: String, providerId: Long): Long?

    @Upsert
    suspend fun upsertAll(messages: List<MessageEntity>)

    // ── App-owned send state on a MIRROR row ────────────────────────────────
    //
    // `messages` is a mirror of the Telephony provider, and the sync engine rebuilds it with
    // [upsertAll] — a full-column REPLACE. The durable send verdict is APP-OWNED: the provider stores
    // no such column, so any entity the sync path constructs carries the Kotlin default (null), and a
    // blind upsert would silently erase a message's real outcome every time the row was re-read.
    //
    // The established pattern in this codebase for app-owned state is a SEPARATE table
    // (`send_segments`, `message_user_state`). These columns exist on `messages` because the send
    // path needs them before the mirror row is guaranteed to exist, so instead of a separate table
    // the mirror-write path is made to preserve them explicitly: read them first, upsert, write them
    // back. Both halves are required — a preserve that only reads would still lose the value.

    /**
     * Records DELIVERY evidence monotonically.
     *
     * ## The rule, enforced in SQL rather than in Kotlin
     *
     * Delivery callbacks are independent, asynchronous writers: they arrive out of order, more than
     * once, and sometimes malformed. Four required properties are really one:
     *
     * ```text
     * DELIVERED must not be downgraded by a late UNKNOWN callback
     * a definite negative report must not be erased by a late malformed report
     * a duplicate callback must not change the stored answer
     * a late SENT result must not erase stronger delivery evidence
     * ```
     *
     * Every DIAGNOSTIC column is therefore written only when the incoming rank is at least as strong
     * as the rank already stored. Doing this in the statement is what makes it hold under concurrency
     * — a Kotlin read-compare-then-write has a window in which a late UNKNOWN report can overwrite a
     * confirmed DELIVERED one, and the user would then be told the opposite of what the carrier said.
     *
     * `deliveryCallbackAt` additionally uses a STRICT `>`: a redelivered broadcast carries the same
     * evidence again, and letting it rewrite the clock would make the "delivered at" time shown to the
     * user drift forward on every duplicate. "When did this become true" is a fact about the first
     * report that established it, not about the most recent copy of it.
     *
     * `CASE WHEN :rank >= deliveryEvidenceRank` is true when nothing was recorded (rank 0), so the
     * first report always lands.
     *
     * @return rows updated (0 when the message is not mirrored yet, or when weaker evidence arrived).
     */
    @Query(
        """
        UPDATE messages SET
            deliveryCallbackAt = CASE WHEN :rank > deliveryEvidenceRank THEN :at ELSE deliveryCallbackAt END,
            deliveryTpStatus = CASE WHEN :rank >= deliveryEvidenceRank THEN :tpStatus ELSE deliveryTpStatus END,
            deliveryEvidence = CASE WHEN :rank >= deliveryEvidenceRank THEN :evidence ELSE deliveryEvidence END,
            deliveryResultCode = CASE WHEN :rank >= deliveryEvidenceRank THEN :resultCode ELSE deliveryResultCode END,
            deliveryEvidenceRank = CASE WHEN :rank >= deliveryEvidenceRank THEN :rank ELSE deliveryEvidenceRank END
        WHERE source = :source AND providerId = :providerId
        """
    )
    suspend fun recordDeliveryEvidence(
        source: String,
        providerId: Long,
        at: Long,
        tpStatus: Int?,
        evidence: String?,
        resultCode: Int?,
        rank: Int
    ): Int

    /**
     * The persisted DIAGNOSTIC evidence of one message, for the "Copy technical details" action.
     *
     * Deliberately does NOT select `body` or any address: the copied text must never be able to contain
     * message content or a recipient, and leaving those columns out of the statement is a stronger
     * guarantee than remembering not to append them.
     */
    @Query(
        "SELECT source, providerId, threadId, type, date, dateSent, read, readStateChangedAt, " +
            "readStateCause, " +
            "sendTransportState, sendFailureCode, sendResultCode, sendRadioErrorCode, " +
            "sendStateUpdatedAt, deliveryEvidence, deliveryTpStatus, deliveryResultCode, " +
            "deliveryCallbackAt FROM messages WHERE source = :source AND providerId = :providerId"
    )
    suspend fun technicalEvidenceOf(source: String, providerId: Long): MessageTechnicalEvidence?

    /**
     * Reads the app-owned send state of one mirror row, or null when the row has none yet.
     *
     * Includes the delivery half so a mirror write can carry ALL app-owned diagnostic evidence
     * forward, not just the transport verdict.
     */
    @Query(
        "SELECT sendTransportState, sendFailureCode, sendResultCode, sendRadioErrorCode, " +
            "sendStateUpdatedAt, deliveryCallbackAt, deliveryTpStatus, deliveryEvidence, " +
            "deliveryResultCode, deliveryEvidenceRank, read, readStateChangedAt, readStateCause " +
            "FROM messages WHERE source = :source AND providerId = :providerId"
    )
    suspend fun sendStateOf(source: String, providerId: Long): MessageSendStateRow?

    /**
     * Writes back the app-owned send state after a mirror upsert.
     *
     * Guarded by the table being non-empty for this key: an UPDATE that matched nothing is a no-op,
     * which is correct — the next mirror write carries the same defaults.
     */
    @Query(
        "UPDATE messages SET sendTransportState = :state, sendFailureCode = :failureCode, " +
            "sendResultCode = :resultCode, sendRadioErrorCode = :radioErrorCode, " +
            "sendStateUpdatedAt = :updatedAt, " +
            "deliveryCallbackAt = :deliveryCallbackAt, deliveryTpStatus = :deliveryTpStatus, " +
            "deliveryEvidence = :deliveryEvidence, deliveryResultCode = :deliveryResultCode, " +
            "deliveryEvidenceRank = :deliveryEvidenceRank, " +
            "readStateChangedAt = :readStateChangedAt, readStateCause = :readStateCause " +
            "WHERE source = :source AND providerId = :providerId"
    )
    suspend fun restoreSendState(
        source: String,
        providerId: Long,
        state: String?,
        failureCode: String?,
        resultCode: Int?,
        radioErrorCode: Int?,
        updatedAt: Long,
        deliveryCallbackAt: Long,
        deliveryTpStatus: Int?,
        deliveryEvidence: String?,
        deliveryResultCode: Int?,
        deliveryEvidenceRank: Int,
        readStateChangedAt: Long,
        readStateCause: String?
    )

    /**
     * Records the app-owned transport verdict for one outgoing message.
     *
     * An UPDATE rather than an upsert on purpose: the mirror row is created by the sync engine from
     * the provider's own insert, and fabricating a partial `messages` row here would put a message in
     * the read model that the provider has not confirmed. A send whose row is not mirrored yet simply
     * has no row to annotate yet, and the verdict is re-derived from the `send_segments` ledger.
     *
     * @return rows updated (0 when the message is not mirrored yet).
     */
    @Query(
        "UPDATE messages SET sendTransportState = :state, sendFailureCode = :failureCode, " +
            "sendResultCode = :resultCode, sendRadioErrorCode = :radioErrorCode, " +
            "sendStateUpdatedAt = :updatedAt " +
            "WHERE source = :source AND providerId = :providerId"
    )
    suspend fun recordSendState(
        source: String,
        providerId: Long,
        state: String,
        failureCode: String?,
        resultCode: Int?,
        radioErrorCode: Int?,
        updatedAt: Long
    ): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertOrIgnore(messages: List<MessageEntity>): List<Long>

    @Query("SELECT COUNT(*) FROM messages")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM messages WHERE source = :source")
    suspend fun countBySource(source: String): Int

    @Query("DELETE FROM messages WHERE threadId = :threadId")
    suspend fun deleteThread(threadId: Long)

    @Query(
        "UPDATE messages SET read = 1, readStateChangedAt = :at, readStateCause = :cause " +
            "WHERE threadId = :threadId AND read = 0"
    )
    suspend fun markThreadRead(threadId: Long, at: Long, cause: String)

    /**
     * The BOUNDED form: mark read only messages that already existed when the user's read was
     * authorised.
     *
     * ## The race this closes
     *
     * ```text
     * t=0  the user is looking at conversation A
     * t=1  a mark-read is scheduled
     * t=2  the user leaves A
     * t=3  a new SMS arrives in A
     * t=4  the scheduled mark-read runs
     * ```
     *
     * The unbounded `WHERE threadId = ? AND read = 0` runs at t=4 and swallows the message from t=3 —
     * one nobody ever saw, marked read by a decision taken before it existed. Bounding by
     * [upToProviderId] (the highest provider row id that existed at t=1) makes the operation describe
     * the conversation as it WAS when the user authorised it, which is the only thing they can be
     * taken to have read.
     *
     * A row id is the right boundary: the provider's `_id` is monotonic per table, so "at or below this
     * id" is exactly "existed then".
     */
    @Query(
        "UPDATE messages SET read = 1, readStateChangedAt = :at, readStateCause = :cause " +
            "WHERE threadId = :threadId AND read = 0 " +
            "AND providerId <= :upToProviderId"
    )
    suspend fun markThreadReadUpTo(threadId: Long, upToProviderId: Long, at: Long, cause: String)

    /**
     * The highest mirrored provider id for a thread, or null when the thread has no rows.
     *
     * Read BEFORE the mutation so the boundary describes the past rather than whatever exists when the
     * write lands. Null means "no boundary could be established", which the caller must treat as
     * "cannot bound this read" rather than as "unbounded is fine".
     */
    @Query("SELECT MAX(providerId) FROM messages WHERE threadId = :threadId")
    suspend fun highestProviderIdForThread(threadId: Long): Long?

    /**
     * Unread INCOMING messages remaining in ONE thread.
     *
     * The predicate is identical to [countUnread] and [unreadCountsByThread] on purpose: three
     * definitions of "unread" would drift, and the whole point of this query is that the conversation
     * projection and the message rows cannot disagree.
     *
     * This exists because a BOUNDED read must not zero the conversation's unread count. After a read
     * that stopped at a horizon, a message newer than that boundary is still unread, and resetting the
     * count to 0 would present a false "all read" until the next full reconcile.
     *
     * One indexed count for a single thread — not a table scan.
     */
    @Query("SELECT COUNT(*) FROM messages WHERE threadId = :threadId AND read = 0 AND type = 1")
    suspend fun unreadIncomingCountForThread(threadId: Long): Int

    /**
     * Marks EVERY unread message read, in one statement.
     *
     * "Mark all read" is a whole-table fact, not a property of the rows a
     * particular Home filter happened to be rendering: a per-row loop skipped
     * archived, filtered, blocked and off-screen conversations and left unread
     * rows that reappear the moment the filter changes.
     */
    @Query(
        "UPDATE messages SET read = 1, readStateChangedAt = :at, readStateCause = :cause " +
            "WHERE read = 0"
    )
    suspend fun markAllRead(at: Long, cause: String)

    // ── NEW: SQL COUNT for unread (replaces O(n) in-memory scan) ──────────

    /** O(unread_count) via partial index, not O(total_messages_in_thread). */
    @Query(
        """
        SELECT COUNT(*) FROM messages
        WHERE threadId = :threadId AND read = 0 AND type = 1
        """
    )
    suspend fun countUnread(threadId: Long): Int

    /**
     * How many INBOUND messages this thread has — the conversation generation watermark.
     *
     * XR-GA-017 needs one monotonic, per-conversation number to compare a `SUGGESTIONS_READY`
     * command's `conversation_generation` against. The database deliberately has no separate
     * generation table: its existing per-conversation watermarks are either the conversation
     * projection's `lastMessageDate` (a timestamp, not the counter the contract sends) or the
     * global history/CKE generations, which are not conversation-scoped. The inbound count IS the
     * monotonic per-conversation quantity the mirror already owns, and it is served by the
     * `(threadId, read, type)` index — one indexed count, never a scan.
     *
     * It can only ever grow as messages arrive, which is exactly the property a staleness check
     * needs. History backfill also grows it, so the comparison is deliberately ONE-DIRECTIONAL: a
     * command is refused only when its generation is strictly older. A device that has not yet
     * mirrored an older page must never be able to reject a fresh suggestion.
     */
    @Query("SELECT COUNT(*) FROM messages WHERE threadId = :threadId AND type = 1")
    suspend fun countInbound(threadId: Long): Int

    /**
     * The newest inbound messages of a thread, newest first — bounded anchor resolution for
     * `SUGGESTIONS_READY` (XR-GA-017).
     *
     * The bound matters: a conversation can hold tens of thousands of rows, and resolving a
     * `for_message_ref` must never walk them. The newest few are the only ones a fresh suggestion
     * can name; anything older is STALE by definition, and a ref that is not in this window is
     * reported as stale rather than as "unknown" when it belongs to a message we did not read.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE threadId = :threadId AND type = 1
        ORDER BY date DESC, providerId DESC
        LIMIT :limit
        """
    )
    suspend fun recentInbound(threadId: Long, limit: Int): List<MessageEntity>

    /**
     * PHASE 5: every thread's unread count in ONE aggregate query.
     *
     * The full projection rebuild used to call countUnread() once per
     * conversation (3N read queries for N conversations). This replaces N of
     * those with 1, so a rebuild's READ query count no longer grows with the
     * number of conversations - only its writes do, which is unavoidable.
     *
     * The predicate is deliberately identical to [countUnread].
     */
    @Query(
        """
        SELECT threadId AS threadId, COUNT(*) AS unreadCount
        FROM messages
        WHERE read = 0 AND type = 1
        GROUP BY threadId
        """
    )
    suspend fun unreadCountsByThread(): List<ThreadUnreadCount>

    /** Find a message by composite key (source, providerId) for delta calculation. */
    @Query(
        """
        SELECT * FROM messages
        WHERE source = :source AND providerId = :providerId
        LIMIT 1
        """
    )
    suspend fun findByKey(source: String, providerId: Long): MessageEntity?

    /**
     * Resolve ONE row by composite identity under the ACTIVE-UI contract.
     *
     * [findByKey] is deliberately RAW (sync/integrity callers need the row even
     * when the user trashed it). In-conversation search must never land on a
     * trashed hit, so JUMP-TO-RESULT uses this variant: the same indexed
     * (source, providerId) primary-key lookup, with the individually-trashed row
     * excluded so a search result the user deleted cannot be jumped to.
     *
     * CONTRACT (shared with the open-conversation / trash readers):
     *  - returns `null` for a missing row AND for an individually-trashed row —
     *    the two are indistinguishable to an ACTIVE-UI caller on purpose;
     *  - a row hidden by a thread TOMBSTONE is still returned: the tombstone
     *    describes the thread's snapshot, not this row's own user state, and the
     *    window queries below apply it. Callers that need both checks must use
     *    [windowBefore] / [windowAfter] or the FTS search, which apply the full
     *    [MessageCutoff.ACTIVE_MESSAGE_FILTER_SQL];
     *  - RAW callers keep [findByKey].
     */
    @Query(
        """
        SELECT * FROM messages m
        WHERE m.source = :source AND m.providerId = :providerId
          AND ${MessageCutoff.NOT_INDIVIDUALLY_TRASHED_SQL}
        LIMIT 1
        """
    )
    suspend fun findActiveByKey(source: String, providerId: Long): MessageEntity?

    /**
     * ACTIVE-UI bounded window OLDER-OR-EQUAL to the canonical anchor
     * `(anchorDate, anchorSource, anchorProviderId)`.
     *
     * INCLUSIVE on purpose: the same query carries the anchor row itself, so a
     * jump-to-message needs ONE read for the older half rather than a
     * read + a separate anchor fetch.
     *
     * Keyset, never OFFSET: `(date, source, providerId)` is the exact canonical
     * order of this table, so the predicate seeks straight into the index on
     * `(threadId, date, providerId)` and reads at most :limit rows regardless of
     * how large the thread is. Rows come back NEWEST-FIRST
     * (`date DESC, source DESC, providerId DESC`) because the loader prepends
     * them; callers flip, never re-sort.
     *
     * ACTIVE-UI filtered with the ONE shared predicate
     * ([MessageCutoff.ACTIVE_MESSAGE_FILTER_SQL] = not individually trashed AND
     * not hidden by a thread tombstone). The `m` alias is a hard requirement of
     * those shared SQL fragments: do not rename it.
     *
     * Read it with an anchor of `(Long.MAX_VALUE, "\uFFFF", Long.MAX_VALUE)` to
     * ask for "the newest :limit active rows of this thread".
     */
    @Query(
        """
        SELECT * FROM messages m
        WHERE m.threadId = :threadId
          AND (m.date < :anchorDate
               OR (m.date = :anchorDate AND m.source < :anchorSource)
               OR (m.date = :anchorDate AND m.source = :anchorSource
                   AND m.providerId <= :anchorProviderId))
          AND ${MessageCutoff.ACTIVE_MESSAGE_FILTER_SQL}
        ORDER BY m.date DESC, m.source DESC, m.providerId DESC
        LIMIT :limit
        """
    )
    suspend fun windowBefore(
        threadId: Long,
        anchorDate: Long,
        anchorSource: String,
        anchorProviderId: Long,
        limit: Int
    ): List<MessageEntity>

    /**
     * ACTIVE-UI bounded window STRICTLY NEWER than the canonical anchor
     * `(anchorDate, anchorSource, anchorProviderId)`, returned in canonical
     * ASCENDING order (the paint order the conversation LazyColumn uses).
     *
     * STRICTLY after, so this half and [windowBefore] never overlap and the
     * anchor row is painted exactly once. Same keyset/index/ACTIVE-UI contract
     * and the same `m` alias requirement as [windowBefore].
     */
    @Query(
        """
        SELECT * FROM messages m
        WHERE m.threadId = :threadId
          AND (m.date > :anchorDate
               OR (m.date = :anchorDate AND m.source > :anchorSource)
               OR (m.date = :anchorDate AND m.source = :anchorSource
                   AND m.providerId > :anchorProviderId))
          AND ${MessageCutoff.ACTIVE_MESSAGE_FILTER_SQL}
        ORDER BY m.date ASC, m.source ASC, m.providerId ASC
        LIMIT :limit
        """
    )
    suspend fun windowAfter(
        threadId: Long,
        anchorDate: Long,
        anchorSource: String,
        anchorProviderId: Long,
        limit: Int
    ): List<MessageEntity>

    /** Delete a single message by composite key. */
    @Query(
        """
        DELETE FROM messages
        WHERE source = :source AND providerId = :providerId
        """
    )
    suspend fun deleteBySourceAndId(source: String, providerId: Long)
}

/** Row shape for [MessageDao.technicalEvidenceOf] — diagnostics only, never message content. */
data class MessageTechnicalEvidence(
    val source: String,
    val providerId: Long,
    val threadId: Long,
    val type: Int,
    val date: Long,
    val dateSent: Long,
    val sendTransportState: String?,
    val sendFailureCode: String?,
    val sendResultCode: Int?,
    val sendRadioErrorCode: Int?,
    val sendStateUpdatedAt: Long,
    val deliveryEvidence: String?,
    val deliveryTpStatus: Int?,
    val deliveryResultCode: Int?,
    val deliveryCallbackAt: Long,
    val read: Boolean = false,
    val readStateChangedAt: Long = 0L,
    val readStateCause: String? = null
)

/** Row shape for [MessageDao.sendStateOf] — the app-owned send AND delivery evidence of one row. */
data class MessageSendStateRow(
    val sendTransportState: String?,
    val sendFailureCode: String?,
    val sendResultCode: Int?,
    val sendRadioErrorCode: Int?,
    val sendStateUpdatedAt: Long,
    val deliveryCallbackAt: Long,
    val deliveryTpStatus: Int?,
    val deliveryEvidence: String?,
    val deliveryResultCode: Int?,
    val deliveryEvidenceRank: Int,
    val read: Boolean,
    val readStateChangedAt: Long,
    val readStateCause: String?
)

/**
 * The ONE place that makes a mirror write safe for app-owned send state.
 *
 * ## The defect this exists for
 *
 * `messages` is a mirror of the Telephony provider, rebuilt with a full-column upsert. The durable
 * send verdict is app-owned — the provider has no such column — so every entity the sync path builds
 * carries the Kotlin default, and a blind `upsertAll` ERASES the real outcome of a message each time
 * the row is re-read. The visible result is a message that showed "Not sent" quietly returning to
 * "Sending…" after a background sync, with nothing in the logs to explain it.
 *
 * Reading the state and writing it back around the upsert is deliberately explicit rather than
 * clever: an `ON CONFLICT DO UPDATE` that merely omitted these columns would look equivalent, but the
 * sync path legitimately INSERTs new rows through the same statement, and that INSERT branch is
 * exactly where a wrong default would become permanent.
 */
object MessageSendStatePreserver {

    /**
     * Upserts [entities], carrying each existing row's app-owned send state forward.
     *
     * @return the number of rows whose app-owned state was carried forward.
     */
    suspend fun upsertPreservingSendState(
        dao: MessageDao,
        entities: List<MessageEntity>
    ): Int {
        if (entities.isEmpty()) return 0
        val preserved = entities.mapNotNull { entity ->
            val existing = dao.sendStateOf(entity.source, entity.providerId) ?: return@mapNotNull null
            entity to existing
        }
        dao.upsertAll(entities)
        for ((entity, state) in preserved) {
            // Read provenance travels with the READ value, not blindly: if the provider actually
            // changed read (or the row was auto-read), the entity carries the NEW cause/time and
            // must keep it. Otherwise a re-sync would overwrite the real provenance with the old
            // one even though nothing about the read state changed.
            val readChanged = state.read != entity.read
            dao.restoreSendState(
                source = entity.source,
                providerId = entity.providerId,
                state = state.sendTransportState,
                failureCode = state.sendFailureCode,
                resultCode = state.sendResultCode,
                radioErrorCode = state.sendRadioErrorCode,
                updatedAt = state.sendStateUpdatedAt,
                // The DELIVERY half travels with the transport half. A provider row is not
                // authoritative over either: neither the SENT verdict nor the carrier's own
                // TP-Status exists in the provider at all, so a re-sync that carried only the send
                // state forward would silently erase the evidence a user needs to explain a failure.
                deliveryCallbackAt = state.deliveryCallbackAt,
                deliveryTpStatus = state.deliveryTpStatus,
                deliveryEvidence = state.deliveryEvidence,
                deliveryResultCode = state.deliveryResultCode,
                deliveryEvidenceRank = state.deliveryEvidenceRank,
                // Read provenance is app-owned too. A mirror write carries provider `read`, so
                // without this the cause/time would be erased on the next sync and the details
                // screen would lose the answer to "why is this read?".
                readStateChangedAt = if (readChanged) entity.readStateChangedAt else state.readStateChangedAt,
                readStateCause = if (readChanged) entity.readStateCause else state.readStateCause
            )
        }
        return preserved.size
    }
}

/**
 * One conversation whose last message may still need its attention projection refreshed.
 *
 * The UI state travels with the id so [StaleProjectionPolicy] can decide staleness without a second
 * read of the same row.
 */
data class AttentionThreadRow(
    val threadId: Long,
    val lastMessageUiState: String?
)

@Dao
interface ConversationDao {

    @Query("SELECT * FROM conversations ORDER BY lastMessageDate DESC")
    fun observeAll(): Flow<List<ConversationEntity>>

    /**
     * The number of conversations whose stored badge disagrees with the message rows.
     *
     * The invariant is [ConversationEntity.unreadCount] == COUNT(messages WHERE threadId = c.threadId
     * AND read = 0 AND type = 1 AND ACTIVE). Used by diagnostics/reporting only; every projection
     * writer already derives the count from this same query.
     */
    @Query(
        "SELECT COUNT(*) FROM conversations c WHERE c.unreadCount != (" +
            "SELECT COUNT(*) FROM messages m WHERE m.threadId = c.threadId " +
            "AND m.read = 0 AND m.type = 1 AND ${MessageCutoff.ACTIVE_MESSAGE_FILTER_SQL})"
    )
    suspend fun unreadProjectionMismatchCount(): Int

    /** Threads whose last message is still an attention state, for the startup safety net. */
    @Query(
        "SELECT threadId, lastMessageUiState FROM conversations " +
            "WHERE lastMessageUiState IN ('SENDING','SEND_STATUS_UNKNOWN','NOT_SENT','NOT_DELIVERED','DELIVERY_UNKNOWN') " +
            "LIMIT 50"
    )
    suspend fun attentionThreads(): List<AttentionThreadRow>

    /**
     * ACTIVE-UI conversation list (v3.4.0 FEATURE 8, TRASH).
     *
     * `conversations` is a MATERIALIZED projection, so it can hold a row that the
     * ACTIVE-UI contract no longer exposes: a trashed conversation whose snapshot
     * is hidden by its tombstone, or a thread whose every message is individually
     * trashed. Home must never render such a row — not even for the instant
     * between a process restart and the next projection rebuild — so the predicate
     * lives in the QUERY, not only in the writer.
     *
     * The predicate is the ONE shared ACTIVE-UI rule ([MessageCutoff]), evaluated
     * per conversation with an indexed `EXISTS` on `messages.threadId`: a trashed
     * conversation with a genuinely NEWER message (or any surviving active
     * message) still lists, and a conversation with no visible message at all
     * cannot be listed by any reader of this query.
     *
     * RAW callers (sync/integrity/repair) keep using [observeAll] / [all] and
     * `MessageDao`'s RAW queries: the mirror must still see everything.
     */
    @Query(
        """
        SELECT c.* FROM conversations c
        WHERE EXISTS (
            SELECT 1 FROM messages m
            WHERE m.threadId = c.threadId
              AND ${MessageCutoff.ACTIVE_MESSAGE_FILTER_SQL}
        )
        ORDER BY c.lastMessageDate DESC
        """
    )
    fun observeAllActive(): Flow<List<ConversationEntity>>

    /** One-shot twin of [observeAllActive] (cold-start paint, cache snapshot). */
    @Query(
        """
        SELECT c.* FROM conversations c
        WHERE EXISTS (
            SELECT 1 FROM messages m
            WHERE m.threadId = c.threadId
              AND ${MessageCutoff.ACTIVE_MESSAGE_FILTER_SQL}
        )
        ORDER BY c.lastMessageDate DESC
        """
    )
    suspend fun allActive(): List<ConversationEntity>

    @Query("SELECT * FROM conversations WHERE threadId = :threadId")
    suspend fun byThread(threadId: Long): ConversationEntity?

    /** Exact first pass for external sms:/smsto: launches. */
    @Query(
        """
        SELECT * FROM conversations
        WHERE normalizedAddress = :normalizedAddress
        ORDER BY lastMessageDate DESC
        LIMIT 1
        """
    )
    suspend fun newestByNormalizedAddress(normalizedAddress: String): ConversationEntity?

    /**
     * Bounded country-code fallback. The caller still applies
     * ContactRepository.sameConversation to every candidate, so short codes
     * and coincidental partial matches never become a navigation target.
     */
    @Query(
        """
        SELECT * FROM conversations
        WHERE length(normalizedAddress) >= :minimumLength
          AND normalizedAddress LIKE '%' || :suffix
        ORDER BY lastMessageDate DESC
        LIMIT :limit
        """
    )
    suspend fun recentByAddressSuffix(
        suffix: String,
        minimumLength: Int,
        limit: Int
    ): List<ConversationEntity>

    @Query("SELECT * FROM conversations ORDER BY lastMessageDate DESC")
    suspend fun all(): List<ConversationEntity>

    @Upsert
    suspend fun upsert(conversation: ConversationEntity)

    /**
     * Sync-engine rebuild path: overwrites every projection field INCLUDING
     * pinned/archived (the coordinator passes the current repository state).
     */
    @Upsert
    suspend fun upsertFull(conversation: ConversationEntity)

    /**
     * The single write path for a conversation projection touched by an exact
     * mutation. TRUE upsert:
     *   - INSERT when the thread is brand-new (a first message just landed and
     *     Home has never seen this conversation — the realtime path must not
     *     depend on a later full rebuild to make it visible);
     *   - UPDATE on conflict — and critically ONLY the projected fields, so
     *     user-owned `pinned` / `archived` flags are never clobbered.
     */
    @Query(
        """
        INSERT INTO conversations (
            threadId, normalizedAddress, rawAddress, snippet, lastMessageDate, unreadCount,
            lastMessageType, pinned, archived, lastMessageUiState
        )
        VALUES (
            :threadId, :normalizedAddress, :rawAddress, :snippet, :lastMessageDate, :unreadCount,
            :lastMessageType, :pinnedOnInsert, :archivedOnInsert, :lastMessageUiState
        )
        ON CONFLICT(threadId) DO UPDATE SET
            normalizedAddress = excluded.normalizedAddress,
            rawAddress = excluded.rawAddress,
            snippet = CASE
                WHEN excluded.lastMessageDate >= conversations.lastMessageDate
                    THEN excluded.snippet
                ELSE conversations.snippet END,
            lastMessageDate = MAX(excluded.lastMessageDate, conversations.lastMessageDate),
            lastMessageType = CASE
                WHEN excluded.lastMessageDate >= conversations.lastMessageDate
                    THEN excluded.lastMessageType
                ELSE conversations.lastMessageType END,
            lastMessageUiState = CASE
                WHEN excluded.lastMessageDate >= conversations.lastMessageDate
                    THEN excluded.lastMessageUiState
                ELSE conversations.lastMessageUiState END,
            unreadCount = excluded.unreadCount
        """
    )
    suspend fun upsertPreservingFlags(
        threadId: Long,
        normalizedAddress: String,
        rawAddress: String,
        snippet: String,
        lastMessageDate: Long,
        unreadCount: Int,
        /**
         * SQLite requires a value for every NOT NULL column without a DEFAULT.
         * The shipped conversations schema declares pinned/archived NOT NULL
         * with NO default, so omitting them here fails the whole INSERT with
         * "NOT NULL constraint failed: conversations.pinned" — which is exactly
         * the realtime path that must make a new conversation visible at once.
         * These are INSERT-only: the ON CONFLICT branch never touches them, so
         * user-owned state survives every subsequent upsert.
         */
        pinnedOnInsert: Boolean,
        archivedOnInsert: Boolean,
        lastMessageType: Int = 1,
        /**
         * The newest message's app-owned UI state, or null when it needs no attention.
         *
         * Advanced with the snippet and under the SAME `lastMessageDate` guard, because it is a
         * MESSAGE-OWNED field describing the newest message. If it were written unconditionally, an
         * older failure badge would overwrite a newer success; if it were never advanced, a recovered
         * conversation would keep showing "Not sent" for ever.
         */
        lastMessageUiState: String? = null
    )

    /**
     * AUTHORITATIVE projection replace for every REBUILD path (exact delete,
     * thread repair, integrity repair).
     *
     * [upsertPreservingFlags] is deliberately MONOTONIC (lastMessageDate =
     * MAX(excluded, existing)) because that is correct for the realtime insert
     * fast path: a new message may only advance a conversation. It is WRONG for a
     * rebuild, because deleting the newest message must be able to roll the
     * conversation BACKWARDS:
     *
     *   projection = C @ 12:00 ; delete C ; remaining newest = B @ 11:00
     *   MAX(11:00, 12:00) keeps 12:00 and the deleted snippet stays on Home.
     *
     * This variant writes snippet / lastMessageDate / lastMessageType
     * unconditionally, and still never touches the user-owned pinned / archived
     * flags.
     */
    @Query(
        """
        INSERT INTO conversations (
            threadId, normalizedAddress, rawAddress, snippet, lastMessageDate, unreadCount,
            lastMessageType, pinned, archived, lastMessageUiState
        )
        VALUES (
            :threadId, :normalizedAddress, :rawAddress, :snippet, :lastMessageDate, :unreadCount,
            :lastMessageType, :pinnedOnInsert, :archivedOnInsert, :lastMessageUiState
        )
        ON CONFLICT(threadId) DO UPDATE SET
            normalizedAddress = excluded.normalizedAddress,
            rawAddress = excluded.rawAddress,
            snippet = excluded.snippet,
            lastMessageDate = excluded.lastMessageDate,
            lastMessageType = excluded.lastMessageType,
            lastMessageUiState = excluded.lastMessageUiState,
            unreadCount = excluded.unreadCount
        """
    )
    suspend fun replaceProjectionPreservingFlags(
        threadId: Long,
        normalizedAddress: String,
        rawAddress: String,
        snippet: String,
        lastMessageDate: Long,
        unreadCount: Int,
        /** See [upsertPreservingFlags]: NOT NULL, no SQL default, insert-only. */
        pinnedOnInsert: Boolean,
        archivedOnInsert: Boolean,
        lastMessageType: Int = 1,
        /**
         * Recomputed unconditionally here, exactly like the snippet.
         *
         * This is the REBUILD path, whose whole purpose is that a projection may move BACKWARDS when
         * the newest message is deleted. Carrying a failure badge forward through a rebuild would leave
         * "Not sent" attached to a conversation whose failing message no longer exists.
         */
        lastMessageUiState: String? = null
    )

    @Query("UPDATE conversations SET unreadCount = 0 WHERE threadId = :threadId")
    suspend fun markRead(threadId: Long)

    /**
     * Sets a conversation's unread counter to an EXACT value.
     *
     * Used after a BOUNDED read, where the truthful count is "unread incoming messages still inside the
     * mirror", not 0. [markRead] is only correct when the read was unbounded — an explicit user action or
     * an authenticated remote command — because only then is every message in the thread read.
     */
    @Query("UPDATE conversations SET unreadCount = :unreadCount WHERE threadId = :threadId")
    suspend fun setUnreadCount(threadId: Long, unreadCount: Int)

    /**
     * Clears every conversation's unread counter in one statement.
     *
     * Pairs with MessageDao.markAllRead inside ONE coordinator transaction, so the
     * message flags and the projection cannot diverge.
     */
    @Query("UPDATE conversations SET unreadCount = 0 WHERE unreadCount != 0")
    suspend fun markAllRead()

    /**
     * Unread incoming messages across every conversation the ACTIVE-UI contract still shows.
     *
     * Feeds the Messages tab badge, so it mirrors [observeAllActive]: an archived conversation and
     * a thread whose only unread rows are trashed are both invisible on Home and must not be
     * counted here either.
     */
    @Query(
        """
        SELECT COALESCE(SUM(c.unreadCount), 0) FROM conversations c
        WHERE c.archived = 0
          AND NOT EXISTS (
            SELECT 1 FROM conversation_preferences p
            WHERE p.threadId = c.threadId AND p.spam = 1
          )
          AND NOT EXISTS (
            SELECT 1 FROM conversation_preferences pOverride
            WHERE pOverride.threadId = c.threadId AND pOverride.categoryOverride = 'SPAM'
          )
          AND NOT EXISTS (
            SELECT 1 FROM conversation_classification cc
            WHERE cc.threadId = c.threadId AND cc.category = 'SPAM'
              AND NOT EXISTS (
                SELECT 1 FROM conversation_preferences p2
                WHERE p2.threadId = c.threadId
                  AND p2.categoryOverride IS NOT NULL
                  AND p2.categoryOverride != 'SPAM'
              )
          )
          AND EXISTS (
            SELECT 1 FROM messages m
            WHERE m.threadId = c.threadId
              AND ${MessageCutoff.ACTIVE_MESSAGE_FILTER_SQL}
          )
        """
    )
    fun observeUnreadTotal(): Flow<Int>

    @Query("UPDATE conversations SET archived = :archived WHERE threadId = :threadId")
    suspend fun setArchived(threadId: Long, archived: Boolean)

    @Query("UPDATE conversations SET pinned = :pinned WHERE threadId = :threadId")
    suspend fun setPinned(threadId: Long, pinned: Boolean)

    @Query("DELETE FROM conversations WHERE threadId = :threadId")
    suspend fun delete(threadId: Long)
}

@Dao
interface SyncStateDao {

    @Query("SELECT * FROM sync_state WHERE source = :source")
    suspend fun forSource(source: String): SyncStateEntity?

    @Upsert
    suspend fun upsert(state: SyncStateEntity)

    // ── Targeted watermark updates ─────────────────────────────────────────
    // NEVER read-modify-write the whole entity inside the backfill loop: a
    // stale copy written back at the end stomps every cursor advanced during
    // the run (the v2.6.2 bug). Each update touches exactly one field group.

    @Query(
        "UPDATE sync_state SET newestDate = :date, newestId = :id, " +
            "lastReconcileAt = :now WHERE source = :source " +
            "AND (newestDate < :date OR (newestDate = :date AND newestId < :id))"
    )
    suspend fun advanceNewest(source: String, date: Long, id: Long, now: Long)

    @Query(
        "UPDATE sync_state SET oldestDate = :date, oldestId = :id, " +
            "lastReconcileAt = :now WHERE source = :source " +
            "AND (oldestDate > :date OR (oldestDate = :date AND oldestId > :id))"
    )
    suspend fun advanceOldest(source: String, date: Long, id: Long, now: Long)

    /** Set ONLY after the conversations projection has been rebuilt. */
    @Query("UPDATE sync_state SET initialWindowReady = 1, lastReconcileAt = :now WHERE source = :source")
    suspend fun markInitialWindowReady(source: String, now: Long)

    @Query(
        "UPDATE sync_state SET historyBackfillComplete = 1, lastReconcileAt = :now WHERE source = :source"
    )
    suspend fun markHistoryComplete(source: String, now: Long)

    @Query("UPDATE sync_state SET lastReconcileAt = :now WHERE source = :source")
    suspend fun touchReconcile(source: String, now: Long)
}

/**
 * Durable exact-repair queue. See [ProviderRepairEntity] for the invariants.
 *
 * Every mutation is scoped by generation so that two workers, or one worker and
 * a newer provider event, can never corrupt each other.
 */
@Dao
interface ProviderRepairDao {

    /**
     * Records work for an exact provider identity, or bumps its generation.
     *
     * Unbounded by design: a correctness queue must never evict.
     */
    @Query(
        "INSERT INTO provider_repair_queue " +
            "(source, providerId, generation, state, attempts, nextRetryAt, leaseUntil, " +
            "lastFailureReason, createdAt, updatedAt, intent, intentSince) " +
            "VALUES (:source, :providerId, 1, 'PENDING', 0, :now, 0, '', :now, :now, " +
            ":intent, :now) " +
            "ON CONFLICT(source, providerId) DO UPDATE SET " +
            "generation = provider_repair_queue.generation + 1, " +
            "state = 'PENDING', attempts = 0, nextRetryAt = :now, leaseUntil = 0, " +
            "updatedAt = :now, intent = :intent, intentSince = :now, absenceCount = 0"
    )
    suspend fun enqueue(source: String, providerId: Long, now: Long, intent: String)

    /**
     * Re-arms the row under a DIFFERENT intent with a NEW generation.
     *
     * The absence-maturity policy needs this: a matured EXPECT_EXISTS or
     * REFRESH_STATUS absence must never delete, so it is converted into a fresh
     * VERIFY_DELETE_CANDIDATE generation, which requires its own independent
     * successful absence read before any delete. Scoped to the generation the
     * caller claimed, so a newer intent is never overwritten.
     */
    @Query(
        "UPDATE provider_repair_queue SET generation = generation + 1, " +
            "intent = :intent, intentSince = :now, state = 'PENDING', attempts = 0, " +
            "absenceCount = 0, nextRetryAt = :now, leaseUntil = 0, updatedAt = :now " +
            "WHERE source = :source AND providerId = :providerId " +
            "AND generation = :generation"
    )
    suspend fun rearm(
        source: String,
        providerId: Long,
        generation: Long,
        intent: String,
        now: Long
    ): Int

    /**
     * Records ONE successful provider-absence observation.
     *
     * Generation- and lease-scoped: an older worker cannot contribute evidence to
     * a newer generation, and a row that is not currently IN_FLIGHT cannot be
     * credited. Returns the number of rows updated, so the caller can tell whether
     * its observation actually counted.
     */
    @Query(
        "UPDATE provider_repair_queue SET absenceCount = absenceCount + 1, " +
            "updatedAt = :now WHERE source = :source AND providerId = :providerId " +
            "AND generation = :generation AND state = 'IN_FLIGHT'"
    )
    suspend fun recordAbsence(source: String, providerId: Long, generation: Long, now: Long): Int

    /** Earliest retry among rows nobody currently owns - the timer wake time. */
    @Query("SELECT MIN(nextRetryAt) FROM provider_repair_queue WHERE state != 'IN_FLIGHT'")
    suspend fun minPendingRetryAt(): Long?

    /** Earliest lease expiry, so a crashed owner is recovered without an event. */
    @Query("SELECT MIN(leaseUntil) FROM provider_repair_queue WHERE state = 'IN_FLIGHT'")
    suspend fun minLeaseUntil(): Long?

    @Query("SELECT COUNT(*) FROM provider_repair_queue")
    suspend fun count(): Int

    /** Non-claiming observation of due work. Claiming is separate (see [claim]). */
    @Query(
        "SELECT * FROM provider_repair_queue " +
            "WHERE state != 'IN_FLIGHT' AND nextRetryAt <= :now " +
            "ORDER BY nextRetryAt ASC LIMIT :limit"
    )
    suspend fun due(now: Long, limit: Int): List<ProviderRepairEntity>

    /**
     * Claims ONE row. Returns the number of rows updated.
     *
     * 0 means somebody else owns it, or a NEWER generation already replaced it:
     * in both cases this worker must do nothing at all.
     */
    @Query(
        "UPDATE provider_repair_queue SET state = 'IN_FLIGHT', leaseUntil = :leaseUntil, " +
            "updatedAt = :now WHERE source = :source AND providerId = :providerId " +
            "AND generation = :generation AND state != 'IN_FLIGHT'"
    )
    suspend fun claim(
        source: String,
        providerId: Long,
        generation: Long,
        leaseUntil: Long,
        now: Long
    ): Int

    /**
     * Is this worker still the owner of the generation it claimed?
     *
     * Checked immediately before a destructive mutation so that a read which has
     * been superseded by a newer provider event cannot delete a row.
     */
    @Query(
        "SELECT COUNT(*) FROM provider_repair_queue WHERE source = :source " +
            "AND providerId = :providerId AND generation = :generation " +
            "AND state = 'IN_FLIGHT'"
    )
    suspend fun stillOwned(source: String, providerId: Long, generation: Long): Int

    /** Success: the work is DONE. Scoped to the claimed generation. */
    @Query(
        "DELETE FROM provider_repair_queue WHERE source = :source " +
            "AND providerId = :providerId AND generation = :generation"
    )
    suspend fun ack(source: String, providerId: Long, generation: Long): Int

    /** Failure: keep the work, schedule a capped retry. Never dropped. */
    @Query(
        "UPDATE provider_repair_queue SET state = 'BACKOFF', attempts = attempts + 1, " +
            "nextRetryAt = :nextRetryAt, leaseUntil = 0, lastFailureReason = :reason, " +
            "updatedAt = :now WHERE source = :source AND providerId = :providerId " +
            "AND generation = :generation"
    )
    suspend fun nack(
        source: String,
        providerId: Long,
        generation: Long,
        nextRetryAt: Long,
        reason: String,
        now: Long
    ): Int

    /**
     * Crash recovery: a lease that expired means the owner died. The row goes
     * back to PENDING and becomes due immediately.
     *
     * Never touches the generation: the work itself is still the newest known
     * work for that identity.
     */
    @Query(
        "UPDATE provider_repair_queue SET state = 'PENDING', nextRetryAt = 0, " +
            "leaseUntil = 0, updatedAt = :now " +
            "WHERE state = 'IN_FLIGHT' AND leaseUntil <= :now"
    )
    suspend fun reclaimExpiredLeases(now: Long): Int

    /** Diagnostics: bounded snapshot, never used for a correctness decision. */
    @Query("SELECT * FROM provider_repair_queue ORDER BY nextRetryAt ASC LIMIT :limit")
    suspend fun snapshot(limit: Int): List<ProviderRepairEntity>

    @Query("SELECT COALESCE(SUM(attempts), 0) FROM provider_repair_queue")
    suspend fun totalAttempts(): Int
}

@Dao
interface IntegrityAuditDao {
    @Query("SELECT * FROM integrity_audit_state WHERE source = :source AND direction = :direction LIMIT 1")
    suspend fun get(source: String, direction: String): IntegrityAuditStateEntity?

    @Upsert
    suspend fun upsert(state: IntegrityAuditStateEntity)

    @Query("SELECT * FROM integrity_audit_state")
    suspend fun all(): List<IntegrityAuditStateEntity>
}

/** Per-thread aggregate over the full-text index. */
data class ThreadHit(
    val threadId: Long,
    val matchCount: Int,
    val latestDate: Long
)

@Dao
interface MessageFtsDao {

    /**
     * Thread-level hits for a MATCH query, newest conversation first.
     * Runs entirely inside the FTS index + a rowid join — no full table scan.
     */
    @Query(
        """
        SELECT m.threadId AS threadId, COUNT(*) AS matchCount, MAX(m.date) AS latestDate
        FROM messages_fts
        JOIN messages m ON m.rowid = messages_fts.docid
        WHERE messages_fts MATCH :query
        GROUP BY m.threadId
        ORDER BY latestDate DESC
        LIMIT :limit
        """
    )
    suspend fun threadHits(query: String, limit: Int): List<ThreadHit>

    /** Total matching messages (for "N results" labeling). */
    @Query("SELECT COUNT(*) FROM messages_fts WHERE messages_fts MATCH :query")
    suspend fun countMatches(query: String): Int

    /**
     * IN-CONVERSATION SEARCH (v3.4.0).
     *
     * Reuses the SAME `messages_fts` index — NO second FTS index. The per-thread
     * pin (`m.threadId = :threadId`) is what bounds a 100K-message conversation,
     * and trashed rows (individually, or hidden by a thread tombstone) are
     * excluded so search never resurfaces deleted history.
     *
     * OFFSET here is bounded by the number of MATCHING rows actually paged
     * through (the FTS index answers the MATCH first, then the join), not by
     * the size of the thread: a 100K-message conversation whose query matches
     * 40 rows costs 40. Jump-to-message never pages at all — it resolves the
     * exact row and reads a bounded keyset window (MessageDao.windowBefore /
     * windowAfter).
     */
    @Query(
        """
        SELECT m.source AS source, m.providerId AS providerId, m.threadId AS threadId,
               m.body AS body, m.date AS date
        FROM messages_fts
        JOIN messages m ON messages_fts.docid = m.rowid
        WHERE messages_fts MATCH :match
          AND m.threadId = :threadId
          AND NOT EXISTS (
              SELECT 1 FROM message_user_state us
              WHERE us.source = m.source
                AND us.providerId = m.providerId
                AND us.trashedAt > 0
          )
          AND NOT EXISTS (
              SELECT 1 FROM trashed_threads t
              WHERE t.threadId = m.threadId AND ${MessageCutoff.HIDDEN_BY_TOMBSTONE_SQL}
          )
        ORDER BY m.date DESC, m.source DESC, m.providerId DESC
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun searchThread(
        threadId: Long,
        match: String,
        limit: Int,
        offset: Int
    ): List<ConversationSearchHit>

    /** Total in-conversation matches, for the "3 of 14" counter. */
    @Query(
        """
        SELECT COUNT(*)
        FROM messages_fts
        JOIN messages m ON messages_fts.docid = m.rowid
        WHERE messages_fts MATCH :match
          AND m.threadId = :threadId
          AND NOT EXISTS (
              SELECT 1 FROM message_user_state us
              WHERE us.source = m.source
                AND us.providerId = m.providerId
                AND us.trashedAt > 0
          )
          AND NOT EXISTS (
              SELECT 1 FROM trashed_threads t
              WHERE t.threadId = m.threadId AND ${MessageCutoff.HIDDEN_BY_TOMBSTONE_SQL}
          )
        """
    )
    suspend fun countThreadMatches(threadId: Long, match: String): Int
}

/** In-conversation search result (v3.4.0 FEATURE 1). */
data class ConversationSearchHit(
    val source: String,
    val providerId: Long,
    val threadId: Long,
    val body: String,
    val date: Long
)
