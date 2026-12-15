package com.autonomousone.messages

import com.autonomousone.messages.classification.SpamHeuristicRescan
import com.autonomousone.messages.messaging.SpamHeuristics
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * MSG-GA-002 — the one-time reclassification trigger for a spam-heuristic upgrade.
 *
 * Existing classifications were produced by whatever heuristic version was installed when each
 * message was classified, and Home filters on that stored projection. Without a rescan, an upgraded
 * user's existing Filimo/Tapsi campaigns would stay in the Inbox forever.
 *
 * The pure orchestration is pinned here (version transitions, failure retry semantics, no-op on a
 * current version). The Android wiring is pinned by source guards, because the property that
 * matters most is structural: the rescan must run OFF the main thread, and its clear must delete
 * ONLY the two derived classification tables — never provider messages, manual spam flags, category
 * overrides, blocks or AI grants.
 */
class SpamHeuristicRescanTest {

    // ── Fakes ───────────────────────────────────────────────────────────────

    private var stored: Int? = null
    private var clearCalls = 0
    private var reindexCalls = 0
    private var written: Int? = null
    private var clearResult = true
    private var clearThrows = false
    private var reindexThrows = false
    private var writeThrows = false
    private val events = mutableListOf<String>()

    private fun rescan(current: Int = SpamHeuristics.ALGORITHM_VERSION) = SpamHeuristicRescan(
        readStoredVersion = { stored },
        writeStoredVersion = {
            if (writeThrows) throw IllegalStateException("preferences unavailable")
            written = it
            stored = it
        },
        clearClassifications = {
            if (clearThrows) throw IllegalStateException("database unavailable")
            clearCalls++
            clearResult
        },
        enqueueReindex = {
            if (reindexThrows) throw IllegalStateException("work manager unavailable")
            reindexCalls++
        },
        currentVersion = current,
        onEvent = { events += it },
    )

    private fun runOnce(current: Int = SpamHeuristics.ALGORITHM_VERSION): SpamHeuristicRescan.Outcome =
        runBlocking { rescan(current).run() }

    // ── Version transitions ─────────────────────────────────────────────────

    @Test
    fun `an upgraded install with no stored version is rescanned exactly once`() {
        // Installs that predate the version key have no recorded algorithm version: treat as old.
        assertEquals(SpamHeuristicRescan.Outcome.RESCANNED, runOnce())
        assertEquals(1, clearCalls)
        assertEquals(1, reindexCalls)
        assertEquals(SpamHeuristics.ALGORITHM_VERSION, written)
        assertEquals("the current version is recorded after success", SpamHeuristics.ALGORITHM_VERSION, stored)

        // Every later app start is a no-op.
        assertEquals(SpamHeuristicRescan.Outcome.UP_TO_DATE, runOnce())
        assertEquals(1, clearCalls)
        assertEquals(1, reindexCalls)
    }

    @Test
    fun `an older heuristic version is rescanned`() {
        stored = SpamHeuristics.ALGORITHM_VERSION - 1

        assertEquals(SpamHeuristicRescan.Outcome.RESCANNED, runOnce())
        assertEquals(1, clearCalls)
        assertEquals(1, reindexCalls)
        assertEquals(SpamHeuristics.ALGORITHM_VERSION, written)
    }

    @Test
    fun `a v3_11_30 install (algorithm version 2) is rescanned by the false-positive fix`() {
        // v3.11.30 shipped version 2 and could have auto-classified insurance/credit notices as
        // SPAM with the old substring markers. Upgrading to v3.11.31 must re-judge them once.
        stored = 2

        assertEquals(SpamHeuristicRescan.Outcome.RESCANNED, runOnce())
        assertEquals(1, clearCalls)
        assertEquals(1, reindexCalls)
        assertEquals("the new algorithm version is recorded", 3, written)
        assertEquals(3, stored)
    }

    @Test
    fun `the current heuristic version is a no-op`() {
        stored = SpamHeuristics.ALGORITHM_VERSION

        assertEquals(SpamHeuristicRescan.Outcome.UP_TO_DATE, runOnce())
        assertEquals(0, clearCalls)
        assertEquals(0, reindexCalls)
        assertNull("a no-op must not rewrite the version", written)
        assertTrue("a no-op emits no diagnostic", events.isEmpty())
    }

    @Test
    fun `a newer stored version from an app downgrade is left alone`() {
        // Do not fight a downgrade: the classification tables may have been produced by a newer
        // algorithm, and re-running an older heuristic on every start would be churn.
        stored = SpamHeuristics.ALGORITHM_VERSION + 5

        assertEquals(SpamHeuristicRescan.Outcome.UP_TO_DATE, runOnce())
        assertEquals(0, clearCalls)
        assertEquals(0, reindexCalls)
        assertNull(written)
    }

    @Test
    fun `the algorithm version was bumped for the shared heuristic change`() {
        assertTrue(
            "the v3.11.31 false-positive fix changed classification outcomes; ALGORITHM_VERSION must be >= 3",
            SpamHeuristics.ALGORITHM_VERSION >= 3
        )
    }

    // ── Failure semantics: version written ONLY after both steps succeed ────

    @Test
    fun `a failed clear leaves the version unwritten so the next start retries`() {
        clearResult = false

        assertEquals(SpamHeuristicRescan.Outcome.CLEAR_FAILED, runOnce())
        assertEquals("must not enqueue a reindex on top of stale rows", 0, reindexCalls)
        assertNull("version must not be recorded when the clear failed", written)
        assertNull(stored)
        assertTrue(events.any { it.contains("clear-failed") })

        clearResult = true
        assertEquals(SpamHeuristicRescan.Outcome.RESCANNED, runOnce())
        assertEquals(1, reindexCalls)
        assertEquals(SpamHeuristics.ALGORITHM_VERSION, stored)
    }

