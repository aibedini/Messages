package com.autonomousone.messages.companion.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Database(
    entities = [
        MirrorConversation::class, MirrorMessage::class, MirrorContact::class,
        MirrorKey::class, MirrorOutbox::class, MirrorMeta::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class PhoneMirrorDatabase : RoomDatabase() {
    abstract fun dao(): PhoneMirrorDao

    /** Unlink: every row goes, then the freed pages and the write-ahead log that still hold text. */
    suspend fun erase() {
        dao().wipe(MirrorKeyStore(dao(), SecureStoreKeyWrapper()))
        withContext(Dispatchers.IO) {
            runCatching {
                openHelper.writableDatabase.execSQL("VACUUM")
                openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
            }
        }
    }

    companion object {
        private const val NAME = "phone_mirror.db"

        @Volatile private var instance: PhoneMirrorDatabase? = null

        /** The process's one instance, so observers see every writer. */
        fun get(context: Context): PhoneMirrorDatabase =
            instance ?: synchronized(this) { instance ?: build(context).also { instance = it } }

        /**
         * No destructive fallback: the outbox holds messages the user typed and the phone has not
         * sent yet, so a later version must ship a Migration.
         */
        fun build(context: Context): PhoneMirrorDatabase =
            Room.databaseBuilder(context.applicationContext, PhoneMirrorDatabase::class.java, NAME).build()
    }
}
