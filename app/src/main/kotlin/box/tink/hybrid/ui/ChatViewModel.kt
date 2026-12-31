package box.tink.hybrid.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import box.tink.hybrid.HybridApplication
import box.tink.hybrid.backend.BackendId
import box.tink.hybrid.backend.ChatMessage
import box.tink.hybrid.backend.ChatRole
import box.tink.hybrid.backend.LanHostPolicy
import box.tink.hybrid.backend.McpUrlResult
import box.tink.hybrid.backend.redactSecrets
import box.tink.hybrid.data.AppSettings
import box.tink.hybrid.data.DownloadProgress
import box.tink.hybrid.data.MessageEntity
import box.tink.hybrid.data.ModelStore
import box.tink.hybrid.data.StoredModel
import box.tink.hybrid.mcp.ApprovedMcpTool
import box.tink.hybrid.mcp.DiscoveredMcpTool
import box.tink.hybrid.mcp.McpServerConfig
import box.tink.hybrid.mcp.McpSettings
import box.tink.hybrid.mcp.McpSettingsCodec
import box.tink.hybrid.mcp.McpToolPolicy
import box.tink.hybrid.mcp.PendingToolApproval
import box.tink.hybrid.mcp.ToolActivity
import box.tink.hybrid.mcp.ToolChatCallbacks
import box.tink.hybrid.mcp.ToolChatRunner
import box.tink.hybrid.mcp.ToolChatSnapshot
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class UiMessage(
  val id: String,
  val role: ChatRole,
  val content: String,
  val backendName: String?,
)

data class ChatUiState(
  val messages: List<UiMessage> = emptyList(),
  val draft: String = "",
  val sending: Boolean = false,
  val downloading: Boolean = false,
  val error: String? = null,
  val notice: String? = null,
  val settings: AppSettings = AppSettings(),
  val models: List<StoredModel> = emptyList(),
  val ollamaModels: List<String> = emptyList(),
  val ollamaStatus: String? = null,
  val downloadBytes: Long? = null,
  val downloadTotal: Long? = null,
  val showSizeWarning: SizeWarningAction? = null,
  val pendingImport: Boolean = false,
  val mcp: McpSettings = McpSettings(),
  val mcpHeaderDrafts: Map<String, String> = emptyMap(),
  val mcpDiscovering: Boolean = false,
  val mcpStatus: String? = null,
  val mcpTools: Map<String, List<DiscoveredMcpTool>> = emptyMap(),
  val mcpInvalidated: Map<String, List<String>> = emptyMap(),
  val mcpConsentServerId: String? = null,
  val liveAssistant: UiMessage? = null,
  val toolActivities: List<ToolActivity> = emptyList(),
  val pendingToolApproval: PendingToolApproval? = null,
  val pendingLlmPairingBackend: String? = null,
  val sequentialTrace: SequentialTrace? = null,
  val clearingHistory: Boolean = false,
)

sealed class SizeWarningAction {
  data object Import : SizeWarningAction()

  data class Download(val url: String) : SizeWarningAction()
}

class ChatViewModel(private val app: HybridApplication) : ViewModel() {
  private val initialMcp = app.settingsStore.loadMcpSettings()
  private val _state =
    MutableStateFlow(
      ChatUiState(
        settings = app.settingsStore.load(),
        mcp = initialMcp,
        mcpHeaderDrafts = initialMcp.servers.associate { it.id to McpSettingsCodec.formatHeaders(it.headers) },
      ),
    )
  val state: StateFlow<ChatUiState> = _state.asStateFlow()

  private val sendClearGate = ChatSendClearGate()
  private var sendJob: Job?
    get() = sendClearGate.sendJob
    set(value) {
      sendClearGate.sendJob = value
    }
  private var downloadJob: Job? = null
  private var sendGeneration: Int
    get() = sendClearGate.generation
    set(value) {
      // Generation is owned by ChatSendClearGate.
    }
  private var mcpDiscoverGeneration = 0
  private var pairingWait: CompletableDeferred<Boolean>? = null
  private var approvalWait: CompletableDeferred<Boolean>? = null
  private val turnController =
    ChatTurnController(
      RoomChatMessageStore(app.database.messages()),
      onStopBackend = { turn -> app.liteRtBackend.cancelOwnedTurn(turn) },
    )

