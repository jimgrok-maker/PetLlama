package com.jimgrok.petllama.ui.chat

import com.jimgrok.petllama.network.ChatRequest
import com.jimgrok.petllama.network.GsonHolder
import com.jimgrok.petllama.network.HISTORY_MESSAGE_CHARS
import com.jimgrok.petllama.network.Msg
import com.jimgrok.petllama.network.ReasoningChoice
import com.jimgrok.petllama.network.fitToolResultsToBudget
import com.jimgrok.petllama.network.toUserMessage
import com.jimgrok.petllama.network.withReasoning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactHistoryTest {

    @Test
    fun compactKeepsTheLastTwoTurnsAndTheSummary() {
        val history = listOf(
            UiMessage(1, "user", "one"),
            UiMessage(2, "assistant", "a1"),
            UiMessage(3, "user", "two"),
            UiMessage(4, "assistant", "a2"),
            UiMessage(5, "user", "three"),
            UiMessage(6, "assistant", "a3"),
            UiMessage(7, "user", "four"),
            UiMessage(8, "assistant", "a4")
        )
        val omit = messagesToOmit(history).toSet()
        assertEquals(setOf(1L, 2L, 3L, 4L, 5L, 6L), omit)
        val marked = history.map { if (it.id in omit) it.copy(omittedFromModel = true) else it }
        val summary = UiMessage(9, "user", SUMMARY_PREFIX + "facts", isSummary = true)
        val idx = marked.indexOfFirst { !it.omittedFromModel }
        val after = marked.toMutableList().apply { add(idx, summary) }
        val sent = outgoingMessages(after, systemPrompt = "sys")
        assertEquals("sys", sent.first().content)
        assertEquals(SUMMARY_PREFIX + "facts", sent[1].content)
        assertEquals("four", sent[2].content)
        assertEquals("a4", sent[3].content)
        assertFalse(sent.any { it.content == "one" || it.content == "two" || it.content == "three" })
    }

    @Test
    fun preserveThinkingKeepsReasoningAndStillTrimsIt() {
        val history = listOf(
            UiMessage(1, "user", "hi"),
            UiMessage(
                2,
                "assistant",
                "<think>secret plan</think>the answer",
                reasoning = "stored reasoning " + "x".repeat(HISTORY_MESSAGE_CHARS + 400)
            )
        )
        val kept = outgoingMessages(history, systemPrompt = "", preserveThinking = true)
        val assistant = kept.last()
        assertTrue(assistant.content.orEmpty().contains("<think>secret plan</think>"))
        assertTrue(assistant.reasoningContent.orEmpty().startsWith("stored reasoning"))
        assertTrue("reasoning shortened" in assistant.reasoningContent.orEmpty())
        assertTrue(assistant.reasoningContent.orEmpty().length < HISTORY_MESSAGE_CHARS + 100)
    }

    @Test
    fun preserveThinkingStaysInsideTheFreeContext() {
        val reasoning = "plan " + "r".repeat(20_000)
        val history = listOf(
            UiMessage(1, "user", "hi"),
            UiMessage(2, "assistant", "the answer", reasoning = reasoning)
        )
        val roomy = outgoingMessages(
            history,
            systemPrompt = "",
            contextTokens = 49_200,
            promptTokens = 18_400,
            maxTokens = 2_048,
            preserveThinking = true
        )
        assertEquals(reasoning, roomy.last().reasoningContent)
        val tight = outgoingMessages(
            history,
            systemPrompt = "",
            contextTokens = 8_192,
            promptTokens = 7_600,
            maxTokens = 512,
            preserveThinking = true
        )
        val capped = tight.last().reasoningContent.orEmpty()
        assertTrue(capped.startsWith("plan "))
        assertTrue("reasoning shortened" in capped)
        assertTrue(capped.length < 500)
    }

    @Test
    fun aLaterSummaryIdIsStillOmittedOnTheNextCompact() {
        val history = listOf(
            UiMessage(1, "user", "one", omittedFromModel = true),
            UiMessage(20, "user", SUMMARY_PREFIX + "old", isSummary = true),
            UiMessage(2, "user", "two"),
            UiMessage(3, "assistant", "a2"),
            UiMessage(4, "user", "three"),
            UiMessage(5, "assistant", "a3"),
            UiMessage(6, "user", "four"),
            UiMessage(7, "assistant", "a4")
        )
        assertEquals(listOf(20L, 2L, 3L, 4L, 5L), messagesToOmit(history))
    }

    @Test
    fun reasoningIsNotSentBack() {
        val history = listOf(
            UiMessage(1, "user", "hi"),
            UiMessage(
                2,
                "assistant",
                "<think>secret plan</think>the answer",
                reasoning = "secret plan"
            )
        )
        val sent = outgoingMessages(history, systemPrompt = "")
        assertEquals("the answer", sent.last().content)
        assertFalse(sent.any { "secret plan" in it.content.orEmpty() })
    }

    @Test
    fun twoTurnsKeepOnlyTheLatestTurn() {
        val history = listOf(
            UiMessage(1, "user", "one"),
            UiMessage(2, "assistant", "a"),
            UiMessage(3, "user", "two")
        )
        assertEquals(listOf(1L, 2L), messagesToOmit(history))
    }

    @Test
    fun oneToolHeavyTurnCanCompactOlderToolRounds() {
        val history = listOf(
            UiMessage(1, "user", "read the repo"),
            UiMessage(2, "tool", "file one", toolName = "github / get_file_contents"),
            UiMessage(3, "tool", "file two", toolName = "github / get_file_contents"),
            UiMessage(4, "assistant", "done")
        )
        assertEquals(listOf(2L, 3L), messagesToOmit(history))
    }

    @Test
    fun summaryUsesReasoningWhenTheAnswerIsEmpty() {
        assertEquals("kept facts", summaryAnswer("", "<think>hidden</think>kept facts"))
        assertEquals("plain summary", summaryAnswer("<think>scratch</think>plain summary", "ignored"))
    }

    @Test
    fun usedTokensCanBeEstimatedFromSavedMessages() {
        val history = listOf(
            UiMessage(1, "user", "abcd"),
            UiMessage(2, "assistant", "efgh", reasoning = "ijkl")
        )
        assertEquals(3, estimateUsedTokens(history))
    }

    @Test
    fun summaryInputDropsOldestRowsUntilItFits() {
        val messages = listOf(
            Msg("user", "a".repeat(4_000)),
            Msg("assistant", "b".repeat(4_000)),
            Msg("user", "Summarize")
        )
        val fitted = fitSummaryMessages(messages, contextTokens = 1_500, maxTokens = 512)
        assertTrue(fitted.size < messages.size)
        assertEquals("Summarize", fitted.last().content)
    }

    @Test
    fun autoCompactTriggersAt85Percent() {
        assertFalse(shouldAutoCompact(84, 100, enabled = true))
        assertTrue(shouldAutoCompact(85, 100, enabled = true))
        assertFalse(shouldAutoCompact(90, 100, enabled = false))
        assertFalse(shouldAutoCompact(90, null, enabled = true))
    }

    @Test
    fun olderToolResultsStayWholeUntilTheRequestWouldOverflow() {
        val long = "A".repeat(20_000)
        val messages = listOf(
            Msg("user", "look"),
            Msg("tool", long, toolCallId = "1"),
            Msg("tool", "B".repeat(2_000), toolCallId = "2")
        )
        val roomy = fitToolResultsToBudget(messages, contextTokens = 524_000, maxTokens = 2_048)
        assertEquals(long, roomy[1].content)
        assertEquals(2_000, roomy[2].content.orEmpty().length)
        val tight = fitToolResultsToBudget(messages, contextTokens = 4_000, maxTokens = 512)
        assertEquals(long, messages[1].content)
        assertTrue(tight[1].content.orEmpty().length < long.length)
        assertTrue("earlier tool result shortened" in tight[1].content.orEmpty())
    }

    @Test
    fun contextOverflowIsAClearMessage() {
        val error = RuntimeException(
            "HTTP 400 on chat: request exceeds the available context size (n_ctx)"
        )
        val text = error.toUserMessage()
        assertTrue(text.startsWith("This chat is longer than the model can hold."))
        assertTrue("Compact" in text)
    }

    @Test
    fun summaryRequestUsesAutoMaxTokensAndReasoningOff() {
        val choice = summaryReasoningChoice(ReasoningChoice.fallback)
        assertEquals("off", choice.id)
        val request = ChatRequest(
            model = "qwen4",
            messages = summaryRequestMessages(listOf(Msg("user", "hello"))),
            maxTokens = null,
            temperature = 0.2f
        ).withReasoning(choice)
        val json = GsonHolder.gson.toJson(request)
        assertFalse(json.contains("max_tokens"))
        assertTrue(json.contains("\"enable_thinking\":false"))
        assertTrue(json.contains("Summarize the conversation"))
        assertFalse(json.contains("reasoning_effort"))
    }
}
