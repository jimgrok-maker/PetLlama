package com.jimgrok.petllama.ui.chat

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.jimgrok.petllama.GenerationGuard
import com.jimgrok.petllama.PetLlamaApp
import com.jimgrok.petllama.data.ConversationEntity
import com.jimgrok.petllama.data.Db
import com.jimgrok.petllama.data.McpServerEntity
import com.jimgrok.petllama.data.MessageEntity
import com.jimgrok.petllama.data.ServerEntity
import com.jimgrok.petllama.network.ChatRequest
import com.jimgrok.petllama.network.currentDateTimeNote
import com.jimgrok.petllama.network.KeyValueStore
import com.jimgrok.petllama.network.SamplingPreset
import com.jimgrok.petllama.network.StoredChatParams
import com.jimgrok.petllama.network.StreamEvent
import com.jimgrok.petllama.network.CompletionStats
import com.jimgrok.petllama.network.DEFAULT_MAX_TOOL_CALLS
import com.jimgrok.petllama.network.ExposedTool
import com.jimgrok.petllama.network.LiveTokenSpeed
import com.jimgrok.petllama.network.LlamaClient
import com.jimgrok.petllama.network.McpClient
import com.jimgrok.petllama.network.McpTool
import com.jimgrok.petllama.network.ModelInfo
import com.jimgrok.petllama.network.Msg
import com.jimgrok.petllama.network.ToolCatalog
import com.jimgrok.petllama.network.effectiveContextLength
import com.jimgrok.petllama.network.explain
import com.jimgrok.petllama.network.isContextLengthError
import com.jimgrok.petllama.network.ReasoningChoice
import com.jimgrok.petllama.network.parseContextSize
import com.jimgrok.petllama.network.pickModelContextLength
import com.jimgrok.petllama.network.reasoningChoicesFromProps
import com.jimgrok.petllama.network.resolveChatParams
import com.jimgrok.petllama.network.runToolLoop
import com.jimgrok.petllama.network.samplingFieldsFor
import com.jimgrok.petllama.network.saveChatParams
import com.jimgrok.petllama.network.withReasoning
import com.jimgrok.petllama.network.toUserMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class UiMessage(
    val id: Long,
    val role: String,
    val content: String,
    val isStreaming: Boolean = false,
    val toolName: String? = null,
    val toolArgs: String? = null,
    val reasoning: String? = null,
    val toolError: Boolean = false,
    /** True after Compact: still shown, but not sent to the model. */
    val omittedFromModel: Boolean = false,
    /** The "Conversation compacted" card. Sent in place of older turns. */
    val isSummary: Boolean = false
)

class ChatViewModel : ViewModel() {