  init {
    viewModelScope.launch {
      app.database.messages().observeAll().collect { rows ->
        _state.update { current ->
          current.copy(messages = rows.map { it.toUi() })
        }
      }
    }
    refreshModels()
  }

  fun onDraftChange(value: String) {
    _state.update { it.copy(draft = value) }
  }

  fun selectBackend(id: BackendId) {
    val next = _state.value.settings.copy(selectedBackend = id)
    persist(next)
  }

  fun updateSettings(transform: (AppSettings) -> AppSettings) {
    persist(transform(_state.value.settings))
  }

  fun setSequentialRefineEnabled(enabled: Boolean) {
    persist(_state.value.settings.copy(sequentialRefineEnabled = enabled))
  }

  fun send() {
    if (_state.value.clearingHistory) {
      val pendingClear = sendClearGate.clearJob
      viewModelScope.launch {
        pendingClear?.join()
        send()
      }
      return
    }
    val text = _state.value.draft.trim()
    if (text.isEmpty() || _state.value.sending) return
    val settings = app.settingsStore.load()
    persist(settings)
    val generation = sendClearGate.nextGeneration()
    app.liteRtBackend.bindOwner(generation)
    _state.update {
      it.copy(
        draft = "",
        sending = true,
        error = null,
        notice = null,
        liveAssistant = null,
        toolActivities = emptyList(),
        pendingToolApproval = null,
        pendingLlmPairingBackend = null,
        sequentialTrace = null,
      )
    }
    sendJob =
      viewModelScope.launch {
        val userId = UUID.randomUUID().toString()
        val assistantId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        app.database.messages().insert(
          MessageEntity(userId, ChatRole.USER.name, text, null, now),
        )
        val mcpSnapshot = app.settingsStore.loadMcpSettings()
        val supportsTools = app.router.supportsToolCalling(settings.selectedBackend)
        val mode =
          ChatTurnPlanner.mode(
            sequentialEnabled = settings.sequentialRefineEnabled,
            mcpToolsEnabled = mcpSnapshot.toolsEnabled,
            backendSupportsTools = supportsTools,
          )
        try {
          when (mode) {
            ChatTurnMode.SEQUENTIAL ->
              runSequentialTurn(
                settings = settings,
                userPrompt = text,
                assistantId = assistantId,
                now = now,
                generation = generation,
                mcpPausedNotice =
                  ChatTurnPlanner.mcpPausedNotice(
                    sequentialEnabled = true,
                    mcpToolsEnabled = mcpSnapshot.toolsEnabled,
                    backendSupportsTools = supportsTools,
                  ),
              )
            ChatTurnMode.TOOLS -> runToolTurn(settings, mcpSnapshot, assistantId, now, generation)
            ChatTurnMode.PLAIN -> runPlainTurn(settings, assistantId, now, generation)
          }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          _state.update { it.copy(error = e.message ?: "Unbekannter Fehler") }
        } finally {
          if (generation == sendGeneration) {
            pairingWait = null
            approvalWait = null
            _state.update {
              it.copy(
                sending = false,
                pendingToolApproval = null,
                pendingLlmPairingBackend = null,
                liveAssistant = null,
              )
            }
          }
        }
      }
  }

  fun cancel() {
    sendClearGate.cancelSend()
    pairingWait?.cancel()
    approvalWait?.cancel()
    pairingWait = null
    approvalWait = null
    app.liteRtBackend.cancel()
    _state.update {
      it.copy(
        sending = false,
        pendingToolApproval = null,
        pendingLlmPairingBackend = null,
        liveAssistant = null,
        toolActivities =
          it.toolActivities.map { activity ->
            if (
              activity.status == box.tink.hybrid.mcp.ToolActivityStatus.WAITING ||
                activity.status == box.tink.hybrid.mcp.ToolActivityStatus.APPROVED ||
                activity.status == box.tink.hybrid.mcp.ToolActivityStatus.RUNNING
            ) {
              activity.copy(status = box.tink.hybrid.mcp.ToolActivityStatus.CANCELLED)
            } else {
              activity
            }
          },
      )
    }
  }

