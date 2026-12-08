package com.jimgrok.petllama.network

import com.google.gson.Gson
import com.google.gson.JsonParser

/** One saved chat-settings blob. [maxTokens] null means Auto. */
data class StoredChatParams(
    val preset: SamplingPreset = SamplingPreset.Qwen4Thinking,
    val temperature: Float = 1.0f,
    val topP: Float = 0.95f,
    val topK: Int = 20,
    val minP: Float = 0.0f,
    val presencePenalty: Float = 0.0f,
    val maxTokens: Int? = null,
    val maxToolCalls: Int = DEFAULT_MAX_TOOL_CALLS,
    val systemPrompt: String = "",
    val reasoningLevel: String = ReasoningChoice.Default.id,
    val autoCompact: Boolean = true,
    val preserveThinking: Boolean = false,
    /** When on, each request gets a fresh local clock line. Not saved in the chat. */
    val includeCurrentDateTime: Boolean = true
)

data class ResolvedChatParams(
    val params: StoredChatParams,
    /** True when these numbers came from the old app-wide keys and should be stored on this model. */
    val migratedFromLegacy: Boolean
)

/** Tiny key/value stand-in so tests can run without Android. */
interface KeyValueStore {
    fun getString(key: String): String?
    fun getFloat(key: String, default: Float): Float
    fun getInt(key: String, default: Int): Int
    fun getBoolean(key: String, default: Boolean): Boolean
    fun contains(key: String): Boolean
    fun putString(key: String, value: String)
    fun putBoolean(key: String, value: Boolean)
}

class MapStore(private val map: MutableMap<String, Any?> = mutableMapOf()) : KeyValueStore {
    override fun getString(key: String): String? = map[key] as? String
    override fun getFloat(key: String, default: Float): Float = (map[key] as? Float) ?: default
    override fun getInt(key: String, default: Int): Int = (map[key] as? Int) ?: default
    override fun getBoolean(key: String, default: Boolean): Boolean = (map[key] as? Boolean) ?: default
    override fun contains(key: String): Boolean = map.containsKey(key)
    override fun putString(key: String, value: String) { map[key] = value }
    override fun putBoolean(key: String, value: Boolean) { map[key] = value }
    fun putFloat(key: String, value: Float) { map[key] = value }
    fun putInt(key: String, value: Int) { map[key] = value }
}

internal const val KEY_TEMPERATURE = "temperature"
internal const val KEY_TOP_P = "top_p"
internal const val KEY_MAX_TOKENS = "max_tokens"
internal const val KEY_MAX_TOOL_CALLS = "max_tool_calls"
internal const val KEY_SYSTEM_PROMPT = "system_prompt"
internal const val KEY_REASONING = "reasoning_level"
internal const val KEY_AUTO_COMPACT = "auto_compact"
internal const val KEY_LEGACY_APPLIED = "legacy_applied"

private val paramsGson = Gson()

/** Preferences key for one server URL and model id. */
fun chatParamsKey(serverUrl: String, modelId: String): String {
    val url = serverUrl.trim().trimEnd('/')
    return "model|$url|$modelId"
}

fun defaultChatParams(): StoredChatParams = StoredChatParams()

/**
 * Per-model record wins. The first model opened after an upgrade receives the
 * old app-wide values. Later models that have never been saved start from defaults.
 */
fun resolveChatParams(store: KeyValueStore, serverUrl: String, modelId: String): ResolvedChatParams {
    if (serverUrl.isNotBlank() && modelId.isNotBlank()) {
        store.getString(chatParamsKey(serverUrl, modelId))?.let { json ->
            return ResolvedChatParams(decodeChatParams(json), migratedFromLegacy = false)
        }
    }
    val canMigrate = serverUrl.isNotBlank() && modelId.isNotBlank() &&
        !store.getBoolean(KEY_LEGACY_APPLIED, false) &&
        store.contains(KEY_TEMPERATURE)
    if (canMigrate) {
        return ResolvedChatParams(legacyChatParams(store), migratedFromLegacy = true)
    }
    return ResolvedChatParams(defaultChatParams(), migratedFromLegacy = false)
}

fun saveChatParams(store: KeyValueStore, serverUrl: String, modelId: String, params: StoredChatParams) {
    if (serverUrl.isBlank() || modelId.isBlank()) return
    store.putString(chatParamsKey(serverUrl, modelId), paramsGson.toJson(params))
    store.putBoolean(KEY_LEGACY_APPLIED, true)
}

private fun decodeChatParams(json: String): StoredChatParams {
    val parsed = runCatching { paramsGson.fromJson(json, StoredChatParams::class.java) }.getOrNull()
        ?: return defaultChatParams()
    val root = runCatching { JsonParser.parseString(json) }.getOrNull()
        ?.takeIf { it.isJsonObject }?.asJsonObject
    // Older saves have no clock switch. Gson would read a missing boolean as false.
    if (root != null && !root.has("includeCurrentDateTime")) {
        return parsed.copy(includeCurrentDateTime = true)
    }
    return parsed
}

/** Old installs stored one set of values for every model. Those stay Custom so the numbers are sent as saved. */
internal fun legacyChatParams(store: KeyValueStore): StoredChatParams {
    val maxTokens = store.getInt(KEY_MAX_TOKENS, 0).takeIf { it > 0 }
    val reasoning = store.getString(KEY_REASONING)?.ifBlank { null } ?: ReasoningChoice.Default.id
    return StoredChatParams(
        preset = SamplingPreset.Custom,
        temperature = store.getFloat(KEY_TEMPERATURE, 1.0f),
        topP = store.getFloat(KEY_TOP_P, 0.95f),
        topK = 20,
        minP = 0.0f,
        presencePenalty = 0.0f,
        maxTokens = maxTokens,
        maxToolCalls = store.getInt(KEY_MAX_TOOL_CALLS, DEFAULT_MAX_TOOL_CALLS).coerceIn(1, 100),
        systemPrompt = store.getString(KEY_SYSTEM_PROMPT).orEmpty(),
        reasoningLevel = reasoning,
        autoCompact = store.getBoolean(KEY_AUTO_COMPACT, true),
        preserveThinking = false
    )
}
