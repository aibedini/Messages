package com.autonomousone.messages.companion.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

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

    companion object {
        private const val NAME = "phone_mirror.db"

        /**
         * No destructive fallback: the outbox holds messages the user typed and the phone has not
         * sent yet, so a later version must ship a Migration.
         */
        fun build(context: Context): PhoneMirrorDatabase =
            Room.databaseBuilder(context.applicationContext, PhoneMirrorDatabase::class.java, NAME).build()
    }
}