  fun confirmLlmPairing() {
    pairingWait?.complete(true)
    pairingWait = null
    _state.update { it.copy(pendingLlmPairingBackend = null) }
  }

  fun declineLlmPairing() {
    pairingWait?.complete(false)
    pairingWait = null
    _state.update { it.copy(pendingLlmPairingBackend = null) }
  }

  fun approvePendingTool() {
    approvalWait?.complete(true)
    approvalWait = null
    _state.update { it.copy(pendingToolApproval = null) }
  }

  fun declinePendingTool() {
    approvalWait?.complete(false)
    approvalWait = null
    _state.update { it.copy(pendingToolApproval = null) }
  }

  fun clearHistory() {
    if (_state.value.clearingHistory) return
    val sending = _state.value.sending
    if (sending) {
      pairingWait?.cancel()
      approvalWait?.cancel()
      pairingWait = null
      approvalWait = null
      app.liteRtBackend.cancel()
    }
    _state.update {
      it.copy(
        sending = false,
        clearingHistory = true,
        liveAssistant = null,
        toolActivities = emptyList(),
        pendingToolApproval = null,
        pendingLlmPairingBackend = null,
        sequentialTrace = null,
      )
    }
    sendClearGate.launchClear(viewModelScope, sending) {
      try {
        app.database.messages().clear()
      } finally {
        _state.update { it.copy(clearingHistory = false) }
      }
    }
  }

  fun requestImport() {
    if (refuseWhileBusy()) return
    _state.update { it.copy(showSizeWarning = SizeWarningAction.Import) }
  }

  fun requestDownload() {
    if (refuseWhileBusy()) return
    val url = _state.value.settings.downloadUrl.ifBlank { ModelStore.DEFAULT_DOWNLOAD_URL }
    _state.update { it.copy(showSizeWarning = SizeWarningAction.Download(url)) }
  }

  fun dismissSizeWarning() {
    _state.update { it.copy(showSizeWarning = null, pendingImport = false) }
  }

  fun confirmSizeWarning() {
    when (val action = _state.value.showSizeWarning) {
      SizeWarningAction.Import ->
        _state.update { it.copy(showSizeWarning = null, pendingImport = true) }
      is SizeWarningAction.Download -> {
        _state.update { it.copy(showSizeWarning = null) }
        startDownload(action.url)
      }
      null -> Unit
    }
  }

  fun importConsumed() {
    _state.update { it.copy(pendingImport = false) }
  }

  fun importUri(uri: android.net.Uri) {
    if (refuseWhileBusy()) return
    viewModelScope.launch {
      try {
        app.liteRtBackend.unload()
        app.modelStore.importFromUri(uri)
        refreshModels()
        _state.update { it.copy(error = null, notice = "Modell importiert.") }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        _state.update { it.copy(error = e.message ?: "Import fehlgeschlagen.") }
      }
    }
  }

  fun deleteModels() {
    if (refuseWhileBusy()) return
    viewModelScope.launch {
      app.liteRtBackend.unload()
      app.modelStore.deleteAll()
      refreshModels()
      _state.update { it.copy(notice = "On-Device-Modell gelöscht.") }
    }
  }

  fun setMcpToolsEnabled(enabled: Boolean) {
    persistMcp(_state.value.mcp.copy(toolsEnabled = enabled))
  }

  fun addMcpServer() {
    val server =
      McpServerConfig(
        id = UUID.randomUUID().toString(),
        displayName = "MCP-Server",
        enabled = true,
      )
    persistMcp(_state.value.mcp.copy(servers = _state.value.mcp.servers + server))
    _state.update { it.copy(mcpHeaderDrafts = it.mcpHeaderDrafts + (server.id to "")) }
  }

