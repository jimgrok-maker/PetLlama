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
 * A tool result the model can read on a later turn, without the raw arguments
 * and without a multi-page body.
 */
internal fun toolHistoryNote(name: String?, content: String): String {
    val label = name?.takeIf { it.isNotBlank() } ?: "tool"
    val capped = capHistoryText(content, HISTORY_TOOL_CHARS, "tool result shortened")
    val shortened = capped.length != content.length
    val title = if (shortened) {
        "Tool result from $label (shortened for context):"
    } else {
        "Tool result from $label:"
    }
    return "$title\n$capped"
}

/**
 * After a new tool result is appended, older tool messages in this turn's
 * request are shortened so the next round does not resend every full page.
 */
internal fun shrinkOlderToolResults(
    messages: MutableList<Msg>,
    keepFull: Int = 1,
    shortLimit: Int = HISTORY_TOOL_CHARS
) {
    val indexes = messages.indices.filter { messages[it].role == "tool" }
    for (index in indexes.dropLast(keepFull)) {
        val content = messages[index].content ?: continue
        val capped = capHistoryText(content, shortLimit, "earlier tool result shortened")
        if (capped != content) messages[index] = messages[index].copy(content = capped)
    }
}
