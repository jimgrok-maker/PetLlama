package com.jimgrok.petllama.ui.chat

import com.jimgrok.petllama.network.Msg
import com.jimgrok.petllama.network.ReasoningChoice
import com.jimgrok.petllama.network.capHistoryText
import com.jimgrok.petllama.network.freeContextTokens
import com.jimgrok.petllama.network.messageCharCap
import com.jimgrok.petllama.network.tokensToChars
import com.jimgrok.petllama.network.estimateTokens
import com.jimgrok.petllama.network.fitToolResultsToBudget
import com.jimgrok.petllama.network.promptCharBudget
import com.jimgrok.petllama.network.requestCharCount
import com.jimgrok.petllama.network.toolHistoryNote

/** How many recent user turns stay verbatim after Compact. */
internal const val KEEP_RECENT_TURNS = 1

/** Room for the summary reply. Keeps a thinking model from running without a limit. */
internal const val SUMMARY_MAX_TOKENS = 1024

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
    if (userTurns.isEmpty()) return emptyList()
    if (userTurns.size > keepTurns) {
        val cutId = userTurns[userTurns.size - keepTurns].id
        val cutIndex = active.indexOfFirst { it.id == cutId }
        if (cutIndex <= 0) return emptyList()
        return active.take(cutIndex).map { it.id }
    }
    // One kept turn can still compact: drop older tool rounds and keep the
    // latest user message plus the latest assistant reply.
    val lastUserIndex = active.indexOfLast { !it.isSummary && it.role == "user" }
    val keptAssistantId = active.drop(lastUserIndex + 1).lastOrNull { it.role == "assistant" }?.id
    return active.filterIndexed { index, msg ->
        when {
            msg.isSummary -> true
            index < lastUserIndex -> true
            index == lastUserIndex -> false
            else -> msg.id != keptAssistantId
        }
    }.map { it.id }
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
 * Reasoning is left out unless [preserveThinking] is on. Huge answers,
 * saved reasoning, and tool pages are still shortened.
 */
internal fun outgoingMessages(
    history: List<UiMessage>,
    systemPrompt: String,
    limit: Int = Int.MAX_VALUE,
    contextTokens: Int? = null,
    promptTokens: Int? = null,
    maxTokens: Int? = null,
    preserveThinking: Boolean = false,
    dateTimeNote: String? = null
): List<Msg> {
    val sendable = history.filter { it.id >= 0 && !it.omittedFromModel && !it.isStreaming }
    val msgs = ArrayList<Msg>(sendable.size + 2)
    if (systemPrompt.isNotBlank()) msgs += Msg("system", systemPrompt)
    val summary = sendable.lastOrNull { it.isSummary && it.content.isNotBlank() }
    if (summary != null) msgs += Msg("user", summary.content)
    val messageLimit = messageCharCap(contextTokens, promptTokens, maxTokens)
    sendable.filter { message ->
        !message.isSummary && (
            message.content.isNotBlank() ||
                (preserveThinking && !message.reasoning.isNullOrBlank())
            )
    }.takeLast(limit).forEach { message ->
        msgs += when (message.role) {
            "tool" -> Msg("user", toolHistoryNote(message.toolName, message.content))
            "assistant" -> assistantHistoryMessage(
                message,
                preserveThinking,
                messageLimit,
                contextTokens,
                promptTokens,
                maxTokens
            ) ?: return@forEach
            else -> Msg(message.role, capHistoryText(message.content, messageLimit, "message shortened"))
        }
    }
    if (!dateTimeNote.isNullOrBlank()) msgs += Msg("system", dateTimeNote)
    return trimHistoryToBudget(fitToolResultsToBudget(msgs, contextTokens, maxTokens), contextTokens, maxTokens)
}

/**
 * Drops the oldest sendable rows, newest kept, until the request fits.
 * The summary and the latest user message stay.
 */
internal fun trimHistoryToBudget(messages: List<Msg>, contextTokens: Int?, maxTokens: Int?): List<Msg> {
    val budget = promptCharBudget(contextTokens, maxTokens) ?: return messages
    val fitted = messages.toMutableList()
    while (requestCharCount(fitted) > budget) {
        val latestUser = fitted.indexOfLast { it.role == "user" && !it.content.orEmpty().startsWith(SUMMARY_PREFIX) }
        val idx = fitted.indices.firstOrNull { i ->
            val msg = fitted[i]
            msg.role != "system" &&
                !msg.content.orEmpty().startsWith(SUMMARY_PREFIX) &&
                i != latestUser
        } ?: break
        fitted.removeAt(idx)
    }
    return fitted
}

/** Tokens already in the saved chat, used when the meter has no live count. */
internal fun estimateUsedTokens(messages: List<UiMessage>): Int {
    var chars = 0
    for (message in messages) {
        if (message.omittedFromModel || message.isStreaming) continue
        chars += message.content.length
        chars += message.reasoning?.length ?: 0
    }
    return estimateTokens(chars)
}

/** Summary text from a thinking model: answer first, then reasoning, with think tags removed. */
internal fun summaryAnswer(content: String, reasoning: String): String {
    val fromContent = extractThinkTags(content).answer.trim()
    if (fromContent.isNotEmpty()) return fromContent
    val fromReasoning = extractThinkTags(reasoning)
    return fromReasoning.answer.ifBlank { reasoning.trim() }.ifBlank { fromReasoning.reasoning }.trim()
}

/** Drops oldest summary input until it fits. The summary prompt itself stays. */
internal fun fitSummaryMessages(messages: List<Msg>, contextTokens: Int?, maxTokens: Int?): List<Msg> {
    val budget = promptCharBudget(contextTokens, maxTokens) ?: return messages
    val fitted = messages.toMutableList()
    while (requestCharCount(fitted) > budget && fitted.size > 1) {
        val idx = fitted.indexOfFirst { it !== fitted.last() && it.role != "system" }
        if (idx < 0) break
        fitted.removeAt(idx)
    }
    return fitted
}

private fun assistantHistoryMessage(
    message: UiMessage,
    preserveThinking: Boolean,
    messageLimit: Int,
    contextTokens: Int?,
    promptTokens: Int?,
    maxTokens: Int?
): Msg? {
    val split = extractThinkTags(message.content)
    val answer = if (!preserveThinking && split.reasoning.isNotEmpty()) split.answer else message.content
    val reasoning = if (preserveThinking) message.reasoning?.takeIf { it.isNotBlank() } else null
    if (answer.isBlank() && reasoning.isNullOrBlank()) return null
    val content = capHistoryText(answer, messageLimit, "message shortened")
    return Msg(
        role = message.role,
        content = content,
        reasoningContent = reasoning?.let { text ->
            val room = reasoningRoom(contextTokens, promptTokens, maxTokens, content.length, messageLimit)
            if (room <= 0) null else capHistoryText(text, room, "reasoning shortened")
        }
    )
}

/**
 * Saved reasoning was not in the metered prompt, so it only uses the free
 * context left after this message. Unknown context keeps the message cap.
 */
private fun reasoningRoom(
    contextTokens: Int?,
    promptTokens: Int?,
    maxTokens: Int?,
    contentChars: Int,
    messageLimit: Int
): Int {
    if (contextTokens == null || contextTokens <= 0) return messageLimit
    val freeChars = tokensToChars(freeContextTokens(contextTokens, promptTokens ?: 0, maxTokens))
    return (freeChars - contentChars.coerceAtLeast(0)).coerceAtLeast(0)
}
