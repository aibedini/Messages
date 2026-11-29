package com.autonomousone.messages

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * MSG-GA-001 regression guard: the GOD AI quick-suggestion card is a DRAFT control.
 *
 * The 3.11.20 build rendered the suggestions as `SuggestionChip`s whose `onClick` called
 * `viewModel.sendMessage(...)`; tapping a suggestion sent it immediately. This guard pins the
 * corrected contract: the card is clickable, but only through `onEdit`, and no send string/button
 * may reappear in the quick-suggestion renderer.
 */
class AiQuickSuggestionsComposerOnlyTest {

    private fun source(): String {
        val relative =
            "app/src/main/java/com/autonomousone/messages/ui/screens/ConversationScreen.kt"
        return listOf(File(relative), File("../$relative"))
            .firstOrNull { it.isFile }
            ?.readText()
            ?: error("cannot locate $relative")
    }

    @Test
    fun `the GOD AI suggestion card exists and is insertion-only`() {
        val text = source()

        assertTrue(
            "the full-text suggestion card must remain the quick-suggestion surface",
            text.contains("AiSuggestionPreviewCard(")
        )
        assertFalse(
            "the AI card must have no Send button",
            text.contains("ai_suggestions_send_action")
        )
        assertFalse(
            "the AI card must not expose an onSend callback",
            text.contains("onSend =")
        )
        assertTrue(
            "tapping the card must route to the composer editor",
            text.contains(".clickable(onClick = onEdit)")
        )
    }
}
