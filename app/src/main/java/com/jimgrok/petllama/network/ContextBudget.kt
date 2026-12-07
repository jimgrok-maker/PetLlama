package com.jimgrok.petllama.network

/**
 * Rough characters per token when the server has not counted the text.
 * English and source code usually land between 3.5 and 4.
 */
internal const val CHARS_PER_TOKEN = 4

/** One step's tool results may use this share of the free context. 2/5 is 40%. */
internal const val TOOL_RESULT_FREE_NUMERATOR = 2
internal const val TOOL_RESULT_FREE_DENOMINATOR = 5

/** Latest tool result is not cut below this when the free context can still hold it. */
internal const val MIN_TOOL_RESULT_CHARS = 4_000

/** Cap used when the context length is unknown. Same as the old fixed cap. */
internal const val FALLBACK_TOOL_RESULT_CHARS = 4_000

/** Reply room kept when max tokens is Auto and 15% of the context is smaller than this. */
internal const val AUTO_REPLY_RESERVE_TOKENS = 2_048

/** Reply room kept when max tokens is Auto, if that is larger than [AUTO_REPLY_RESERVE_TOKENS]. */
internal const val AUTO_REPLY_RESERVE_FRACTION_NUMERATOR = 15
internal const val AUTO_REPLY_RESERVE_FRACTION_DENOMINATOR = 100

/**
 * Tokens held back so the model can still answer.
 * A positive max_tokens setting is that reserve.
 * Auto keeps the larger of 2,048 tokens and 15% of the context.
 */
internal fun replyReserveTokens(contextTokens: Int, maxTokens: Int?): Int {
    if (contextTokens <= 0) return 0
    val chosen = if (maxTokens != null && maxTokens > 0) {
        maxTokens
    } else {
        val percent = contextTokens.toLong() * AUTO_REPLY_RESERVE_FRACTION_NUMERATOR /
            AUTO_REPLY_RESERVE_FRACTION_DENOMINATOR
        maxOf(AUTO_REPLY_RESERVE_TOKENS.toLong(), percent).toInt()
    }
    return chosen.coerceIn(0, contextTokens)
}

/**
 * Room left for new text.
 * free = context length − current prompt tokens − reply reserve.
 */
internal fun freeContextTokens(contextTokens: Int, promptTokens: Int, maxTokens: Int?): Int {
    if (contextTokens <= 0) return 0
    val reserve = replyReserveTokens(contextTokens, maxTokens)
    return (contextTokens - promptTokens.coerceAtLeast(0) - reserve).coerceAtLeast(0)
}

internal fun tokensToChars(tokens: Int): Int {
    if (tokens <= 0) return 0
    val chars = tokens.toLong() * CHARS_PER_TOKEN
    return chars.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

internal fun estimateTokens(charCount: Int): Int {
    if (charCount <= 0) return 0
    return (charCount + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN
}

/**
 * Prompt size from message text when the context meter has no count yet.
 * Tool-call names and arguments count too. The result is the same 4 chars/token estimate.
 */
internal fun estimatePromptTokens(messages: List<Msg>): Int {
    var chars = 0
    for (msg in messages) {
        chars += msg.content?.length ?: 0
        for (call in msg.toolCalls.orEmpty()) {
            chars += call.id.length + call.function.name.length + call.function.arguments.length
        }
    }
    return estimateTokens(chars)
}

/**
 * Character cap for the tool results that arrive in one step.
 * Unknown context keeps the 4,000-character fallback.
 * Otherwise the step may use about 40% of the free tokens, split across
 * [resultCount] results. The cap is at least 4,000 characters when that
 * still fits, and it never grows past the free space for that result.
 */
internal fun toolResultCharCap(
    contextTokens: Int?,
    promptTokens: Int?,
    maxTokens: Int?,
    resultCount: Int = 1
): Int {
    if (contextTokens == null || contextTokens <= 0) return FALLBACK_TOOL_RESULT_CHARS
    val free = freeContextTokens(contextTokens, promptTokens ?: 0, maxTokens)
    val count = resultCount.coerceAtLeast(1)
    val freeChars = tokensToChars(free)
    val fits = freeChars / count
    if (fits <= 0) return 0
    val budget = (freeChars.toLong() * TOOL_RESULT_FREE_NUMERATOR / TOOL_RESULT_FREE_DENOMINATOR / count).toInt()
    return budget.coerceAtLeast(MIN_TOOL_RESULT_CHARS).coerceAtMost(fits)
}

/**
 * Character cap for one user or assistant message.
 * Unknown context keeps the old 6,000-character cut.
 * A known context raises that ceiling to the free space, so a large message
 * stays whole when it fits. The ceiling does not drop below 6,000: these
 * messages already make up the metered prompt, and cutting them shorter
 * would chop a history that already fit.
 */
internal fun messageCharCap(
    contextTokens: Int?,
    promptTokens: Int?,
    maxTokens: Int?
): Int {
    if (contextTokens == null || contextTokens <= 0) return HISTORY_MESSAGE_CHARS
    val fits = tokensToChars(freeContextTokens(contextTokens, promptTokens ?: 0, maxTokens))
    return maxOf(HISTORY_MESSAGE_CHARS, fits)
}

internal fun toolResultTruncationNote(shown: Int, total: Int): String =
    "\n…(showing $shown of $total characters; call this tool again with a narrower request for the rest)"

/** Keeps the start of a tool result. Short text is returned unchanged. */
internal fun capToolResult(text: String, limit: Int = FALLBACK_TOOL_RESULT_CHARS): String {
    if (text.length <= limit) return text
    val shown = limit.coerceAtLeast(0)
    return text.take(shown) + toolResultTruncationNote(shown, text.length)
}
