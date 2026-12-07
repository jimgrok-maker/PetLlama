package com.jimgrok.petllama.network

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SamplingPresetsTest {

    @Test
    fun serverDefaultsOmitSamplingFields() {
        val json = request(SamplingPreset.ServerDefaults, temperature = 1f, topP = 0.95f, topK = 20, minP = 0f, presence = 0f)
        assertFalse(json.has("temperature"))
        assertFalse(json.has("top_p"))
        assertFalse(json.has("top_k"))
        assertFalse(json.has("min_p"))
        assertFalse(json.has("presence_penalty"))
    }

    @Test
    fun qwenPresetsSendTheirRecipeAndLeaveMinPOut() {
        val thinking = request(SamplingPreset.Qwen4Thinking, temperature = 0.1f, topP = 0.1f, topK = 1, minP = 0.4f, presence = 1f)
        assertClose(1.0, thinking, "temperature")
        assertClose(0.95, thinking, "top_p")
        assertEquals(20, thinking.get("top_k").asInt)
        assertClose(0.0, thinking, "presence_penalty")
        assertFalse(thinking.has("min_p"))

        val quiet = request(SamplingPreset.Qwen4NonThinking, temperature = 1f, topP = 0.95f, topK = 1, minP = 0.2f, presence = 0f)
        assertClose(0.7, quiet, "temperature")
        assertClose(0.8, quiet, "top_p")
        assertEquals(20, quiet.get("top_k").asInt)
        assertClose(1.5, quiet, "presence_penalty")
        assertFalse(quiet.has("min_p"))
    }

    @Test
    fun customSendsTopKMinPAndPresencePenalty() {
        val json = request(SamplingPreset.Custom, temperature = 0.5f, topP = 0.25f, topK = 40, minP = 0.25f, presence = 1.5f)
        assertClose(0.5, json, "temperature")
        assertClose(0.25, json, "top_p")
        assertEquals(40, json.get("top_k").asInt)
        assertClose(0.25, json, "min_p")
        assertClose(1.5, json, "presence_penalty")
    }

    @Test
    fun preserveThinkingMergesWithEnableThinking() {
        val off = ReasoningChoice.fallback.first { it.id == "off" }
        val json = request(
            SamplingPreset.Qwen4NonThinking,
            temperature = 0.7f,
            topP = 0.8f,
            topK = 20,
            minP = 0f,
            presence = 1.5f,
            choice = off,
            preserveThinking = true
        )
        val kwargs = json.getAsJsonObject("chat_template_kwargs")
        assertEquals(false, kwargs.get("enable_thinking").asBoolean)
        assertEquals(true, kwargs.get("preserve_thinking").asBoolean)
        assertFalse(json.has("reasoning_effort"))
    }

    @Test
    fun preserveThinkingAloneDoesNotAddEnableThinking() {
        val json = request(
            SamplingPreset.ServerDefaults,
            temperature = 1f,
            topP = 0.95f,
            topK = 20,
            minP = 0f,
            presence = 0f,
            choice = ReasoningChoice.Default,
            preserveThinking = true
        )
        val kwargs = json.getAsJsonObject("chat_template_kwargs")
        assertEquals(true, kwargs.get("preserve_thinking").asBoolean)
        assertFalse(kwargs.has("enable_thinking"))
        assertFalse(json.has("temperature"))
    }

    @Test
    fun xhighIsOnTheFallbackListAndMapsToReasoningEffort() {
        val xhigh = ReasoningChoice.fallback.first { it.id == "xhigh" }
        assertEquals("XHigh", xhigh.label)
        assertEquals("xhigh", xhigh.reasoningEffort)
        assertEquals(true, xhigh.enableThinking)
        val json = JsonParser.parseString(
            GsonHolder.gson.toJson(
                ChatRequest(model = "qwen", messages = listOf(Msg("user", "hi"))).withReasoning(xhigh)
            )
        ).asJsonObject
        assertEquals("xhigh", json.get("reasoning_effort").asString)
        assertEquals(true, json.getAsJsonObject("chat_template_kwargs").get("enable_thinking").asBoolean)
    }

    @Test
    fun reasoningOffSelectsNonThinkingAndAnActiveLevelSelectsThinking() {
        assertEquals(
            SamplingPreset.Qwen4NonThinking,
            presetAfterReasoningChange(SamplingPreset.Qwen4Thinking, "off")
        )
        assertEquals(
            SamplingPreset.Qwen4Thinking,
            presetAfterReasoningChange(SamplingPreset.Qwen4NonThinking, "high")
        )
        assertEquals(
            SamplingPreset.Qwen4Thinking,
            presetAfterReasoningChange(SamplingPreset.Qwen4NonThinking, "xhigh")
        )
        assertEquals(
            SamplingPreset.Qwen4Thinking,
            presetAfterReasoningChange(SamplingPreset.Qwen4Thinking, "default")
        )
    }

    @Test
    fun serverDefaultsAndCustomDoNotFollowTheReasoningSwitch() {
        assertEquals(
            SamplingPreset.ServerDefaults,
            presetAfterReasoningChange(SamplingPreset.ServerDefaults, "off")
        )
        assertEquals(
            SamplingPreset.Custom,
            presetAfterReasoningChange(SamplingPreset.Custom, "high")
        )
    }

    @Test
    fun freshInstallUsesTemperatureOneAndEachModelKeepsItsOwnValues() {
        val store = MapStore()
        val fresh = resolveChatParams(store, "http://192.168.1.250:8080", "qwen4")
        assertEquals(1.0f, fresh.params.temperature)
        assertEquals(0.95f, fresh.params.topP)
        assertEquals(20, fresh.params.topK)
        assertEquals(0.0f, fresh.params.minP)
        assertEquals(0.0f, fresh.params.presencePenalty)
        assertFalse(fresh.params.preserveThinking)
        assertEquals(SamplingPreset.Qwen4Thinking, fresh.params.preset)

        saveChatParams(
            store,
            "http://192.168.1.250:8080/",
            "qwen4",
            fresh.params.copy(temperature = 0.4f, preset = SamplingPreset.Custom, preserveThinking = true)
        )
        saveChatParams(
            store,
            "http://192.168.1.250:8080",
            "other",
            defaultChatParams().copy(temperature = 1.3f, topK = 10)
        )
        val qwen = resolveChatParams(store, "http://192.168.1.250:8080", "qwen4")
        val other = resolveChatParams(store, "http://192.168.1.250:8080", "other")
        assertEquals(0.4f, qwen.params.temperature)
        assertTrue(qwen.params.preserveThinking)
        assertEquals(1.3f, other.params.temperature)
        assertEquals(10, other.params.topK)
        assertNull(qwen.params.maxTokens)
    }

    @Test
    fun legacyGlobalParamsAreTheFallbackForTheFirstModelOnly() {
        val store = MapStore()
        store.putFloat(KEY_TEMPERATURE, 0.55f)
        store.putFloat(KEY_TOP_P, 0.9f)
        store.putInt(KEY_MAX_TOKENS, 256)
        store.putString(KEY_SYSTEM_PROMPT, "be brief")
        val first = resolveChatParams(store, "http://llama.local:8080", "qwen4")
        assertTrue(first.migratedFromLegacy)
        assertEquals(SamplingPreset.Custom, first.params.preset)
        assertEquals(0.55f, first.params.temperature)
        assertEquals(0.9f, first.params.topP)
        assertEquals(256, first.params.maxTokens)
        assertEquals("be brief", first.params.systemPrompt)
        saveChatParams(store, "http://llama.local:8080", "qwen4", first.params)

        val second = resolveChatParams(store, "http://llama.local:8080", "llama3")
        assertFalse(second.migratedFromLegacy)
        assertEquals(1.0f, second.params.temperature)
        assertEquals(SamplingPreset.Qwen4Thinking, second.params.preset)

        val again = resolveChatParams(store, "http://llama.local:8080", "qwen4")
        assertEquals(0.55f, again.params.temperature)
        assertEquals(SamplingPreset.Custom, again.params.preset)
    }

    private fun request(
        preset: SamplingPreset,
        temperature: Float,
        topP: Float,
        topK: Int,
        minP: Float,
        presence: Float,
        choice: ReasoningChoice = ReasoningChoice.Default,
        preserveThinking: Boolean = false
    ): JsonObject {
        val fields = samplingFieldsFor(preset, temperature, topP, topK, minP, presence)
        val json = GsonHolder.gson.toJson(
            ChatRequest(
                model = "qwen4",
                messages = listOf(Msg("user", "hi")),
                temperature = fields.temperature,
                topP = fields.topP,
                topK = fields.topK,
                minP = fields.minP,
                presencePenalty = fields.presencePenalty
            ).withReasoning(choice, preserveThinking)
        )
        return JsonParser.parseString(json).asJsonObject
    }

    private fun assertClose(expected: Double, json: JsonObject, name: String) {
        assertEquals(expected, json.get(name).asDouble, 0.001)
    }
}
