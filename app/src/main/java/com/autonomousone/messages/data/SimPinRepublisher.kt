package com.autonomousone.messages.data

/**
 * Publishes the SIM pins stored before the event that carries them could leave the phone. Runs until
 * every pin has been handled, then never again.
 *
 * @param cursor the last thread handled; [DONE] once there is nothing left.
 * @param publish false when the pin must be tried again later.
 */
class SimPinRepublisher(
    private val cursor: () -> Long,
    private val saveCursor: (Long) -> Unit,
    private val page: suspend (afterThreadId: Long, limit: Int) -> List<ConversationPreferenceEntity>,
    private val publish: suspend (ConversationPreferenceEntity) -> Boolean,
) {
    suspend fun run() {
        var after = cursor()
        while (after != DONE) {
            val pins = page(after, PAGE)
            for (pin in pins) {
                if (!publish(pin)) return
                saveCursor(pin.threadId)
            }
            after = if (pins.size < PAGE) DONE else pins.last().threadId
            if (after == DONE) saveCursor(DONE)
        }
    }

    companion object {
        const val DONE = Long.MAX_VALUE
        const val PAGE = 50
    }
}
