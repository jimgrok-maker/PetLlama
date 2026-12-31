package com.jimgrok.petllama.ui.chat

import com.jimgrok.petllama.network.McpException
import com.jimgrok.petllama.network.toUserMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatJobGuardsTest {

    @Test
    fun sendIsRejectedWhileAJobIsRunningOrTheTextIsBlank() {
        assertFalse(canAcceptSend("hello", streaming = true, compacting = false))
        assertFalse(canAcceptSend("hello", streaming = false, compacting = true))
        assertFalse(canAcceptSend("   ", streaming = false, compacting = false))
        assertTrue(canAcceptSend("hello", streaming = false, compacting = false))
    }

    @Test
    fun mcpProblemTextStaysShort() {
        val text = shortMcpProblem("github", McpException("initialize failed\nstack line"))
        assertEquals("github: initialize failed", text)
        assertTrue(text.length < 160)
    }

    @Test
    fun quietServerTimeoutIsAShortBanner() {
        val text = RuntimeException("timeout").toUserMessage()
        assertTrue(text.contains("went quiet"))
        assertFalse(text.contains("java.lang"))
    }
}