  fun updateMcpServer(id: String, transform: (McpServerConfig) -> McpServerConfig) {
    val current = _state.value.mcp.servers.find { it.id == id } ?: return
    val next = transform(current)
    persistMcp(McpSettingsCodec.upsertServer(_state.value.mcp, next))
    if (current.url.trim() != next.url.trim()) {
      persistMcp(_state.value.mcp.copy(llmPairings = emptyList()))
      _state.update {
        it.copy(
          mcpTools = it.mcpTools - id,
          mcpInvalidated = it.mcpInvalidated - id,
          mcpStatus = "URL geändert. Zustimmung und Tool-Freigaben wurden zurückgesetzt.",
        )
      }
    }
  }

  fun updateMcpHeaderDraft(id: String, value: String) {
    _state.update { it.copy(mcpHeaderDrafts = it.mcpHeaderDrafts + (id to value)) }
  }

  fun saveMcpServer(id: String): Boolean {
    val current = _state.value.mcp.servers.find { it.id == id } ?: return false
    val headers = McpSettingsCodec.parseHeaders(_state.value.mcpHeaderDrafts[id].orEmpty())
    val resolved = LanHostPolicy.resolveMcp(current.url)
    if (current.url.isNotBlank() && resolved is McpUrlResult.Rejected) {
      _state.update { it.copy(error = resolved.reason, mcpStatus = resolved.reason) }
      return false
    }
    val storedUrl =
      if (resolved is McpUrlResult.Ok) resolved.endpoint.url else current.url.trim()
    persistMcp(
      McpSettingsCodec.upsertServer(
        _state.value.mcp,
        current.copy(url = storedUrl, headers = headers),
      ),
    )
    _state.update {
      it.copy(
        error = null,
        mcpStatus = "MCP-Server gespeichert. Es wurde keine Verbindung aufgebaut.",
      )
    }
    return true
  }

  fun removeMcpServer(id: String) {
    persistMcp(_state.value.mcp.copy(servers = _state.value.mcp.servers.filterNot { it.id == id }))
    _state.update {
      it.copy(
        mcpHeaderDrafts = it.mcpHeaderDrafts - id,
        mcpTools = it.mcpTools - id,
        mcpInvalidated = it.mcpInvalidated - id,
        mcpConsentServerId = if (it.mcpConsentServerId == id) null else it.mcpConsentServerId,
      )
    }
  }

  fun requestMcpDiscover(id: String) {
    if (_state.value.mcpDiscovering) return
    if (!saveMcpServer(id)) return
    val server = app.settingsStore.loadMcpSettings().servers.find { it.id == id } ?: return
    if (server.url.isBlank()) {
      _state.update { it.copy(error = "MCP-Server-URL fehlt.", mcpStatus = "MCP-Server-URL fehlt.") }
      return
    }
    val resolved = LanHostPolicy.resolveMcp(server.url)
    if (resolved is McpUrlResult.Rejected) {
      _state.update { it.copy(error = resolved.reason, mcpStatus = resolved.reason) }
      return
    }
    if (!server.consentGranted) {
      _state.update { it.copy(mcpConsentServerId = id, error = null) }
      return
    }
    discoverMcp(id)
  }

  fun dismissMcpConsent() {
    _state.update { it.copy(mcpConsentServerId = null) }
  }

  fun confirmMcpConsent() {
    if (_state.value.mcpDiscovering) return
    val id = _state.value.mcpConsentServerId ?: return
    val server = _state.value.mcp.servers.find { it.id == id } ?: return
    persistMcp(McpSettingsCodec.upsertServer(_state.value.mcp, server.copy(consentGranted = true)))
    _state.update { it.copy(mcpConsentServerId = null) }
    discoverMcp(id)
  }

