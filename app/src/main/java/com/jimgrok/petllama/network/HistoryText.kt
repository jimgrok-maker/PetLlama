package com.jimgrok.petllama.network

/** How much of an old tool result later rounds and later turns may see.
 * Raised so large source files stay available with a 512k context window. */
internal const val HISTORY_TOOL_CHARS = 100_000

/**
 * Fallback cut for one user or assistant message when the context length
 * is unknown. A known context uses [messageCharCap] instead.
 */
internal const val HISTORY_MESSAGE_CHARS = 6_000

/**
 * Keeps the start of [text] and says how much was left out.
 * Short text is returned unchanged.
 */
internal fun capHistoryText(text: String, limit: Int, note: String): String {
    if (text.length <= limit) return text
    val extra = text.length - limit
    val cut = text.take(limit) + "\n…($note, $extra characters left out)"
    return if (cut.length < text.length) cut else text
}

/**
 * A tool result the model can read on a later turn, without the raw arguments.
 * The body stays whole here. [fitToolResultsToBudget] shortens it only when
 * the request would not fit.
 */
internal fun toolHistoryNote(name: String?, content: String): String {
    val label = name?.takeIf { it.isNotBlank() } ?: "tool"
    return "Tool result from $label:\n$content"
}

/** Characters the prompt may use: context length minus the reply reserve. */
internal fun promptCharBudget(contextTokens: Int?, maxTokens: Int?): Int? {
    if (contextTokens == null || contextTokens <= 0) return null
    val reserve = replyReserveTokens(contextTokens, maxTokens)
    return tokensToChars((contextTokens - reserve).coerceAtLeast(0))
}

internal fun requestCharCount(messages: List<Msg>): Int {
    var chars = 0
    for (msg in messages) {
        chars += msg.content?.length ?: 0
        for (call in msg.toolCalls.orEmpty()) {
            chars += call.id.length + call.function.name.length + call.function.arguments.length
        }
    }
    return chars
}

/**
 * Returns a copy of [messages] for the next request.
 * Tool results stay whole while the request fits in context minus the reply reserve.
 * If it does not fit, the oldest tool result is shortened first.
 * The input list is not changed.
 * When the context length is unknown, each tool result is capped at [unknownCap].
 */
internal fun fitToolResultsToBudget(
    messages: List<Msg>,
    contextTokens: Int?,
    maxTokens: Int?,
    unknownCap: Int = HISTORY_TOOL_CHARS
): List<Msg> {
    val fitted = messages.toMutableList()
    val budget = promptCharBudget(contextTokens, maxTokens)
    if (budget == null) {
        for (index in fitted.indices) {
            if (!isToolPayload(fitted[index])) continue
            val content = fitted[index].content ?: continue
            val capped = capHistoryText(content, unknownCap, "tool result shortened")
            if (capped != content) fitted[index] = fitted[index].copy(content = capped)
        }
        return fitted
    }
    val indexes = fitted.indices.filter { isToolPayload(fitted[it]) }
    for (index in indexes) {
        val overflow = requestCharCount(fitted) - budget
        if (overflow <= 0) break
        val content = fitted[index].content ?: continue
        val shortened = shortenOldestTool(content, overflow)
        if (shortened != content) fitted[index] = fitted[index].copy(content = shortened)
    }
    return fitted
}

private fun isToolPayload(message: Msg): Boolean {
    if (message.role == "tool") return true
    val content = message.content ?: return false
    return message.role == "user" && content.startsWith("Tool result from ")
}

/** Cuts [overflow] characters from the start-kept tool text, including the note. */
private fun shortenOldestTool(content: String, overflow: Int): String {
    if (overflow <= 0 || content.isEmpty()) return content
    val noteSlack = 80
    var keep = (content.length - overflow - noteSlack).coerceAtLeast(0)
    var shortened = toolShortText(content, keep)
    var guard = 0
    while (content.length - shortened.length < overflow && keep > 0 && guard < 4) {
        keep = (keep - (overflow - (content.length - shortened.length))).coerceAtLeast(0)
        shortened = toolShortText(content, keep)
        guard++
    }
    return if (shortened.length < content.length) shortened else content
}

private fun toolShortText(content: String, keep: Int): String {
    if (keep >= content.length) return content
    val shown = keep.coerceAtLeast(0)
    return content.take(shown) + "\n…(earlier tool result shortened, ${content.length - shown} characters left out)"
}