    data class UiState(
        val server: ServerEntity? = null,
        val models: List<ModelInfo> = emptyList(),
        val selectedModel: String = "",
        val messages: List<UiMessage> = emptyList(),
        val streaming: Boolean = false,
        val error: String? = null,
        val conversations: List<ConversationEntity> = emptyList(),
        val activeConversationId: Long? = null,
        // params
        val samplingPreset: String = SamplingPreset.Qwen4Thinking.id,
        val temperature: Float = 1.0f,
        val topP: Float = 0.95f,
        val topK: Int = 20,
        val minP: Float = 0.0f,
        val presencePenalty: Float = 0.0f,
        val preserveThinking: Boolean = false,
        /** Null means Auto: the request omits max_tokens so reasoning models are not cut off. */
        val maxTokens: Int? = null,
        val maxToolCalls: Int = DEFAULT_MAX_TOOL_CALLS,
        val systemPrompt: String = "",
        /** Id of a [ReasoningChoice]. "default" adds nothing to the request. */
        val reasoningLevel: String = ReasoningChoice.Default.id,
        val reasoningChoices: List<ReasoningChoice> = ReasoningChoice.fallback,
        /** When on, enabled MCP servers are offered to the model for this chat. */
        val toolsEnabled: Boolean = true,
        val tokensPerSecond: Double? = null,
        val promptPerSecond: Double? = null,
        val speedLive: Boolean = false,
        val usedTokens: Int? = null,
        val contextSize: Int? = null,
        /** Shown when a reply stops because it used the tool-call limit. */
        val toolNotice: String? = null,
        /** Summarize older turns before the next send once the meter is near full. */
        val autoCompact: Boolean = true,
        /** Fresh local clock on each request. Not written into the saved chat. */
        val includeCurrentDateTime: Boolean = true,
        /** True while the summary request is running. */
        val compacting: Boolean = false
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /**
     * Sends are not tied to the screen loader. Cancelling a /props read or
     * reloading models must not cancel MCP initialize.
     */
    private val generationScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e ->
            _state.update {
                it.copy(
                    streaming = false,
                    compacting = false,
                    speedLive = false,
                    error = e.toUserMessage()
                )
            }
        }
    )
    private var streamJob: Job? = null
    /** Bumped for every send/compact so a cancelled job cannot unlock a newer one. */
    private var generationEpoch = 0
    private var loadJob: Job? = null
    private var propsJob: Job? = null
    private var nextTempId = -1L
    private val liveSpeed = LiveTokenSpeed()
    private var contextLoadedFor: Long? = null

    /** n_ctx from /props or /slots. Null on backends that do not have those. */
    private var propsContext: Int? = null

    /** Brief guard (ms) after Send starts so a stray tap on the swapping button does not abort immediately. */
    private var stopAllowedAtElapsedMs: Long = 0L
    /** Parsed /props, reused when the user switches models on the same server. */
    private var cachedPropsJson: String? = null
    private var cachedPropsServerId: Long? = null
    private val reasoningByModel = mutableMapOf<String, List<ReasoningChoice>>()

    fun init(serverId: Long) {
        // The screen calls this again after rotation or returning from ServersScreen.
        // Keep the existing loader unless the server URL or API key changed.
        if (loadJob?.isActive == true && _state.value.server?.id == serverId) {
            viewModelScope.launch {
                val server = Db.servers.getById(serverId) ?: return@launch
                val prev = _state.value.server
                val endpointChanged = prev == null || prev.url != server.url || prev.apiKey != server.apiKey
                _state.update { it.copy(server = server) }
                if (endpointChanged) {
                    contextLoadedFor = null
                    propsContext = null
                    _state.update { it.copy(models = emptyList(), selectedModel = "") }
                    startLoad(serverId)
                } else {
                    publishContext()
                    applyReasoningForCurrentModel()
                }
            }
            return
        }
        if (contextLoadedFor != serverId) {
            propsContext = null
        }
        startLoad(serverId)
    }

    private fun startLoad(serverId: Long) {
        loadJob?.cancel()
        propsJob?.cancel()
        loadJob = viewModelScope.launch {
            val server = Db.servers.getById(serverId) ?: return@launch
            _state.update { it.copy(server = server) }
            publishContext()
            try {
                val models = LlamaClient(server).listModels()
                _state.update { s ->
                    val chosen = if (s.selectedModel.isNotEmpty() && models.any { it.id == s.selectedModel }) {
                        s.selectedModel
                    } else {
                        models.firstOrNull()?.id ?: ""
                    }
                    s.copy(
                        models = models,
                        selectedModel = chosen,
                        error = if (s.error?.startsWith("Failed to load models") == true) null else s.error
                    )
                }
                restoreParamsForSelection()
                publishContext()
                applyReasoningForCurrentModel()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(error = "Failed to load models: ${e.message}") }
            }
            Db.conversations.observeAll(serverId).collect { convs ->
                _state.update { it.copy(conversations = convs) }
            }
        }
        // /props can block. It is its own job so cancelling it cannot cancel a send,
        // and cancellation must not be swallowed into the model loader.
        propsJob = viewModelScope.launch {
            if (contextLoadedFor == serverId) return@launch
            val server = Db.servers.getById(serverId) ?: return@launch
            val client = LlamaClient(server)
            val props = try {
                client.propsJson()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            cachedPropsJson = props
            cachedPropsServerId = serverId
            val nCtx = try {
                props?.let { parseContextSize(it) } ?: client.slotsContext()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            contextLoadedFor = serverId
            propsContext = nCtx
            publishContext()
            rememberReasoning(serverId, _state.value.selectedModel, reasoningChoicesFromProps(props))
        }
    }

    fun selectModel(id: String) {
        _state.update { it.copy(selectedModel = id, error = null) }
        restoreParamsForSelection()
        publishContext()
        applyReasoningForCurrentModel()
    }

    private fun rememberReasoning(serverId: Long, modelId: String, choices: List<ReasoningChoice>) {
        reasoningByModel[reasoningKey(serverId, modelId)] = choices
        val st = _state.value
        if (st.server?.id != serverId) return
        if (modelId.isNotEmpty() && st.selectedModel.isNotEmpty() && st.selectedModel != modelId) return
        publishReasoning(choices)
    }

    private fun applyReasoningForCurrentModel() {
        val st = _state.value
        val serverId = st.server?.id ?: return
        val modelId = st.selectedModel
        val exact = reasoningByModel[reasoningKey(serverId, modelId)]
        val fromProps = if (cachedPropsServerId == serverId) reasoningChoicesFromProps(cachedPropsJson) else null
        val choices = exact ?: fromProps ?: return
        if (modelId.isNotEmpty()) reasoningByModel[reasoningKey(serverId, modelId)] = choices
        publishReasoning(choices)
    }

    private fun publishReasoning(choices: List<ReasoningChoice>) {
        val current = _state.value.reasoningLevel
        val supported = choices.any { it.id == current }
        val level = if (supported) current else ReasoningChoice.Default.id
        _state.update { it.copy(reasoningChoices = choices, reasoningLevel = level) }
        if (!supported) persistChatParams()
    }

    private fun reasoningKey(serverId: Long, modelId: String) = "$serverId|$modelId"

    /** Manual size, then llama-server n_ctx, then the selected model's /v1/models length. */
    private fun publishContext() {
        val st = _state.value
        val detected = propsContext ?: pickModelContextLength(st.models, st.selectedModel)
        val size = effectiveContextLength(st.server?.contextLength, detected)
        _state.update { if (it.contextSize == size) it else it.copy(contextSize = size) }
    }

    fun newConversation() {
        val running = streamJob
        running?.cancel()
        viewModelScope.launch {
            running?.join()
            val serverId = _state.value.server?.id ?: return@launch
            val id = withContext(Dispatchers.IO) {
                Db.conversations.insert(
                    ConversationEntity(serverId = serverId, model = _state.value.selectedModel)
                )
            }
            _state.update {
                it.copy(
                    activeConversationId = id,
                    messages = emptyList(),
                    streaming = false,
                    error = null,
                    toolNotice = null,
                    usedTokens = null,
                    tokensPerSecond = null,
                    promptPerSecond = null,
                    speedLive = false
                )
            }
        }
    }

    fun openConversation(id: Long) {
        val running = streamJob
        running?.cancel()
        viewModelScope.launch {
            running?.join()
            val loaded = withContext(Dispatchers.IO) {
                Db.conversations.messagesFor(id) to Db.conversations.getById(id)
            }
            val msgs = loaded.first
            val ui = msgs.map { m ->
                        UiMessage(
                            id = m.id,
                            role = m.role,
                            content = m.content,
                            toolName = m.toolName,
                            toolArgs = m.toolArgs,
                            reasoning = m.reasoning,
                            toolError = m.toolError,
                            omittedFromModel = m.omittedFromModel,
                            isSummary = m.isSummary
                        )
                    }
            _state.update {
                it.copy(
                    activeConversationId = id,
                    messages = ui,
                    streaming = false,
                    error = null,
                    toolNotice = null,
                    usedTokens = loaded.second?.usedTokens?.takeIf { it > 0 } ?: estimateUsedTokens(ui).takeIf { it > 0 },
                    tokensPerSecond = null,
                    promptPerSecond = null,
                    speedLive = false
                )
            }
        }
    }

    fun deleteConversation(id: Long) {
        val deletingActive = _state.value.activeConversationId == id
        val running = if (deletingActive) streamJob else null
        if (deletingActive) {
            running?.cancel()
        }
        viewModelScope.launch {
            running?.join()
            val conv = withContext(Dispatchers.IO) { Db.conversations.getById(id) } ?: return@launch
            withContext(Dispatchers.IO) { Db.conversations.deleteConversation(conv) }
            if (_state.value.activeConversationId == id) {
                _state.update {
                    it.copy(
                        activeConversationId = null,
                        messages = emptyList(),
                        streaming = false,
                        toolNotice = null,
                        usedTokens = null,
                        tokensPerSecond = null,
                        promptPerSecond = null,
                        speedLive = false
                    )
                }
            }
        }
    }

    fun clearToolNotice() = _state.update { it.copy(toolNotice = null) }

    /** Writes the sheet in one step so the preset and the reasoning level stay together. */
    fun applyChatSettings(params: StoredChatParams) {
        val choice = _state.value.reasoningChoices.firstOrNull { it.id == params.reasoningLevel }
        applyStored(
            params.copy(
                reasoningLevel = choice?.id ?: ReasoningChoice.Default.id,
                maxTokens = params.maxTokens?.takeIf { it > 0 },
                maxToolCalls = params.maxToolCalls.coerceIn(1, 100)
            )
        )
        persistChatParams()
    }

    private fun restoreParamsForSelection() {
        val st = _state.value
        val url = st.server?.url?.trim().orEmpty()
        val model = st.selectedModel
        if (url.isBlank() || model.isBlank()) return
        val store = chatStore() ?: return
        val resolved = resolveChatParams(store, url, model)
        applyStored(resolved.params)
        if (resolved.migratedFromLegacy) persistChatParams()
    }

    private fun applyStored(params: StoredChatParams) {
        _state.update {
            it.copy(
                samplingPreset = params.preset.id,
                temperature = params.temperature,
                topP = params.topP,
                topK = params.topK,
                minP = params.minP,
                presencePenalty = params.presencePenalty,
                maxTokens = params.maxTokens,
                maxToolCalls = params.maxToolCalls,
                systemPrompt = params.systemPrompt,
                reasoningLevel = params.reasoningLevel,
                autoCompact = params.autoCompact,
                preserveThinking = params.preserveThinking,
                includeCurrentDateTime = params.includeCurrentDateTime
            )
        }
    }

    private fun persistChatParams() {
        val st = _state.value
        val url = st.server?.url ?: return
        val model = st.selectedModel
        val store = chatStore() ?: return
        saveChatParams(store, url, model, st.toStored())
    }

    private fun chatStore(): KeyValueStore? = runCatching {
        PrefsStore(PetLlamaApp.app.getSharedPreferences(CHAT_PARAMS_PREFS, Context.MODE_PRIVATE))
    }.getOrNull()

    fun setToolsEnabled(enabled: Boolean) = _state.update { it.copy(toolsEnabled = enabled) }
    fun clearError() = _state.update { it.copy(error = null) }

    /** Drops this user message and everything after it, then sends the edited text. */
    fun editAndResend(messageId: Long, newText: String) {
        if (newText.isBlank() || _state.value.streaming || _state.value.compacting) return
        val convId = _state.value.activeConversationId ?: return
        val idx = _state.value.messages.indexOfFirst { it.id == messageId }
        if (idx < 0) return
        val dropIds = _state.value.messages.drop(idx).map { it.id }.filter { it >= 0 }
        _state.update { st ->
            st.copy(
                streaming = true,
                error = null,
                toolNotice = null,
                messages = st.messages.take(idx)
            )
        }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val droppingSummary = _state.value.messages.any { it.id in dropIds && it.isSummary } ||
                        withContext(Dispatchers.IO) {
                            Db.conversations.messagesFor(convId).any { it.id in dropIds && it.isSummary }
                        }
                    if (dropIds.isNotEmpty()) Db.conversations.deleteMessagesByIds(dropIds)
                    if (droppingSummary) Db.conversations.clearOmitted(convId)
                    droppingSummary
                }.also { droppingSummary ->
                    if (droppingSummary) {
                        _state.update { st ->
                            st.copy(messages = st.messages.map { it.copy(omittedFromModel = false) })
                        }
                    }
                }
                val auto = needsAutoCompact(_state.value)
                launchSendJob(newText, reuseExistingUser = false, presetConvId = convId, autoCompactFirst = auto)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(streaming = false, error = e.toUserMessage()) }
            }
        }
    }

    /** Deletes the reply after the last user message and asks the model again. */
    fun regenerate() {
        if (_state.value.streaming || _state.value.compacting) return
        val messages = _state.value.messages
        val lastUserIdx = messages.indexOfLast { it.role == "user" && it.id >= 0 && !it.isSummary }
        if (lastUserIdx < 0) return
        val convId = _state.value.activeConversationId ?: return
        val lastUser = messages[lastUserIdx]
        val dropIds = messages.drop(lastUserIdx + 1).map { it.id }.filter { it >= 0 }
        _state.update { st ->
            st.copy(
                streaming = true,
                error = null,
                toolNotice = null,
                messages = st.messages.take(lastUserIdx + 1)
            )
        }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (dropIds.isNotEmpty()) Db.conversations.deleteMessagesByIds(dropIds)
                }
                val auto = needsAutoCompact(_state.value)
                launchSendJob(lastUser.content, reuseExistingUser = true, presetConvId = convId, autoCompactFirst = auto)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(streaming = false, error = e.toUserMessage()) }
            }
        }
    }

    fun continueReply() {
        if (_state.value.streaming || _state.value.compacting) return
        send("Continue.")
    }

    fun stop() {
        if (SystemClock.elapsedRealtime() < stopAllowedAtElapsedMs) return
        val job = streamJob
        if (job == null || !job.isActive) {
            _state.update { it.copy(streaming = false, compacting = false, speedLive = false) }
            return
        }
        job.cancel()
    }

    override fun onCleared() {
        generationScope.cancel()
        super.onCleared()
    }

    private fun tempId(): Long = nextTempId--

    private suspend fun persistMessage(message: MessageEntity): Long =
        withContext(Dispatchers.IO) { Db.conversations.insertMessage(message) }

    private fun applyServerStats(stats: CompletionStats, convId: Long) {
        if (_state.value.activeConversationId != convId) {
            stats.usedTokens?.takeIf { it > 0 }?.let { persistUsedTokens(convId, it) }
            return
        }
        _state.update { st ->
            st.copy(
                tokensPerSecond = stats.predictedPerSecond ?: st.tokensPerSecond,
                promptPerSecond = stats.promptPerSecond ?: st.promptPerSecond,
                // Ignore a streamed 0 so it cannot wipe a real fill from this turn.
                usedTokens = stats.usedTokens?.takeIf { it > 0 } ?: st.usedTokens,
                speedLive = stats.predictedPerSecond == null
            )
        }
        stats.usedTokens?.takeIf { it > 0 }?.let { persistUsedTokens(convId, it) }
    }

    private fun persistUsedTokens(convId: Long, tokens: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val conv = Db.conversations.getById(convId) ?: return@launch
            Db.conversations.update(conv.copy(usedTokens = tokens))
        }
    }

    private fun appendAssistantChunk(convId: Long, chunk: String) {
        _state.update { st ->
            if (st.activeConversationId != convId) return@update st
            val list = st.messages.toMutableList()
            val idx = list.indexOfLast { it.isStreaming && it.role == "assistant" }
            if (idx >= 0) {
                list[idx] = list[idx].copy(content = list[idx].content + chunk)
            } else {
                list += UiMessage(tempId(), "assistant", chunk, isStreaming = true)
            }
            st.copy(messages = list)
        }
    }

    private suspend fun finishAssistantBubble(convId: Long) {
        val streaming = _state.value.messages.lastOrNull { it.isStreaming && it.role == "assistant" }
            ?: return
        val split = extractThinkTags(streaming.content)
        val reasoning = listOfNotNull(streaming.reasoning, split.reasoning.takeIf { it.isNotEmpty() })
            .joinToString("\n\n")
            .ifBlank { null }
        val answer = split.answer
        if (answer.isBlank() && reasoning.isNullOrBlank()) {
            _state.update { st -> st.copy(messages = st.messages.filterNot { it.id == streaming.id }) }
            return
        }
        val savedId = persistMessage(
            MessageEntity(
                conversationId = convId,
                role = "assistant",
                content = answer,
                reasoning = reasoning
            )
        )
        _state.update { st ->
            if (st.activeConversationId != convId) return@update st
            st.copy(messages = st.messages.map { msg ->
                if (msg.id == streaming.id) {
                    msg.copy(
                        id = savedId,
                        content = answer,
                        reasoning = reasoning,
                        isStreaming = false
                    )
                } else {
                    msg
                }
            })
        }
    }

    /** Saves a partial reply when Stop or a conversation switch removed the live bubble. */
    private suspend fun persistPartialAssistant(convId: Long, content: String, reasoning: String?) {
        val split = extractThinkTags(content)
        val think = listOfNotNull(reasoning, split.reasoning.takeIf { it.isNotEmpty() })
            .joinToString("\n\n")
            .ifBlank { null }
        val answer = split.answer
        if (answer.isBlank() && think.isNullOrBlank()) return
        persistMessage(
            MessageEntity(
                conversationId = convId,
                role = "assistant",
                content = answer,
                reasoning = think
            )
        )
    }

    private fun replaceAssistantContent(convId: Long, text: String) {
        _state.update { st ->
            if (st.activeConversationId != convId) return@update st
            val list = st.messages.toMutableList()
            val idx = list.indexOfLast { it.isStreaming && it.role == "assistant" }
            if (idx >= 0) list[idx] = list[idx].copy(content = text)
            st.copy(messages = list)
        }
    }

    private fun replaceAssistantReasoning(convId: Long, text: String) {
        _state.update { st ->
            if (st.activeConversationId != convId) return@update st
            val list = st.messages.toMutableList()
            val idx = list.indexOfLast { it.isStreaming && it.role == "assistant" }
            if (idx >= 0) list[idx] = list[idx].copy(reasoning = text.ifBlank { null })
            st.copy(messages = list)
        }
    }

    private fun appendReasoning(convId: Long, chunk: String) {
        _state.update { st ->
            if (st.activeConversationId != convId) return@update st
            val list = st.messages.toMutableList()
            val idx = list.indexOfLast { it.isStreaming && it.role == "assistant" }
            if (idx >= 0) {
                list[idx] = list[idx].copy(reasoning = (list[idx].reasoning ?: "") + chunk)
            } else {
                list += UiMessage(tempId(), "assistant", "", isStreaming = true, reasoning = chunk)
            }
            st.copy(messages = list)
        }
    }

    private suspend fun loadCatalog(sessions: MutableMap<Long, McpClient>): ToolCatalog? {
        val servers = withContext(Dispatchers.IO) { Db.mcp.listEnabled() }
        if (servers.isEmpty()) return null
        val groups = mutableListOf<Pair<McpServerEntity, List<McpTool>>>()
        val problems = mutableListOf<String>()
        for (server in servers) {
            val client = sessions.getOrPut(server.id) { McpClient(server) }
            try {
                groups += server to client.listTools()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sessions.remove(server.id)?.let { runCatching { it.close() } }
                problems += shortMcpProblem(server.name, e)
            }
        }
        if (problems.isNotEmpty()) {
            _state.update { it.copy(error = "Some MCP servers failed: ${problems.joinToString("; ")}") }
        }
        val catalog = ToolCatalog.from(groups)
        return catalog.takeIf { it.tools.isNotEmpty() }
    }

    fun send(text: String): Boolean {
        if (!canAcceptSend(text, _state.value.streaming, _state.value.compacting)) return false
        if (_state.value.server == null) {
            _state.update { it.copy(error = "Pick a server first.") }
            return false
        }
        val model = _state.value.selectedModel.ifEmpty { _state.value.models.firstOrNull()?.id }
        if (model == null) {
            _state.update { it.copy(error = "No model loaded on this server.") }
            return false
        }
        _state.update { it.copy(streaming = true, error = null, toolNotice = null) }
        val auto = needsAutoCompact(_state.value)
        launchSendJob(
            text,
            reuseExistingUser = false,
            presetConvId = _state.value.activeConversationId,
            autoCompactFirst = auto,
            saveUserFirst = auto
        )
        return true
    }

    /** Summarize older turns. Disabled while a reply or another compact is running. */
    fun compact() {
        if (_state.value.streaming || _state.value.compacting) return
        if (messagesToOmit(_state.value.messages).isEmpty()) {
            _state.update { it.copy(toolNotice = "Nothing older to compact yet.") }
            return
        }
        stopAllowedAtElapsedMs = SystemClock.elapsedRealtime() + 300L
        streamJob?.cancel()
        _state.update { it.copy(compacting = true, error = null) }
        val epoch = ++generationEpoch
        streamJob = generationScope.launch {
            try {
                compactConversation()
            } finally {
                if (generationEpoch == epoch) {
                    _state.update { it.copy(compacting = false, streaming = false, speedLive = false) }
                }
            }
        }
    }

    private fun needsAutoCompact(state: UiState): Boolean =
        state.autoCompact &&
            shouldAutoCompact(state.usedTokens, state.contextSize, enabled = true) &&
            messagesToOmit(state.messages).isNotEmpty()

    /**
     * Asks the current model for a summary, then marks older rows as omitted
     * and inserts one summary card ahead of the last couple of turns.
     * Returns false when there is nothing to compact or the summary fails.
     */
    private fun rebuildOutgoing(): List<Msg> {
        val s = _state.value
        return outgoingMessages(
            s.messages,
            s.systemPrompt,
            contextTokens = s.contextSize,
            promptTokens = s.usedTokens,
            maxTokens = s.maxTokens,
            preserveThinking = s.preserveThinking,
            dateTimeNote = if (s.includeCurrentDateTime) currentDateTimeNote() else null
        )
    }

    private suspend fun compactConversation(stayStreaming: Boolean = false): Boolean {
        val s = _state.value
        val server = s.server
        if (server == null) {
            _state.update { it.copy(compacting = false, streaming = if (stayStreaming) it.streaming else false, error = "Pick a server first.") }
            return false
        }
        val model = s.selectedModel.ifEmpty { s.models.firstOrNull()?.id }
        if (model == null) {
            _state.update { it.copy(compacting = false, streaming = if (stayStreaming) it.streaming else false, error = "No model loaded on this server.") }
            return false
        }
        val omit = messagesToOmit(s.messages)
        if (omit.isEmpty()) {
            _state.update { it.copy(compacting = false, toolNotice = "Nothing older to compact yet.") }
            return false
        }
        val convId = s.activeConversationId
        if (convId == null) {
            _state.update { it.copy(compacting = false, streaming = if (stayStreaming) it.streaming else false) }
            return false
        }
        _state.update { it.copy(compacting = true, error = null) }
        try {
            val choice = summaryReasoningChoice(s.reasoningChoices)
            var history = fitSummaryMessages(
                outgoingMessages(
                    s.messages,
                    s.systemPrompt,
                    contextTokens = s.contextSize,
                    promptTokens = s.usedTokens,
                    maxTokens = SUMMARY_MAX_TOKENS,
                    preserveThinking = s.preserveThinking,
                    dateTimeNote = if (s.includeCurrentDateTime) currentDateTimeNote() else null
                ),
                s.contextSize,
                SUMMARY_MAX_TOKENS
            )
            var summary = ""
            var lastError: Exception? = null
            for (attempt in 0 until 3) {
                val request = ChatRequest(
                    model = model,
                    messages = summaryRequestMessages(history),
                    stream = true,
                    temperature = 0.2f,
                    topP = s.topP,
                    maxTokens = SUMMARY_MAX_TOKENS
                ).withReasoning(choice)
                val summaryText = StringBuilder()
                val reasoningText = StringBuilder()
                try {
                    LlamaClient(server).streamChat(request).collect { event ->
                        when (event) {
                            is StreamEvent.Content -> summaryText.append(event.text)
                            is StreamEvent.Reasoning -> reasoningText.append(event.text)
                            else -> Unit
                        }
                    }
                    summary = summaryAnswer(summaryText.toString(), reasoningText.toString())
                    lastError = null
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    if (!isContextLengthError(e.explain()) || attempt == 2) throw e
                    history = fitSummaryMessages(history.drop(1), s.contextSize, SUMMARY_MAX_TOKENS)
                }
            }
            lastError?.let { throw it }
            if (summary.isBlank()) {
                _state.update {
                    it.copy(
                        compacting = false,
                        streaming = if (stayStreaming) it.streaming else false,
                        error = "The model returned an empty summary, so the chat was left as it is."
                    )
                }
                return false
            }
            val body = SUMMARY_PREFIX + summary
            val omitSet = omit.toSet()
            val newId = withContext(Dispatchers.IO) {
                val rows = Db.conversations.messagesFor(convId)
                val firstKeep = rows.firstOrNull { it.id !in omitSet && !it.omittedFromModel }
                val at = (firstKeep?.createdAt ?: System.currentTimeMillis()) - 1
                Db.conversations.compactMessages(
                    omit,
                    MessageEntity(
                        conversationId = convId,
                        role = "user",
                        content = body,
                        createdAt = at,
                        isSummary = true
                    )
                )
            }
            _state.update { st ->
                val marked = st.messages.map { msg ->
                    if (msg.id in omitSet) msg.copy(omittedFromModel = true) else msg
                }
                val card = UiMessage(id = newId, role = "user", content = body, isSummary = true)
                val idx = marked.indexOfFirst { !it.omittedFromModel && !it.isSummary }
                val next = marked.toMutableList()
                if (idx < 0) next += card else next.add(idx, card)
                val estimated = estimateUsedTokens(next).takeIf { it > 0 }
                st.copy(messages = next, compacting = false, usedTokens = estimated)
            }
            _state.value.usedTokens?.let { persistUsedTokens(convId, it) }
            return true
        } catch (e: CancellationException) {
            _state.update { it.copy(compacting = false, streaming = if (stayStreaming) it.streaming else false) }
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(compacting = false, streaming = if (stayStreaming) it.streaming else false, error = e.toUserMessage()) }
            return false
        }
    }

    private fun launchSendJob(
        text: String,
        reuseExistingUser: Boolean,
        presetConvId: Long?,
        autoCompactFirst: Boolean = false,
        saveUserFirst: Boolean = false
    ) {
        val s = _state.value
        val server = s.server
        if (server == null) {
            _state.update { it.copy(streaming = false) }
            return
        }
        val model = s.selectedModel.ifEmpty { s.models.firstOrNull()?.id }
        if (model == null) {
            _state.update { it.copy(streaming = false, error = "No model loaded on this server.") }
            return
        }

        stopAllowedAtElapsedMs = SystemClock.elapsedRealtime() + 300L
        streamJob?.cancel()
        val epoch = ++generationEpoch
        streamJob = generationScope.launch {
          try {
            val convId = presetConvId ?: withContext(Dispatchers.IO) {
                val id = Db.conversations.insert(
                    ConversationEntity(serverId = server.id, model = model)
                )
                _state.update { st ->
                    if (st.activeConversationId == null) st.copy(activeConversationId = id) else st
                }
                id
            }

            if (saveUserFirst && !reuseExistingUser) {
                val userMsg = MessageEntity(conversationId = convId, role = "user", content = text)
                val mid = persistMessage(userMsg)
                _state.update { st ->
                    val nextMsgs = if (st.activeConversationId == convId || st.activeConversationId == null) {
                        st.messages + UiMessage(mid, "user", text)
                    } else {
                        st.messages
                    }
                    st.copy(messages = nextMsgs, activeConversationId = st.activeConversationId ?: convId)
                }
            }

            if (autoCompactFirst) {
                _state.update { it.copy(streaming = false, compacting = true) }
                val ok = compactConversation()
                if (!ok || !isActive) return@launch
                _state.update { it.copy(streaming = true, error = null, toolNotice = null) }
            }

            if (!reuseExistingUser && !saveUserFirst) {
                val userMsg = MessageEntity(conversationId = convId, role = "user", content = text)
                val mid = persistMessage(userMsg)
                _state.update { st ->
                    val nextMsgs = if (st.activeConversationId == convId) {
                        st.messages + UiMessage(mid, "user", text)
                    } else {
                        st.messages
                    }
                    st.copy(messages = nextMsgs)
                }
            }

            val messages = outgoingMessages(
                _state.value.messages,
                s.systemPrompt,
                contextTokens = s.contextSize,
                promptTokens = s.usedTokens,
                maxTokens = s.maxTokens,
                preserveThinking = s.preserveThinking,
                dateTimeNote = if (s.includeCurrentDateTime) currentDateTimeNote() else null
            ).toMutableList()
            val client = LlamaClient(server)
            val sessions = mutableMapOf<Long, McpClient>()
            var toolBubbleId: Long? = null
            val pendingAnswer = StringBuilder()
            val pendingReasoning = StringBuilder()
            var pendingOpen = false

            var error: String? = null
            try {
                liveSpeed.reset()
                _state.update { it.copy(speedLive = true, tokensPerSecond = null, promptPerSecond = null) }
                val catalog = if (s.toolsEnabled) loadCatalog(sessions) else null
                GenerationGuard.start()
                val loop = runToolLoop(
                    llama = client,
                    messages = messages,
                    buildRequest = { msgs, tools -> buildChatRequest(model, msgs, tools, s) },
                    maxToolCalls = s.maxToolCalls,
                    contextTokens = s.contextSize,
                    maxTokens = s.maxTokens,
                    promptTokens = s.usedTokens,
                    beforeRound = {
                        if (!needsAutoCompact(_state.value)) null
                        else if (compactConversation(stayStreaming = true)) rebuildOutgoing() else null
                    },
                    recoverContext = {
                        if (messagesToOmit(_state.value.messages).isEmpty()) null
                        else if (compactConversation(stayStreaming = true)) rebuildOutgoing() else null
                    },
                    catalog = catalog,
                    callTool = { exposed: ExposedTool, args: String ->
                        val mcp = sessions.getOrPut(exposed.server.id) { McpClient(exposed.server) }
                        mcp.callTool(exposed.tool.name, args)
                    },
                    onContent = { chunk ->
                        pendingOpen = true
                        pendingAnswer.append(chunk)
                        appendAssistantChunk(convId, chunk)
                        val speed = liveSpeed.onContentDelta()
                        if (speed != null) {
                            _state.update { st ->
                                if (st.speedLive) st.copy(tokensPerSecond = speed) else st
                            }
                        }
                    },
                    onContentRevised = { revised ->
                        pendingAnswer.clear()
                        pendingAnswer.append(revised)
                        replaceAssistantContent(convId, revised)
                    },
                    onMetrics = { stats -> applyServerStats(stats, convId) },
                    onReasoning = { chunk ->
                        pendingOpen = true
                        pendingReasoning.append(chunk)
                        appendReasoning(convId, chunk)
                    },
                    onReasoningRevised = { revised ->
                        pendingReasoning.clear()
                        pendingReasoning.append(revised)
                        replaceAssistantReasoning(convId, revised)
                    },
                    onRoundDone = {
                        finishAssistantBubble(convId)
                        pendingAnswer.clear()
                        pendingReasoning.clear()
                        pendingOpen = false
                        liveSpeed.reset()
                        _state.update { it.copy(speedLive = false) }
                    },
                    onToolStart = { serverName, toolName, arguments ->
                        val id = tempId()
                        toolBubbleId = id
                        _state.update { st ->
                            if (st.activeConversationId != convId) return@update st
                            st.copy(
                                messages = st.messages + UiMessage(
                                    id = id,
                                    role = "tool",
                                    content = "Running…",
                                    isStreaming = true,
                                    toolName = "$serverName / $toolName",
                                    toolArgs = arguments
                                )
                            )
                        }
                    },
                    onToolResult = { trace ->
                        val id = toolBubbleId ?: tempId()
                        val savedId = persistMessage(
                            MessageEntity(
                                conversationId = convId,
                                role = "tool",
                                content = trace.result,
                                toolName = "${trace.serverName} / ${trace.toolName}",
                                toolArgs = trace.arguments,
                                toolError = trace.isError
                            )
                        )
                        _state.update { st ->
                            if (st.activeConversationId != convId) return@update st
                            val list = st.messages.toMutableList()
                            val idx = list.indexOfLast { it.id == id }
                            val bubble = UiMessage(
                                id = savedId,
                                role = "tool",
                                content = trace.result,
                                toolName = "${trace.serverName} / ${trace.toolName}",
                                toolArgs = trace.arguments,
                                toolError = trace.isError
                            )
                            if (idx >= 0) list[idx] = bubble else list += bubble
                            st.copy(messages = list)
                        }
                        toolBubbleId = null
                    }
                )
                if (loop.hitToolLimit) {
                    val cap = s.maxToolCalls.coerceIn(1, 100)
                    _state.update {
                        it.copy(
                            toolNotice = "Stopped after $cap tool calls. Send Continue, or raise Max tool calls in chat settings."
                        )
                    }
                }
            } catch (_: CancellationException) {
                // stop pressed — keep partial text and finished tool bubbles
            } catch (e: Exception) {
                error = e.toUserMessage()
            } finally {
                sessions.values.forEach { runCatching { it.close() } }
                GenerationGuard.stop()
                withContext(NonCancellable) {
                    val showingThisChat = _state.value.activeConversationId == convId &&
                        _state.value.messages.any { it.isStreaming && it.role == "assistant" }
                    runCatching {
                        if (showingThisChat) {
                            finishAssistantBubble(convId)
                        } else if (pendingOpen) {
                            persistPartialAssistant(
                                convId,
                                pendingAnswer.toString(),
                                pendingReasoning.toString().ifBlank { null }
                            )
                        }
                    }.onFailure { saveError ->
                        if (error == null) error = saveError.toUserMessage()
                    }
                    if (generationEpoch == epoch) {
                        _state.update { st ->
                            st.copy(
                                messages = st.messages.filterNot { it.isStreaming && it.role == "tool" && it.content == "Running…" },
                                streaming = false,
                                compacting = false,
                                speedLive = false,
                                error = error ?: st.error
                            )
                        }
                    }
                    withContext(Dispatchers.IO) {
                        val conv = Db.conversations.getById(convId)
                        if (conv != null) {
                            Db.conversations.update(
                                conv.copy(
                                    updatedAt = System.currentTimeMillis(),
                                    title = if (conv.title == "New chat") text.take(40) else conv.title
                                )
                            )
                        }
                    }
                }
            }
          } catch (e: CancellationException) {
              if (generationEpoch == epoch) {
                  _state.update { it.copy(streaming = false, compacting = false, speedLive = false) }
              }
              throw e
          } catch (e: Exception) {
              if (generationEpoch == epoch) {
                  _state.update {
                      it.copy(streaming = false, compacting = false, speedLive = false, error = e.toUserMessage())
                  }
              }
          } finally {
              if (generationEpoch == epoch) {
                  _state.update { st ->
                      if (st.streaming || st.compacting) {
                          st.copy(streaming = false, compacting = false, speedLive = false)
                      } else {
                          st
                      }
                  }
              }
          }
        }
    }

    private fun buildChatRequest(
        model: String,
        messages: List<Msg>,
        tools: List<com.jimgrok.petllama.network.ToolSpec>?,
        state: UiState
    ): ChatRequest {
        val fields = samplingFieldsFor(
            SamplingPreset.fromId(state.samplingPreset),
            state.temperature,
            state.topP,
            state.topK,
            state.minP,
            state.presencePenalty
        )
        val choice = state.reasoningChoices.firstOrNull { it.id == state.reasoningLevel }
            ?: ReasoningChoice.Default
        return ChatRequest(
            model = model,
            messages = messages,
            stream = true,
            temperature = fields.temperature,
            topP = fields.topP,
            topK = fields.topK,
            minP = fields.minP,
            presencePenalty = fields.presencePenalty,
            maxTokens = state.maxTokens,
            tools = tools
        ).withReasoning(choice, preserveThinking = state.preserveThinking)
    }

    private companion object {
        const val CHAT_PARAMS_PREFS = "petllama_chat_params"
    }
}