  fun setMcpToolApproved(serverId: String, toolName: String, approved: Boolean) {
    val server = _state.value.mcp.servers.find { it.id == serverId } ?: return
    val discovered = _state.value.mcpTools[serverId]?.find { it.tool.name == toolName } ?: return
    if (approved && !discovered.eligible) return
    val nextApprovals =
      if (approved) {
        val approval = McpToolPolicy.approve(discovered) ?: return
        server.approvedTools.filterNot { it.name == toolName } + approval
      } else {
        server.approvedTools.filterNot { it.name == toolName }
      }
    persistMcp(McpSettingsCodec.upsertServer(_state.value.mcp, server.copy(approvedTools = nextApprovals)))
    _state.update { state ->
      val tools =
        state.mcpTools[serverId]?.map { tool ->
          if (tool.tool.name == toolName) tool.copy(approved = approved && tool.eligible, invalidated = false) else tool
        } ?: return@update state
      state.copy(mcpTools = state.mcpTools + (serverId to tools))
    }
  }

  fun checkOllama() {
    viewModelScope.launch {
      persist(_state.value.settings)
      val check = app.ollamaBackend.checkHost()
      if (check.isFailure) {
        _state.update {
          it.copy(
            ollamaStatus = check.exceptionOrNull()?.message ?: "Host nicht erreichbar.",
            error = check.exceptionOrNull()?.message,
          )
        }
        return@launch
      }
      val models = app.ollamaBackend.listModels()
      models.fold(
        onSuccess = { names ->
          _state.update {
            it.copy(
              ollamaModels = names,
              ollamaStatus = "Host erreichbar. ${names.size} Modell(e).",
              error = null,
            )
          }
        },
        onFailure = { err ->
          _state.update {
            it.copy(ollamaStatus = err.message, error = err.message)
          }
        },
      )
    }
  }

  private fun refuseWhileBusy(): Boolean {
    if (_state.value.sending || _state.value.clearingHistory) {
      _state.update { it.copy(error = "Bitte die laufende Antwort zuerst abbrechen.") }
      return true
    }
    if (_state.value.downloading) {
      _state.update { it.copy(error = "Bitte warten, bis der Download fertig ist.") }
      return true
    }
    return false
  }

  private fun startDownload(url: String) {
    if (refuseWhileBusy()) return
    val previous = downloadJob
    previous?.cancel()
    _state.update { it.copy(downloading = true, downloadBytes = 0L, error = null) }
    downloadJob =
      viewModelScope.launch {
        previous?.join()
        try {
          app.liteRtBackend.unload()
          app.modelStore.download(url).collect { progress ->
            when (progress) {
              is DownloadProgress.Running ->
                _state.update {
                  it.copy(downloadBytes = progress.bytesRead, downloadTotal = progress.totalBytes)
                }
              is DownloadProgress.Finished -> {
                refreshModels()
                _state.update {
                  it.copy(
                    downloadBytes = null,
                    downloadTotal = null,
                    notice = "Download abgeschlossen.",
                    error = null,
                  )
                }
              }
            }
          }
        } catch (e: CancellationException) {
          _state.update { it.copy(downloadBytes = null, downloadTotal = null) }
          throw e
        } catch (e: Exception) {
          _state.update {
            it.copy(
              downloadBytes = null,
              downloadTotal = null,
              error = e.message ?: "Download fehlgeschlagen.",
            )
          }
        } finally {
          _state.update { it.copy(downloading = false, downloadBytes = null, downloadTotal = null) }
        }
      }
  }

  private suspend fun runPlainTurn(
    settings: AppSettings,
    assistantId: String,
    now: Long,
    generation: Int,
  ) {
    turnController.runPlainTurn(
      router = app.router,
      backendId = settings.selectedBackend,
      assistantId = assistantId,
      now = now,
      generation = generation,
      callbacks = turnCallbacks(),
    )
  }

  private suspend fun runSequentialTurn(
    settings: AppSettings,
    userPrompt: String,
    assistantId: String,
    now: Long,
    generation: Int,
    mcpPausedNotice: String?,
  ) {
    turnController.runSequentialTurn(
      router = app.snapshotRouter(settings),
      backendId = settings.selectedBackend,
      userPrompt = userPrompt,
      assistantId = assistantId,
      now = now,
      generation = generation,
      mcpPausedNotice = mcpPausedNotice,
      callbacks = turnCallbacks(),
    )
  }