    @Test
    fun `a throwing clear is contained and never escapes`() {
        clearThrows = true

        assertEquals(SpamHeuristicRescan.Outcome.CLEAR_FAILED, runOnce())
        assertEquals(0, reindexCalls)
        assertNull(written)
        assertNull(stored)
    }

    @Test
    fun `a failed reindex is retried on the next app start`() {
        reindexThrows = true

        assertEquals(SpamHeuristicRescan.Outcome.REINDEX_FAILED, runOnce())
        assertEquals(1, clearCalls)
        assertNull("version must not be recorded when scheduling failed", written)
        assertTrue(events.any { it.contains("reindex-failed") })

        reindexThrows = false
        assertEquals(SpamHeuristicRescan.Outcome.RESCANNED, runOnce())
        assertEquals(2, clearCalls)
        assertEquals(1, reindexCalls)
        assertEquals(SpamHeuristics.ALGORITHM_VERSION, stored)
    }

    @Test
    fun `a version write failure still reports the rescan and retries later`() {
        writeThrows = true

        assertEquals(SpamHeuristicRescan.Outcome.RESCANNED, runOnce())
        assertEquals(1, clearCalls)
        assertEquals(1, reindexCalls)
        assertNull("the write failed, so the next start repeats the idempotent rescan", stored)
        assertTrue(events.any { it.contains("version-write-failed") })
    }

    // ── Privacy: counts/versions only, never content ────────────────────────

    @Test
    fun `diagnostics carry version numbers only, never message content`() {
        runOnce()

        assertEquals(
            listOf("spam-rescan done from=none to=${SpamHeuristics.ALGORITHM_VERSION}"),
            events
        )
        assertTrue("every event is namespaced", events.all { it.startsWith("spam-rescan") })
    }

    // ── Startup wiring and data-preservation source guards ──────────────────

    private val mainRoots = listOf("src/main", "app/src/main")

    private fun source(relative: String): String =
        mainRoots.map { File(it, relative) }.firstOrNull { it.isFile }?.readText()
            ?: error("cannot locate $relative")

    /** Strip line comments and KDoc lines so a guard matches CODE, not documentation. */
    private fun codeOnly(relative: String): String = source(relative).lineSequence()
        .map { line ->
            val withoutLineComment = line.substringBefore("//")
            if (withoutLineComment.trimStart().startsWith("*")) "" else withoutLineComment
        }
        .joinToString("\n")

    @Test
    fun `app start triggers the rescan and never blocks onCreate on a clear`() {
        val app = codeOnly("java/com/autonomousone/messages/MessagesApp.kt")

        // A CALL, not just a definition: the helper's own body contains the same string.
        val invocations = app.lineSequence()
            .filter { it.contains("SpamHeuristicRescan.startOnAppStart(") && !it.contains("private fun") }
            .count()
        assertTrue("the rescan must be wired into app start, found $invocations call(s)", invocations >= 1)

        val onCreate = app.substringAfter("override fun onCreate()").substringBefore("private fun")
        assertTrue(
            "the rescan must be triggered from onCreate",
            onCreate.contains("maybeReclassifyForSpamHeuristicUpgrade()")
        )
        assertFalse(
            "onCreate must not clear the classification tables synchronously",
            app.contains("clearClassificationsForRescan(")
        )
        assertFalse("app start must never block on runBlocking", app.contains("runBlocking"))
    }

    @Test
    fun `the rescan runs its work off the main thread and uses the repository plus backfill`() {
        val rescan = codeOnly("java/com/autonomousone/messages/classification/SpamHeuristicRescan.kt")

        assertTrue(
            "version read, clear and enqueue must all run on Dispatchers.IO",
            rescan.contains("scope.launch(Dispatchers.IO)")
        )
        assertTrue(rescan.contains("clearClassificationsForRescan()"))
        assertTrue(rescan.contains("ClassificationBackfillWorker.reindex("))
        assertFalse("must never block the main thread", rescan.contains("runBlocking"))
        assertFalse("must never start its own unmanaged thread", rescan.contains("Thread("))
    }

    @Test
    fun `the rescan clears only the derived classification tables`() {
        val repo = codeOnly("java/com/autonomousone/messages/repository/ClassificationRepository.kt")
        val body = repo
            .substringAfter("suspend fun clearClassificationsForRescan()")
            .substringBefore("private suspend fun projectionFor")

        assertTrue("derived message rows are dropped", body.contains("messageDao.deleteAll()"))
        assertTrue("derived conversation projection is dropped", body.contains("conversationDao.deleteAll()"))
        for (forbidden in listOf(
            "conversationPreferenceDao",
            "preferenceDao",
            "blocklist",
            "Blocklist",
            "grant",
            "Grant",
            "messages",
            "conversation_preferences",
            "deleteForMessage",
        )) {
            assertFalse(
                "clearClassificationsForRescan must never touch user/provider data: $forbidden",
                body.contains(forbidden)
            )
        }
    }

    @Test
    fun `the classification DAO deleteAll statements leave every other table alone`() {
        val daos = codeOnly("java/com/autonomousone/messages/data/UxDaos.kt")

        assertTrue(daos.contains("@Query(\"DELETE FROM message_classification\")"))
        assertTrue(daos.contains("@Query(\"DELETE FROM conversation_classification\")"))
        assertFalse("manual spam flags / overrides live in conversation_preferences", daos.contains("DELETE FROM conversation_preferences"))
        assertFalse("provider messages are never deleted by classification", daos.contains("DELETE FROM messages"))
        assertFalse("blocks live in their own store", daos.contains("DELETE FROM blocked"))
    }
}