internal fun canAcceptSend(text: String, streaming: Boolean, compacting: Boolean): Boolean =
    text.isNotBlank() && !streaming && !compacting

internal fun shortMcpProblem(serverName: String, error: Throwable): String {
    val raw = error.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
        .ifBlank { error.javaClass.simpleName }
    return "$serverName: ${raw.take(140)}"
}

private fun ChatViewModel.UiState.toStored() = StoredChatParams(
    preset = SamplingPreset.fromId(samplingPreset),
    temperature = temperature,
    topP = topP,
    topK = topK,
    minP = minP,
    presencePenalty = presencePenalty,
    maxTokens = maxTokens,
    maxToolCalls = maxToolCalls,
    systemPrompt = systemPrompt,
    reasoningLevel = reasoningLevel,
    autoCompact = autoCompact,
    preserveThinking = preserveThinking,
    includeCurrentDateTime = includeCurrentDateTime
)

private class PrefsStore(private val prefs: SharedPreferences) : KeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun getFloat(key: String, default: Float): Float =
        if (prefs.contains(key)) prefs.getFloat(key, default) else default
    override fun getInt(key: String, default: Int): Int =
        if (prefs.contains(key)) prefs.getInt(key, default) else default
    override fun getBoolean(key: String, default: Boolean): Boolean =
        if (prefs.contains(key)) prefs.getBoolean(key, default) else default
    override fun contains(key: String): Boolean = prefs.contains(key)
    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }
}