  private fun turnCallbacks(): ChatTurnCallbacks =
    object : ChatTurnCallbacks {
      override fun isCurrent(generation: Int): Boolean = generation == sendGeneration

      override suspend fun onNotice(text: String) {
        _state.update { it.copy(notice = text) }
      }

      override suspend fun onError(text: String) {
        _state.update { it.copy(error = text) }
      }

      override suspend fun onLiveAssistant(id: String, content: String, backendName: String) {
        _state.update {
          it.copy(liveAssistant = UiMessage(id, ChatRole.ASSISTANT, content, backendName))
        }
      }

      override suspend fun onClearLiveAssistant() {
        _state.update { it.copy(liveAssistant = null) }
      }

      override suspend fun onSequentialTrace(trace: SequentialTrace?) {
        _state.update { it.copy(sequentialTrace = trace) }
      }
    }

  private suspend fun runToolTurn(
    settings: AppSettings,
    mcpSnapshot: McpSettings,
    assistantId: String,
    now: Long,
    generation: Int,
  ) {
    val history =
      ChatHistory.forRequest(
        app.database.messages().getAll().map { ChatMessage(ChatRole.valueOf(it.role), it.content) },
      )
    val pairingKey =
      McpSettingsCodec.pairingKeyFor(
        backend = settings.selectedBackend,
        openAiBaseUrl = settings.openAiBaseUrl,
        openAiModel = settings.openAiModel,
        ollamaHost = settings.ollamaHost,
        ollamaModel = settings.ollamaModel,
      )
    val assembled = StringBuilder()
    val runner =
      ToolChatRunner(
        backend = app.snapshotToolBackend(settings),
        mcpClient = app.mcpClient,
        timeoutMs = ToolChatRunner.timeoutMsFor(settings.selectedBackend),
      )
    val result =
      runner.run(
        history = history,
        snapshot =
          ToolChatSnapshot(
            backendId = settings.selectedBackend,
            mcp = mcpSnapshot,
            pairingKey = pairingKey,
          ),
        callbacks =
          object : ToolChatCallbacks {
            override suspend fun onToken(text: String) {
              if (generation != sendGeneration) return
              assembled.append(text)
              _state.update { current ->
                current.copy(
                  liveAssistant =
                    UiMessage(
                      assistantId,
                      ChatRole.ASSISTANT,
                      assembled.toString(),
                      settings.selectedBackend.displayName,
                    ),
                )
              }
            }

            override suspend fun onNotice(text: String) {
              if (generation != sendGeneration) return
              _state.update { it.copy(notice = text) }
            }

            override suspend fun onActivity(activity: ToolActivity) {
              if (generation != sendGeneration) return
              _state.update { current ->
                val next =
                  current.toolActivities.filterNot { it.id == activity.id } + activity
                current.copy(toolActivities = next)
              }
            }

            override suspend fun onAssistantRoundStarted() {
              assembled.clear()
              if (generation != sendGeneration) return
              _state.update { current ->
                current.copy(
                  liveAssistant =
                    UiMessage(
                      assistantId,
                      ChatRole.ASSISTANT,
                      "",
                      settings.selectedBackend.displayName,
                    ),
                )
              }
            }

            override suspend fun awaitPairing(backendName: String): Boolean {
              val deferred = CompletableDeferred<Boolean>()
              pairingWait = deferred
              _state.update { it.copy(pendingLlmPairingBackend = backendName) }
              return try {
                deferred.await()
              } finally {
                if (generation == sendGeneration && pairingWait === deferred) {
                  pairingWait = null
                  _state.update { it.copy(pendingLlmPairingBackend = null) }
                }
              }
            }

            override suspend fun awaitApproval(pending: PendingToolApproval): Boolean {
              val deferred = CompletableDeferred<Boolean>()
              approvalWait = deferred
              _state.update { it.copy(pendingToolApproval = pending) }
              return try {
                deferred.await()
              } finally {
                if (generation == sendGeneration && approvalWait === deferred) {
                  approvalWait = null
                  _state.update { it.copy(pendingToolApproval = null) }
                }
              }
            }

            override fun currentMcpSettings(): McpSettings = app.settingsStore.loadMcpSettings()
          },
      )
    if (generation != sendGeneration) return
    persistMcp(
      McpSettingsCodec.mergeTurnUpdates(
        live = app.settingsStore.loadMcpSettings(),
        snapshot = mcpSnapshot,
        turn = result.updatedMcp,
      ),
    )
    result.notice?.let { notice -> _state.update { it.copy(notice = notice) } }
    result.error?.let { error -> _state.update { it.copy(error = error) } }
    val finalText = result.finalAssistantText
    _state.update { it.copy(liveAssistant = null) }
    if (finalText.isNotBlank()) {
      app.database.messages().insert(
        MessageEntity(
          assistantId,
          ChatRole.ASSISTANT.name,
          finalText,
          settings.selectedBackend.displayName,
          now + 1,
        ),
      )
    }
  }

