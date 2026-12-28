package com.autonomousone.messages.data

import kotlinx.coroutines.CancellationException

/**
 * Publishes the SIM pins stored before the event that carries them could leave the phone. Each pin is
 * tried once; one that could not be published is tried again at later starts, [MAX_ATTEMPTS] times in
 * all, without holding up the others.
 *
 * @param cursor the last thread tried; [DONE] once every pin has been.
 * @param owed the threads still to publish, with the attempts each has had.
 * @param publish reads the pin as it is now and publishes it; true when nothing is owed any more.
 * @param canRun false stops the run without counting an attempt.
 */
class SimPinRepublisher(
    private val cursor: () -> Long,
    private val saveCursor: (Long) -> Unit,
    private val owed: () -> Map<Long, Int>,
    private val saveOwed: (Map<Long, Int>) -> Unit,
    private val page: suspend (afterThreadId: Long, limit: Int) -> List<Long>,
    private val publish: suspend (threadId: Long) -> Boolean,
    private val canRun: () -> Boolean,
) {
    suspend fun run() {
        val left = LinkedHashMap(owed())
        for ((threadId, attempts) in left.entries.map { it.key to it.value }) {
            if (!canRun()) return
            if (published(threadId) || attempts + 1 >= MAX_ATTEMPTS) left.remove(threadId)
            else left[threadId] = attempts + 1
            saveOwed(left)
        }
        var after = cursor()
        while (after != DONE) {
            val threads = page(after, PAGE)
            for (threadId in threads) {
                if (!canRun()) return
                if (!published(threadId)) {
                    left[threadId] = 1
                    saveOwed(left)
                }
                saveCursor(threadId)
            }
            after = if (threads.size < PAGE) DONE else threads.last()
            if (after == DONE) saveCursor(DONE)
        }
    }

    private suspend fun published(threadId: Long) = try {
        publish(threadId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    companion object {
        const val DONE = Long.MAX_VALUE
        const val PAGE = 50
        const val MAX_ATTEMPTS = 5
    }
}
