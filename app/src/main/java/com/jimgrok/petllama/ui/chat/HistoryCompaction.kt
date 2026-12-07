package com.jimgrok.petllama.ui.chat

import com.jimgrok.petllama.network.Msg
import com.jimgrok.petllama.network.ReasoningChoice
import com.jimgrok.petllama.network.capHistoryText
import com.jimgrok.petllama.network.messageCharCap
import com.jimgrok.petllama.network.toolHistoryNote

/** How many recent user turns stay verbatim after Compact. */
internal const val KEEP_RECENT_TURNS = 2

/** Auto-compact starts once the meter reaches this fraction of the context. */
internal const val AUTO_COMPACT_AT = 0.85f

internal const val SUMMARY_PREFIX = "Summary of earlier conversation:\n"

internal val SUMMARY_PROMPT =
    "Summarize the conversation so far so it can continue later.\n" +
        "Keep key facts, decisions, open questions, code and file names, and user preferences.\n" +
        "Be concise. Do not call tools."

/**
 * Ids of messages that Compact should stop sending.
 * The last [keepTurns] user turns, and everything after the start of that
 * window, stay. Already-omitted rows and the in-progress bubble are skipped.
 * An existing summary is omitted too, so the next summary replaces it.
 */
internal fun messagesToOmit(messages: List<UiMessage>, keepTurns: Int = KEEP_RECENT_TURNS): List<Long> {
    val active = messages.filter { it.id >= 0 && !it.omittedFromModel && !it.isStreaming }
    val userTurns = active.filter { !it.isSummary && it.role == "user" }
    if (userTurns.size <= keepTurns) return emptyList()
    val cutId = userTurns[userTurns.size - keepTurns].id
    val cutIndex = active.indexOfFirst { it.id == cutId }
    if (cutIndex <= 0) return emptyList()
    return active.take(cutIndex).map { it.id }
}

/** True when the meter is at or past [AUTO_COMPACT_AT] and the setting is on. */
internal fun shouldAutoCompact(usedTokens: Int?, contextSize: Int?, enabled: Boolean): Boolean {
    if (!enabled || usedTokens == null || contextSize == null || contextSize <= 0) return false
    return usedTokens.toFloat() / contextSize.toFloat() >= AUTO_COMPACT_AT
}

/** Off when the model template supports it. Otherwise leave the request unchanged. */
internal fun summaryReasoningChoice(choices: List<ReasoningChoice>): ReasoningChoice =
    choices.firstOrNull { it.id == "off" } ?: ReasoningChoice.Default

internal fun summaryRequestMessages(history: List<Msg>): List<Msg> =
    history + Msg("user", SUMMARY_PROMPT)

/**
 * What the model actually sees.
 * Compacted rows are skipped. One summary stands in for them.
 * Reasoning is never copied back. Huge answers and tool pages are shortened.
 */
internal fun outgoingMessages(
    history: List<UiMessage>,
    systemPrompt: String,
    limit: Int = 20,
    contextTokens: Int? = null,
    promptTokens: Int? = null,
    maxTokens: Int? = null
): List<Msg> {
    val sendable = history.filter { it.id >= 0 && !it.omittedFromModel && !it.isStreaming }
    val msgs = ArrayList<Msg>(sendable.size + 2)
    if (systemPrompt.isNotBlank()) msgs += Msg("system", systemPrompt)
    val summary = sendable.lastOrNull { it.isSummary && it.content.isNotBlank() }
    if (summary != null) msgs += Msg("user", summary.content)
    val messageLimit = messageCharCap(contextTokens, promptTokens, maxTokens)
    sendable.filter { !it.isSummary && it.content.isNotBlank() }.takeLast(limit).forEach { message ->
        msgs += when (message.role) {
            "tool" -> Msg("user", toolHistoryNote(message.toolName, message.content))
            "assistant" -> {
                val split = extractThinkTags(message.content)
                val answer = if (split.reasoning.isNotEmpty()) split.answer else message.content
                if (answer.isBlank()) return@forEach
                Msg(message.role, capHistoryText(answer, messageLimit, "message shortened"))
            }
            else -> Msg(message.role, capHistoryText(message.content, messageLimit, "message shortened"))
        }
    }
    return msgs
}