  private fun persist(settings: AppSettings) {
    app.settingsStore.save(settings)
    _state.update { it.copy(settings = settings) }
  }

  private fun persistMcp(settings: McpSettings) {
    app.settingsStore.saveMcpSettings(settings)
    _state.update { it.copy(mcp = settings) }
  }

  private fun discoverMcp(id: String) {
    if (_state.value.mcpDiscovering) return
    val server = app.settingsStore.loadMcpSettings().servers.find { it.id == id } ?: return
    val generation = ++mcpDiscoverGeneration
    val snapshotUrl = server.url.trim()
    _state.update { it.copy(mcpDiscovering = true, mcpStatus = "MCP-Server wird geprüft…", error = null) }
    viewModelScope.launch {
      try {
        val result = app.mcpClient.discoverTools(server)
        if (generation != mcpDiscoverGeneration) return@launch
        val latest = app.settingsStore.loadMcpSettings()
        val current = latest.servers.find { it.id == id } ?: return@launch
        if (current.url.trim() != snapshotUrl) return@launch
        val kept =
          result.tools.filter { it.approved }.map { ApprovedMcpTool(it.tool.name, it.fingerprint) }
        persistMcp(McpSettingsCodec.upsertServer(latest, current.copy(approvedTools = kept)))
        val notice =
          if (result.invalidatedNames.isEmpty()) {
            null
          } else {
            "Zuvor freigegebene Tools wurden deaktiviert, weil sich Name, Beschreibung, Schema oder Annotationen geändert haben: ${result.invalidatedNames.joinToString()}."
          }
        val cleartext =
          if (result.cleartextWarning) {
            " Hinweis: Cleartext-HTTP im LAN."
          } else {
            ""
          }
        _state.update {
          it.copy(
            mcpTools = it.mcpTools + (id to result.tools),
            mcpInvalidated = it.mcpInvalidated + (id to result.invalidatedNames),
            mcpStatus = "Server erreichbar. ${result.tools.size} Tool(s).$cleartext",
            notice = notice,
            error = null,
          )
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        if (generation != mcpDiscoverGeneration) return@launch
        val secrets = McpSettingsCodec.secretsOf(server)
        val message = redactSecrets(e.message ?: "MCP-Server nicht erreichbar.", secrets)
        _state.update { it.copy(mcpStatus = message, error = message) }
      } finally {
        if (generation == mcpDiscoverGeneration) {
          _state.update { it.copy(mcpDiscovering = false) }
        }
      }
    }
  }

  private fun refreshModels() {
    _state.update { it.copy(models = app.modelStore.listModels()) }
  }

  private fun MessageEntity.toUi() =
    UiMessage(id, ChatRole.valueOf(role), content, backendName)

  companion object {
    fun factory(app: HybridApplication): ViewModelProvider.Factory =
      object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = ChatViewModel(app) as T
      }
  }
}
