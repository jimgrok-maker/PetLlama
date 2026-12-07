package com.jimgrok.petllama.network

/**
 * How the chat request fills temperature and the related sampling fields.
 * Server defaults sends none of them, so llama-server's own flags apply.
 */
enum class SamplingPreset(val id: String, val label: String) {
    ServerDefaults("server", "Use Server Defaults"),
    Qwen4Thinking("qwen4_thinking", "Qwen4 Thinking"),
    Qwen4NonThinking("qwen4_non_thinking", "Qwen4 Non-Thinking"),
    Custom("custom", "Custom");

    companion object {
        fun fromId(id: String?): SamplingPreset =
            values().firstOrNull { it.id == id } ?: Qwen4Thinking
    }
}

/** The five sampling fields. Null means the JSON request leaves that field out. */
data class SamplingFields(
    val temperature: Float?,
    val topP: Float?,
    val topK: Int?,
    val minP: Float?,
    val presencePenalty: Float?
)

/**
 * Numbers a preset writes into the sheet.
 * [minP] is null for the named Qwen presets because those recipes do not set it.
 */
data class PresetNumbers(
    val temperature: Float,
    val topP: Float,
    val topK: Int,
    val minP: Float?,
    val presencePenalty: Float
)

fun presetNumbers(preset: SamplingPreset): PresetNumbers? = when (preset) {
    SamplingPreset.Qwen4Thinking -> PresetNumbers(1.0f, 0.95f, 20, null, 0.0f)
    SamplingPreset.Qwen4NonThinking -> PresetNumbers(0.7f, 0.80f, 20, null, 1.5f)
    SamplingPreset.ServerDefaults, SamplingPreset.Custom -> null
}

/**
 * Fields actually written on the chat request.
 * Named presets send their recipe. Custom sends the sheet values, including min-p.
 * Server defaults sends nothing from this group.
 */
fun samplingFieldsFor(
    preset: SamplingPreset,
    temperature: Float,
    topP: Float,
    topK: Int,
    minP: Float,
    presencePenalty: Float
): SamplingFields {
    val recipe = presetNumbers(preset)
    if (recipe != null) {
        return SamplingFields(
            temperature = recipe.temperature,
            topP = recipe.topP,
            topK = recipe.topK,
            minP = recipe.minP,
            presencePenalty = recipe.presencePenalty
        )
    }
    if (preset == SamplingPreset.ServerDefaults) {
        return SamplingFields(null, null, null, null, null)
    }
    return SamplingFields(temperature, topP, topK, minP, presencePenalty)
}

/**
 * Thinking presets follow an active reasoning level. Non-thinking follows Off.
 * Server defaults and Custom stay put, and Default is not an active level.
 */
fun presetAfterReasoningChange(current: SamplingPreset, reasoningId: String): SamplingPreset {
    if (current == SamplingPreset.ServerDefaults || current == SamplingPreset.Custom) return current
    return when (reasoningId) {
        "off" -> SamplingPreset.Qwen4NonThinking
        "default" -> current
        else -> SamplingPreset.Qwen4Thinking
    }
}
