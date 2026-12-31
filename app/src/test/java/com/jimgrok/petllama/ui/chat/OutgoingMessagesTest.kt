package com.jimgrok.petllama.ui.chat

import com.jimgrok.petllama.network.HISTORY_TOOL_CHARS
import com.jimgrok.petllama.network.Msg
import com.jimgrok.petllama.network.messageCharCap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutgoingMessagesTest {

    @Test
    fun lastUserMessageIsIncludedOnce() {
        val history = listOf(
            UiMessage(1, "user", "first"),
            UiMessage(2, "assistant", "reply"),
            UiMessage(3, "user", "second")
        )
        val msgs = outgoingMessages(history, systemPrompt = "be brief")
        assertEquals(
            listOf(
                Msg("system", "be brief"),
                Msg("user", "first"),
                Msg("assistant", "reply"),
                Msg("user", "second")
            ),
            msgs
        )
        assertEquals(1, msgs.count { it.content == "second" })
    }

    @Test
    fun toolResultsAreShortenedAndArgumentsAreLeftOut() {
        val page = "A".repeat(HISTORY_TOOL_CHARS + 2_000)
        val history = listOf(
            UiMessage(1, "user", "search cats"),
            UiMessage(2, "tool", page, toolName = "Fetch / fetch", toolArgs = "{\"url\":\"https://example.com\"}"),
            UiMessage(3, "assistant", "Three pages.")
        )
        val msgs = outgoingMessages(history, systemPrompt = "")
        assertEquals("user", msgs[0].role)
        assertEquals("search cats", msgs[0].content)
        assertEquals("user", msgs[1].role)
        val note = msgs[1].content.orEmpty()
        assertEquals(true, note.startsWith("Tool result from Fetch / fetch:"))
        assertEquals(true, "characters left out" in note)
        assertEquals(false, page in note)
        assertEquals(false, "example.com" in note)
        assertEquals(Msg("assistant", "Three pages."), msgs[2])
    }

    @Test
    fun aLargeContextKeepsTheWholeToolResult() {
        val page = "A".repeat(HISTORY_TOOL_CHARS + 2_000)
        val history = listOf(
            UiMessage(1, "user", "read it"),
            UiMessage(2, "tool", page, toolName = "github / get_file_contents"),
            UiMessage(3, "assistant", "Here it is.")
        )
        val msgs = outgoingMessages(
            history,
            systemPrompt = "",
            contextTokens = 524_000,
            promptTokens = 20_000,
            maxTokens = 2_048
        )
        assertEquals(true, msgs[1].content.orEmpty().contains(page))
        assertEquals(false, "characters left out" in msgs[1].content.orEmpty())
    }

    @Test
    fun streamingPlaceholderIsLeftOut() {
        val history = listOf(
            UiMessage(1, "user", "hi"),
            UiMessage(-1, "assistant", "partial…", isStreaming = true)
        )
        assertEquals(listOf(Msg("user", "hi")), outgoingMessages(history, systemPrompt = "  "))
    }

    @Test
    fun aLargeMessageIsKeptWhenItFitsTheFreeContext() {
        val big = "m".repeat(20_000)
        val sent = outgoingMessages(
            listOf(UiMessage(1, "user", big)),
            systemPrompt = "",
            contextTokens = 49_200,
            promptTokens = 18_400,
            maxTokens = 2_048
        )
        assertEquals(big, sent.single().content)
    }

    @Test
    fun aLargeMessageKeepsTheOldCapWhenContextIsUnknown() {
        val big = "m".repeat(8_000)
        val sent = outgoingMessages(listOf(UiMessage(1, "user", big)), systemPrompt = "")
        val content = sent.single().content.orEmpty()
        assertEquals(true, content.startsWith("m".repeat(6_000)))
        assertEquals(true, "message shortened" in content)
        assertEquals(true, content.length < big.length)
    }

    @Test
    fun aTightContextDoesNotCutMessagesBelowTheOldCap() {
        val cap = messageCharCap(8_192, 7_600, 512)
        assertEquals(6_000, cap)
        val big = "m".repeat(8_000)
        val sent = outgoingMessages(
            listOf(UiMessage(1, "user", big)),
            systemPrompt = "",
            contextTokens = 8_192,
            promptTokens = 7_600,
            maxTokens = 512
        )
        val content = sent.single().content.orEmpty()
        assertEquals(true, content.startsWith("m".repeat(6_000)))
        assertEquals(true, content.length < big.length)
    }

    @Test
    fun aTightBudgetDropsOldestMessagesAndKeepsTheLatestUserTurn() {
        val history = (1..8).map { UiMessage(it.toLong(), "user", "m$it-" + "x".repeat(2_000)) }
        val msgs = outgoingMessages(
            history,
            systemPrompt = "",
            contextTokens = 2_000,
            promptTokens = 100,
            maxTokens = 512
        )
        assertTrue(msgs.size < history.size)
        assertEquals(history.last().content, msgs.last().content)
        assertFalse(msgs.any { it.content == history.first().content })
    }
}
