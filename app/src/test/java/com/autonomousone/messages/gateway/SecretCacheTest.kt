package com.autonomousone.messages.gateway

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SecretCacheTest {

    @Test
    fun `a save is seen by a holder that already read the old value`() {
        val cache = SecretCache()
        assertEquals("old", cache.get("key") { "old" })

        cache.set("key", "new")

        assertEquals("new", cache.get("key") { "old" })
    }

    @Test
    fun `a save that lands while the old value is loading is not overwritten`() {
        val cache = SecretCache()

        val read = cache.get("key") {
            cache.set("key", "new")
            "old"
        }

        assertEquals("new", read)
        assertEquals("new", cache.get("key") { "old" })
    }

    @Test
    fun `a missing value is not cached and a removed one is reloaded`() {
        val cache = SecretCache()
        assertNull(cache.get("key") { null })
        assertEquals("first", cache.get("key") { "first" })

        cache.remove("key")

        assertEquals("second", cache.get("key") { "second" })
    }

    /** The regression: the cache must be process-wide, never a field of one preferences instance. */
    @Test
    fun `gateway preferences keep one secret cache for the whole process`() {
        val source = java.io.File(
            "src/main/java/com/autonomousone/messages/gateway/GatewayPreferences.kt"
        ).readText()
        val companion = source.substringAfter("companion object {")
        val beforeCompanion = source.substringBefore("companion object {")

        assert("val secrets = SecretCache()" in companion)
        assert("SecretCache()" !in beforeCompanion)
        assert(!Regex("@Volatile\\s+private\\s+var\\s+_").containsMatchIn(source))
    }
}
