package com.jimgrok.petllama.network

import com.jimgrok.petllama.ui.chat.UiMessage
import com.jimgrok.petllama.ui.chat.outgoingMessages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class CurrentDateTimeTest {

    @Test
    fun formatsLocalDateTimeWeekdayZoneAndOffset() {
        val zone = ZoneId.of("America/New_York")
        val now = LocalDateTime.of(2026, 12, 7, 20, 48).atZone(zone)
        assertEquals(
            "Current date and time: Monday, December 7, 2026, 8:48 PM EST (America/New_York, UTC-05:00).",
            currentDateTimeNote(now)
        )
    }

    @Test
    fun positiveOffsetKeepsThePlusSign() {
        val zone = ZoneId.of("Asia/Kolkata")
        val now = LocalDateTime.of(2026, 6, 1, 9, 5).atZone(zone)
        assertEquals(
            "Current date and time: Monday, June 1, 2026, 9:05 AM IST (Asia/Kolkata, UTC+05:30).",
            currentDateTimeNote(now)
        )
    }

    @Test
    fun clockNoteIsAppendedOnlyWhenTheToggleIsOn() {
        val history = listOf(
            UiMessage(1, "user", "hi"),
            UiMessage(2, "assistant", "hello")
        )
        val note = "Current date and time: Monday, December 7, 2026, 8:48 PM EST (America/New_York, UTC-05:00)."
        val off = outgoingMessages(history, systemPrompt = "be brief", dateTimeNote = null)
        assertEquals("be brief", off.first().content)
        assertEquals("hello", off.last().content)
        assertFalse(off.any { it.content == note })

        val on = outgoingMessages(history, systemPrompt = "be brief", dateTimeNote = note)
        assertEquals("be brief", on.first().content)
        assertEquals(Msg("system", note), on.last())
        assertEquals("hello", on[on.lastIndex - 1].content)
    }

    @Test
    fun savedSettingsDefaultTheClockOnAndCanTurnItOff() {
        val store = MapStore()
        val fresh = resolveChatParams(store, "http://192.168.1.250:8080", "qwen4")
        assertTrue(fresh.params.includeCurrentDateTime)

        val older = """{"preset":"Qwen4Thinking","temperature":1.0,"topP":0.95,"topK":20,"minP":0.0,"presencePenalty":0.0,"maxToolCalls":25,"systemPrompt":"","reasoningLevel":"default","autoCompact":true,"preserveThinking":false}"""
        store.putString(chatParamsKey("http://192.168.1.250:8080", "qwen4"), older)
        assertTrue(resolveChatParams(store, "http://192.168.1.250:8080", "qwen4").params.includeCurrentDateTime)

        saveChatParams(
            store,
            "http://192.168.1.250:8080",
            "qwen4",
            fresh.params.copy(includeCurrentDateTime = false)
        )
        assertFalse(resolveChatParams(store, "http://192.168.1.250:8080", "qwen4").params.includeCurrentDateTime)
    }
}
