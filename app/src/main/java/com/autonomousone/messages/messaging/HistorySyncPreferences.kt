package com.autonomousone.messages.messaging

import android.content.Context

/**
 * Durable, non-secret progress of the v0.50 complete-history upload.
 *
 * The cursor is the highest SMS provider `_ID` that was fully processed, so an
 * interrupted run resumes exactly where it stopped next time the settings screen
 * (or the one-time post-provision attempt) runs the uploader. A completed run is
 * restarted from the head deliberately: the server's fingerprint dedupe makes a
 * replay harmless and the user asked for a full sync.
 *
 * Nothing here contains a message body, a phone number or a secret.
 */
data class HistorySyncState(
    val cursor: Long = 0L,
    val processed: Long = 0L,
    val stored: Long = 0L,
    val duplicates: Long = 0L,
    val skipped: Long = 0L,
    val invalid: Long = 0L,
    val batches: Long = 0L,
    val complete: Boolean = false,
    /** True once the one-time automatic attempt after live provisioning ran. */
    val autoAttempted: Boolean = false,
    val updatedAt: Long = 0L,
)

class HistorySyncPreferences(context: Context) {

    private val prefs =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    companion object {
        private const val PREF_NAME = "ai_history_sync_prefs"
        private const val KEY_CURSOR = "history_cursor"
        private const val KEY_PROCESSED = "history_processed"
        private const val KEY_STORED = "history_stored"
        private const val KEY_DUPLICATES = "history_duplicates"
        private const val KEY_SKIPPED = "history_skipped"
        private const val KEY_INVALID = "history_invalid"
        private const val KEY_BATCHES = "history_batches"
        private const val KEY_COMPLETE = "history_complete"
        private const val KEY_AUTO_ATTEMPTED = "history_auto_attempted"
        private const val KEY_UPDATED_AT = "history_updated_at"
    }

    fun state(): HistorySyncState = HistorySyncState(
        cursor = prefs.getLong(KEY_CURSOR, 0L),
        processed = prefs.getLong(KEY_PROCESSED, 0L),
        stored = prefs.getLong(KEY_STORED, 0L),
        duplicates = prefs.getLong(KEY_DUPLICATES, 0L),
        skipped = prefs.getLong(KEY_SKIPPED, 0L),
        invalid = prefs.getLong(KEY_INVALID, 0L),
        batches = prefs.getLong(KEY_BATCHES, 0L),
        complete = prefs.getBoolean(KEY_COMPLETE, false),
        autoAttempted = prefs.getBoolean(KEY_AUTO_ATTEMPTED, false),
        updatedAt = prefs.getLong(KEY_UPDATED_AT, 0L),
    )

    /** Persists a snapshot and returns it with the refreshed timestamp. */
    fun save(state: HistorySyncState): HistorySyncState {
        val stamped = state.copy(updatedAt = System.currentTimeMillis())
        prefs.edit()
            .putLong(KEY_CURSOR, stamped.cursor)
            .putLong(KEY_PROCESSED, stamped.processed)
            .putLong(KEY_STORED, stamped.stored)
            .putLong(KEY_DUPLICATES, stamped.duplicates)
            .putLong(KEY_SKIPPED, stamped.skipped)
            .putLong(KEY_INVALID, stamped.invalid)
            .putLong(KEY_BATCHES, stamped.batches)
            .putBoolean(KEY_COMPLETE, stamped.complete)
            .putBoolean(KEY_AUTO_ATTEMPTED, stamped.autoAttempted)
            .putLong(KEY_UPDATED_AT, stamped.updatedAt)
            .apply()
        return stamped
    }

    /**
     * Marks the one-time post-provisioning attempt as consumed BEFORE the upload
     * starts, so a failed attempt can never loop the automatically triggered run.
     * The manual button remains available and resumes from the durable cursor.
     */
    fun markAutoAttempted(): HistorySyncState = save(state().copy(autoAttempted = true))
}
