package com.autonomousone.messages.gateway

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.room.withTransaction
import com.autonomousone.messages.data.GatewayEventFactory
import com.autonomousone.messages.data.GatewayEventOutboxEntity
import com.autonomousone.messages.data.MessagesDatabase
import com.autonomousone.messages.repository.ContactRepository
import com.autonomousone.messages.security.ConversationKeyRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID

/** Publishes the phone contact book as opaque CONTACTS events. */
class ContactsSyncPublisher(
    private val context: Context,
    private val prefs: GatewayPreferences,
    private val scope: CoroutineScope,
) {
    companion object {
        const val CONTACTS_AGGREGATE = "contacts"
        const val CONTACTS_CAPABILITY = "CONTACTS_READ"
        const val SNAPSHOT = "CONTACTS_SNAPSHOT"
        const val CHANGED = "CONTACTS_CHANGED"
        const val MAX_CONTACTS_PER_EVENT = 100

        /**
         * What one event's JSON may weigh. Encrypted, it grows by a third (base64, plus the
         * escaping of "/") and by the envelope around it, and must stay under the 64 KiB that
         * [com.autonomousone.messages.security.EventCryptoPolicy] accepts for content.
         */
        internal const val MAX_PAYLOAD_BYTES = 45 * 1024

        /** The payload's own fields around the two lists. */
        private const val PAYLOAD_FIELDS_BYTES = 256

        /**
         * One event's plain outbox row. Contacts, with their photos, go in the background group:
         * messages and statuses are never kept waiting behind them. They rank with the history rows,
         * in queue order: anything ranked after those could wait as long as the history upload.
         */
        internal fun row(eventId: String, type: String, payload: JSONObject): GatewayEventOutboxEntity =
            GatewayEventFactory.outboxRow(
                eventUuid = eventId,
                eventType = type,
                conversationId = CONTACTS_AGGREGATE,
                payloadJson = payload.toString(),
                source = GatewayEventOutboxEntity.SOURCE_RECONCILIATION,
            ).copy(priority = GatewayEventOutboxEntity.PRIORITY_BACKFILL)

        /** At most [MAX_CONTACTS_PER_EVENT] items and, unless one alone is larger, [maxBytes]. */
        internal fun <T> chunks(
            items: List<T>,
            maxBytes: Int = Int.MAX_VALUE,
            sizeOf: (T) -> Int = { 0 },
        ): List<List<T>> {
            val pages = mutableListOf<MutableList<T>>(mutableListOf())
            var bytes = 0
            for (item in items) {
                val size = sizeOf(item)
                val page = pages.last()
                if (page.size == MAX_CONTACTS_PER_EVENT || (page.isNotEmpty() && size > maxBytes - bytes)) {
                    pages.add(mutableListOf())
                    bytes = 0
                }
                pages.last().add(item)
                bytes += size
            }
            return pages
        }

        /**
         * The event payloads of one publication, numbered as readers expect them. Deleted numbers
         * go first. A contact too large for any event loses its thumbnail, and if it still does not
         * fit it is left out, so that the others arrive.
         */
        internal fun payloads(
            type: String,
            snapshotId: String,
            contacts: List<JSONObject>,
            deleted: List<String>,
        ): List<JSONObject> {
            val room = MAX_PAYLOAD_BYTES - PAYLOAD_FIELDS_BYTES
            // One byte more than the item, for the comma that follows it.
            fun size(item: Any) =
                (if (item is String) JSONObject.quote(item) else item.toString()).toByteArray().size + 1
            val fitting = contacts.mapNotNull { contact ->
                if (size(contact) <= room) return@mapNotNull contact
                JSONObject(contact.toString()).put("photoThumbBase64", JSONObject.NULL).takeIf { size(it) <= room }
            }
            val pages = chunks<Any>(deleted + fitting, room, ::size)
            return pages.mapIndexed { index, page ->
                JSONObject()
                    .put("snapshotId", snapshotId)
                    .put("chunkIndex", index)
                    .put("chunkCount", pages.size)
                    .put("replaceAll", type == SNAPSHOT)
                    .put("contacts", JSONArray(page.filterIsInstance<JSONObject>()))
                    .put("deleted", JSONArray(page.filterIsInstance<String>()))
            }
        }
    }

    private data class ContactRecord(
        val normalizedPhone: String,
        val displayName: String,
        val starred: Boolean,
        val photoThumbBase64: String?,
        val lastUpdateMs: Long,
    ) {
        fun json(): JSONObject = JSONObject()
            .put("normalizedPhone", normalizedPhone)
            .put("displayName", displayName)
            .put("starred", starred)
            .put("photoThumbBase64", photoThumbBase64 ?: JSONObject.NULL)
            .put("lastUpdateMs", lastUpdateMs)
    }

    private val db = MessagesDatabase.get(context.applicationContext)
    private val messagingPrefs =
        com.autonomousone.messages.messaging.MessagingPreferences(context.applicationContext)
    private var job: Job? = null
    private var debounce: Job? = null
    private var previous = emptyMap<String, ContactRecord>()
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            ContactRepository.clearCache()
            debounce?.cancel()
            debounce = scope.launch {
                delay(5_000)
                publishChanges()
            }
        }
    }

    fun start() {
        if (job?.isActive == true) return
        context.contentResolver.registerContentObserver(
            ContactsContract.Contacts.CONTENT_URI, true, observer
        )
        job = scope.launch {
            while (isActive && (!prefs.isEnabled || !prefs.identityRegistered || !hasPermission())) delay(5_000)
            if (isActive) publishSnapshot()
        }
    }

    fun stop() {
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
        debounce?.cancel()
        job?.cancel()
        job = null
    }

    private suspend fun publishSnapshot() {
        val contacts = readContacts().associateBy { it.normalizedPhone }
        previous = contacts
        publish(SNAPSHOT, contacts.values.toList(), emptyList())
    }

    private suspend fun publishChanges() {
        if (!prefs.isEnabled || !prefs.identityRegistered || !hasPermission()) return
        val current = readContacts().associateBy { it.normalizedPhone }
        val upserts = current.values.filter { previous[it.normalizedPhone] != it }
        val deleted = previous.keys.filterNot(current::containsKey)
        previous = current
        if (upserts.isNotEmpty() || deleted.isNotEmpty()) publish(CHANGED, upserts, deleted)
    }

    private suspend fun publish(type: String, contacts: List<ContactRecord>, deleted: List<String>) {
        val snapshotId = UUID.randomUUID().toString()
        val pages = payloads(type, snapshotId, contacts.map { it.json() }, deleted)
        pages.forEachIndexed { index, payload ->
            val eventId = UUID.nameUUIDFromBytes("contacts:$type:$snapshotId:$index".toByteArray()).toString()
            db.withTransaction {
                val encrypted = ConversationKeyRepository(db).encrypt(
                    row(eventId, type, payload), CONTACTS_CAPABILITY
                )
                db.gatewayEventOutboxDao().insertOrIgnore(encrypted)
            }
        }
        Log.i("CONTACTS_SYNC", "SYNC_REPORT type=$type contacts=${contacts.size} deleted=${deleted.size} chunks=${pages.size}")
    }

    private fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    private fun readContacts(): List<ContactRecord> {
        val rows = LinkedHashMap<String, ContactRecord>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.STARRED,
            ContactsContract.CommonDataKinds.Phone.CONTACT_LAST_UPDATED_TIMESTAMP,
            ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI,
        )
        runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI, projection, null, null, null
            )?.use { cursor ->
                val name = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val number = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val starred = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.STARRED)
                val updated = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_LAST_UPDATED_TIMESTAMP)
                val photo = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI)
                while (cursor.moveToNext()) {
                    val normalized = ContactRepository.normalizePhone(cursor.getString(number) ?: "")
                    if (normalized.isBlank()) continue
                    // "Hide from web" is a contact-level decision too: the excluded number is never
                    // part of a snapshot, and publishChanges() reports it as deleted to GMweb.
                    if (messagingPrefs.isHiddenFromWebAddress(normalized)) continue
                    val photoUri = cursor.getString(photo)
                    rows[normalized] = ContactRecord(
                        normalizedPhone = normalized,
                        displayName = cursor.getString(name)?.trim().orEmpty().ifBlank { normalized },
                        starred = cursor.getInt(starred) != 0,
                        photoThumbBase64 = readThumbnail(photoUri),
                        lastUpdateMs = cursor.getLong(updated),
                    )
                }
            }
        }.onFailure { Log.w("CONTACTS_SYNC", "contact query failed", it) }
        return rows.values.toList()
    }

    /** 3 KiB raw remains below the 4 KiB encoded contract. */
    private fun readThumbnail(value: String?): String? {
        if (value.isNullOrBlank()) return null
        return runCatching {
            context.contentResolver.openInputStream(Uri.parse(value))?.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(1024)
                while (output.size() <= 3 * 1024) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                }
                val bytes = output.toByteArray()
                if (bytes.size > 3 * 1024) null else Base64.encodeToString(bytes, Base64.NO_WRAP)
            }
        }.getOrNull()
    }
}
