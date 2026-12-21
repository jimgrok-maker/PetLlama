package com.jimgrok.petllama.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextBudgetTest {

    @Test
    fun a28KbResultFitsWhenFreeContextIsAbout30kTokens() {
        val context = 49_200
        val prompt = 18_400
        val maxTokens = 2_048
        val free = freeContextTokens(context, prompt, maxTokens)
        assertEquals(49_200 - 18_400 - 2_048, free)
        assertTrue(free in 28_000..32_000)

        val file = "k".repeat(28 * 1024)
        val cap = toolResultCharCap(context, prompt, maxTokens)
        assertTrue(cap >= file.length)
        assertEquals(file, capToolResult(file, cap))

        // Auto reserve (the larger of 2,048 and 15% of context) still leaves room.
        val autoCap = toolResultCharCap(context, prompt, maxTokens = null)
        assertTrue(autoCap >= file.length)
        assertEquals(file, capToolResult(file, autoCap))
    }

    @Test
    fun capIsEnforcedWhenContextIsNearlyFull() {
        val raw = "a".repeat(8_000)
        val cap = toolResultCharCap(contextTokens = 8_192, promptTokens = 7_600, maxTokens = 512)
        assertTrue(cap in 1 until FALLBACK_TOOL_RESULT_CHARS)
        assertTrue(cap < raw.length)
        val cut = capToolResult(raw, cap)
        assertTrue(cut.startsWith("a".repeat(cap)))
        assertTrue(cut.contains("showing $cap of ${raw.length} characters"))
        assertTrue(cut.contains("narrower request"))
        assertTrue(cut.length < raw.length)
    }

    @Test
    fun unknownContextKeepsTheFallback() {
        assertEquals(FALLBACK_TOOL_RESULT_CHARS, toolResultCharCap(null, 18_400, 2_048))
        assertEquals(FALLBACK_TOOL_RESULT_CHARS, toolResultCharCap(0, 0, null))
        val raw = "b".repeat(FALLBACK_TOOL_RESULT_CHARS + 1_000)
        val cut = capToolResult(raw)
        assertTrue(cut.startsWith("b".repeat(FALLBACK_TOOL_RESULT_CHARS)))
        assertTrue(cut.contains("showing ${FALLBACK_TOOL_RESULT_CHARS} of ${raw.length} characters"))
        assertTrue(cut.contains("call this tool again with a narrower request"))
        assertFalse(cut.contains(raw))
    }

    @Test
    fun budgetIsSplitAcrossToolResultsFromTheSameStep() {
        val context = 200_000
        val prompt = 10_000
        val maxTokens = 2_048
        val one = toolResultCharCap(context, prompt, maxTokens, resultCount = 1)
        val two = toolResultCharCap(context, prompt, maxTokens, resultCount = 2)
        assertTrue(one > MIN_TOOL_RESULT_CHARS)
        assertTrue(two > MIN_TOOL_RESULT_CHARS)
        assertEquals(one / 2, two)

        val raw = "c".repeat(one)
        val cut = capToolResult(raw, two)
        assertTrue(cut.startsWith("c".repeat(two)))
        assertTrue(cut.contains("showing $two of ${raw.length} characters"))
        assertTrue(cut.length < raw.length)
    }

    @Test
    fun toolResultCapFloorsAtMinWhenThatStillFits() {
        // 60% of the free tokens is under the min, but the free space can still hold the min.
        val cap = toolResultCharCap(contextTokens = 20_000, promptTokens = 4_000, maxTokens = 2_000)
        assertEquals(MIN_TOOL_RESULT_CHARS, cap)
    }

    @Test
    fun autoReserveIsTheLargerOf2048And15Percent() {
        assertEquals(2_048, replyReserveTokens(8_192, maxTokens = null))
        assertEquals(7_380, replyReserveTokens(49_200, maxTokens = null))
        assertEquals(512, replyReserveTokens(49_200, maxTokens = 512))
    }
}
