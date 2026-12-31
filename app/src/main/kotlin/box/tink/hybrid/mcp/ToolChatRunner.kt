package box.tink.hybrid.mcp

import box.tink.hybrid.backend.BackendId
import box.tink.hybrid.backend.ChatEvent
import box.tink.hybrid.backend.ChatMessage
import box.tink.hybrid.backend.ChatRole
import box.tink.hybrid.backend.LlmBackend
import box.tink.hybrid.backend.ModelThoughtPart
import box.tink.hybrid.backend.ToolCall
import box.tink.hybrid.backend.ToolCallingBackend
import box.tink.hybrid.backend.ToolDefinition
import box.tink.hybrid.backend.redactSecretsAndFragments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

enum class ToolActivityStatus {
  WAITING,
  APPROVED,
  RUNNING,
  FAILED,
  CANCELLED,
  DECLINED,
  DONE,
}

data class ToolActivity(
  val id: String,
  val serverName: String,
  val toolName: String,
  val argumentsJson: String,
  val status: ToolActivityStatus,
  val resultPreview: String? = null,
)

data class PendingToolApproval(
  val activityId: String,
  val serverName: String,
  val toolName: String,
  val argumentsJson: String,
  val backendName: String,
)

data class ToolChatSnapshot(
  val backendId: BackendId,
  val mcp: McpSettings,
  val pairingKey: String,
)

data class ToolChatTurnResult(
  val finalAssistantText: String,
  val memoryMessages: List<ChatMessage>,
  val persistableMessages: List<ChatMessage>,
  val error: String? = null,
  val notice: String? = null,
  val updatedMcp: McpSettings,
  val timedOut: Boolean = false,
)

interface ToolChatCallbacks {
  suspend fun onToken(text: String)

  suspend fun onNotice(text: String)

  suspend fun onActivity(activity: ToolActivity)

  suspend fun onAssistantRoundStarted()

  suspend fun awaitPairing(backendName: String): Boolean

  suspend fun awaitApproval(pending: PendingToolApproval): Boolean

  fun currentMcpSettings(): McpSettings? = null
}

class ToolChatTimeoutException : Exception("Zeitüberschreitung bei der Tool-Verarbeitung.")

class ToolChatRunner(
  private val backend: LlmBackend,
  private val mcpClient: McpClient,
  private val maxToolCalls: Int = MAX_TOOL_CALLS,
  private val timeoutMs: Long = ACTIVE_TIMEOUT_MS,
  private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
  private val timeoutContext: CoroutineContext = Dispatchers.IO,
) {
  private val json = Json { ignoreUnknownKeys = true }
  private val toolBackend =
    backend as? ToolCallingBackend
      ?: error("ToolChatRunner braucht ein ToolCallingBackend.")

  suspend fun run(
    history: List<ChatMessage>,
    snapshot: ToolChatSnapshot,
    callbacks: ToolChatCallbacks,
  ): ToolChatTurnResult {
    var mcp = snapshot.mcp
    val memory = history.toMutableList()
    val persistable = history.filter { it.role == ChatRole.USER || it.role == ChatRole.ASSISTANT || it.role == ChatRole.SYSTEM }
    var remainingMs = timeoutMs
    var notice: String? = null
    var lastAssistantText = ""

    suspend fun <T> timed(block: suspend () -> T): T {
      if (remainingMs <= 0L) throw ToolChatTimeoutException()
      val started = nowMs()
      return try {
        withContext(timeoutContext) {
          withTimeout(remainingMs) { block() }
        }
      } catch (e: TimeoutCancellationException) {
        throw ToolChatTimeoutException()
      } finally {
        remainingMs -= (nowMs() - started).coerceAtLeast(0L)
      }
    }

    try {
      val prepared = timed { refreshEligibleTools(mcp, snapshot, callbacks) }
      mcp = prepared.settings
      if (prepared.invalidated.isNotEmpty()) {
        notice =
          "Zuvor freigegebene Tools wurden deaktiviert, weil sich Name, Beschreibung, Schema oder Annotationen geändert haben: ${prepared.invalidated.joinToString()}."
        callbacks.onNotice(notice)
      }
      if (prepared.tools.isEmpty()) {
        val plain = plainTurn(history, snapshot, mcp, callbacks)
        return plain.copy(notice = notice ?: plain.notice, updatedMcp = mcp)
      }

      if (!mcp.llmPairings.contains(snapshot.pairingKey)) {
        val paired = callbacks.awaitPairing(snapshot.backendId.displayName)
        currentCoroutineContext().ensureActive()
        if (!paired) {
          return plainTurn(history, snapshot, mcp, callbacks)
        }
        mcp = mcp.copy(llmPairings = (mcp.llmPairings + snapshot.pairingKey).distinct())
      }

      var toolsEnabledForRound = true
      var attempted = 0
      var rounds = 0
      while (true) {
        currentCoroutineContext().ensureActive()
        rounds += 1
        if (rounds > maxToolCalls + 2) {
          return ToolChatTurnResult(
            finalAssistantText = lastAssistantText,
            memoryMessages = memory,
            persistableMessages = persistable + assistantMessage(lastAssistantText),
            error = "Tool-Schleife wurde beendet.",
            notice = notice,
            updatedMcp = mcp,
          )
        }
        callbacks.onAssistantRoundStarted()
        val assembled = StringBuilder()
        var toolCalls: List<ToolCall>? = null
        var finishReason: String? = null
        var thoughtSignature: String? = null
        var thoughtParts: List<ModelThoughtPart> = emptyList()
        var streamError: String? = null
        timed {
          val flow =
            if (toolsEnabledForRound) {
              toolBackend.streamChatWithTools(memory, prepared.tools)
            } else {
              toolBackend.streamChatWithTools(memory, emptyList())
            }
          flow.collect { event ->
            when (event) {
              is ChatEvent.Token -> {
                assembled.append(event.text)
                callbacks.onToken(event.text)
              }
              is ChatEvent.Notice -> callbacks.onNotice(event.text)
              is ChatEvent.ToolCalls -> {
                toolCalls = event.calls
                finishReason = event.finishReason
                thoughtSignature = event.thoughtSignature
                thoughtParts = event.thoughtParts
              }
              is ChatEvent.Completed -> finishReason = event.finishReason
              is ChatEvent.Error -> streamError = event.message
            }
          }
        }
        if (streamError != null) {
          return ToolChatTurnResult(
            finalAssistantText = assembled.toString().ifBlank { lastAssistantText },
            memoryMessages = memory,
            persistableMessages =
              persistable + assistantMessage(assembled.toString().ifBlank { lastAssistantText }),
            error = streamError,
            notice = notice,
            updatedMcp = mcp,
          )
        }
        val calls = toolCalls
        if (calls.isNullOrEmpty()) {
          lastAssistantText = assembled.toString()
          memory += ChatMessage(ChatRole.ASSISTANT, lastAssistantText)
          return ToolChatTurnResult(
            finalAssistantText = lastAssistantText,
            memoryMessages = memory,
            persistableMessages = persistable + assistantMessage(lastAssistantText),
            notice = notice,
            updatedMcp = mcp,
          )
        }
        if (!toolsEnabledForRound) {
          return ToolChatTurnResult(
            finalAssistantText = assembled.toString(),
            memoryMessages = memory,
            persistableMessages = persistable + assistantMessage(assembled.toString()),
            error = "Das Modell hat nach dem Tool-Limit erneut Tools angefordert.",
            notice = notice,
            updatedMcp = mcp,
          )
        }
        if (finishReason == "length") {
          return ToolChatTurnResult(
            finalAssistantText = assembled.toString(),
            memoryMessages = memory,
            persistableMessages = persistable + assistantMessage(assembled.toString()),
            error = "Tool-Aufruf wurde abgeschnitten (finish_reason: length).",
            notice = notice,
            updatedMcp = mcp,
          )
        }
        lastAssistantText = assembled.toString()
        memory +=
          ChatMessage(
            role = ChatRole.ASSISTANT,
            content = assembled.toString(),
            toolCalls = calls,
            thoughtSignature = thoughtSignature,
            thoughtParts = thoughtParts,
          )
        for (call in calls) {
          currentCoroutineContext().ensureActive()
          attempted += 1
          val resolved = prepared.byName[call.name]
          val activityId = call.id.ifBlank { "call-$attempted" }
          val argumentsJson = call.arguments.ifBlank { "{}" }
          val uiSecrets = mcpSecrets(callbacks, snapshot, resolved?.server)
          if (attempted > maxToolCalls) {
            callbacks.onActivity(
              ToolActivity(
                id = activityId,
                serverName = resolved?.server?.displayName ?: "MCP-Server",
                toolName = redactSecretsAndFragments(call.name, uiSecrets),
                argumentsJson = redactSecretsAndFragments(argumentsJson, uiSecrets),
                status = ToolActivityStatus.FAILED,
                resultPreview = "Maximal $maxToolCalls Tool-Aufrufe pro Antwort.",
              ),
            )
            memory +=
              toolResultMessage(
                call,
                "Maximal $maxToolCalls Tool-Aufrufe pro Antwort.",
              )
            continue
          }
          if (resolved == null) {
            val visibleName = redactSecretsAndFragments(call.name, uiSecrets)
            val text = "Unbekanntes oder nicht freigegebenes Tool: $visibleName."
            callbacks.onActivity(
              ToolActivity(
                activityId,
                "MCP-Server",
                visibleName,
                redactSecretsAndFragments(argumentsJson, uiSecrets),
                ToolActivityStatus.FAILED,
                text,
              ),
            )
            memory += toolResultMessage(call, text)
            continue
          }
          val parsedArgs = parseArguments(argumentsJson)
          if (parsedArgs == null) {
            val text = "Ungültige Tool-Argumente: kein JSON-Objekt."
            callbacks.onActivity(
              ToolActivity(
                activityId,
                resolved.server.displayName.ifBlank { "MCP-Server" },
                redactSecretsAndFragments(call.name, uiSecrets),
                redactSecretsAndFragments(argumentsJson, uiSecrets),
                ToolActivityStatus.FAILED,
                text,
              ),
            )
            memory += toolResultMessage(call, text)
            continue
          }
          val secretsForUi = uiSecrets
          callbacks.onActivity(
            ToolActivity(
              activityId,
              resolved.server.displayName.ifBlank { "MCP-Server" },
              redactSecretsAndFragments(call.name, secretsForUi),
              redactSecretsAndFragments(argumentsJson, secretsForUi),
              ToolActivityStatus.WAITING,
            ),
          )
          val approved =
            callbacks.awaitApproval(
              PendingToolApproval(
                activityId = activityId,
                serverName = resolved.server.displayName.ifBlank { "MCP-Server" },
                toolName = redactSecretsAndFragments(call.name, secretsForUi),
                argumentsJson = redactSecretsAndFragments(argumentsJson, secretsForUi),
                backendName = snapshot.backendId.displayName,
              ),
            )
          currentCoroutineContext().ensureActive()
          if (!approved) {
            val text = "Tool-Aufruf wurde abgelehnt."
            callbacks.onActivity(
              ToolActivity(
                activityId,
                resolved.server.displayName.ifBlank { "MCP-Server" },
                redactSecretsAndFragments(call.name, secretsForUi),
                redactSecretsAndFragments(argumentsJson, secretsForUi),
                ToolActivityStatus.DECLINED,
                text,
              ),
            )
            memory += toolResultMessage(call, text)
            continue
          }
          val liveServer = liveAuthorizedServer(callbacks, resolved.server, resolved.tool.name)
          if (liveServer == null) {
            val text = "MCP-Tool ist nicht mehr freigegeben."
            callbacks.onActivity(
              ToolActivity(
                activityId,
                resolved.server.displayName.ifBlank { "MCP-Server" },
                redactSecretsAndFragments(call.name, secretsForUi),
                redactSecretsAndFragments(argumentsJson, secretsForUi),
                ToolActivityStatus.FAILED,
                text,
              ),
            )
            memory += toolResultMessage(call, text)
            continue
          }
          callbacks.onActivity(
            ToolActivity(
              activityId,
              resolved.server.displayName.ifBlank { "MCP-Server" },
              redactSecretsAndFragments(call.name, secretsForUi),
              redactSecretsAndFragments(argumentsJson, secretsForUi),
              ToolActivityStatus.APPROVED,
            ),
          )
          callbacks.onActivity(
            ToolActivity(
              activityId,
              resolved.server.displayName.ifBlank { "MCP-Server" },
              redactSecretsAndFragments(call.name, secretsForUi),
              redactSecretsAndFragments(argumentsJson, secretsForUi),
              ToolActivityStatus.RUNNING,
            ),
          )
          val secrets = mcpSecrets(callbacks, snapshot, liveServer)
          val outcome =
            try {
              timed {
                val raw = mcpClient.callTool(liveServer, resolved.tool.name, parsedArgs)
                val formatted = McpToolResultFormatter.format(raw, maxBytes = Int.MAX_VALUE)
                formatted.copy(text = McpSecretExposure.redactThenCap(formatted.text, secrets))
              }
            } catch (e: CancellationException) {
              callbacks.onActivity(
                ToolActivity(
                  activityId,
                  resolved.server.displayName.ifBlank { "MCP-Server" },
                  redactSecretsAndFragments(call.name, secrets),
                  redactSecretsAndFragments(argumentsJson, secrets),
                  ToolActivityStatus.CANCELLED,
                ),
              )
              throw e
            } catch (e: ToolChatTimeoutException) {
              throw e
            } catch (e: Exception) {
              FormattedMcpToolResult(
                McpSecretExposure.redactThenCap(e.message ?: "Tool-Aufruf fehlgeschlagen.", secrets),
                isError = true,
              )
            }
          val preview = outcome.text.take(240)
          callbacks.onActivity(
            ToolActivity(
              activityId,
              resolved.server.displayName.ifBlank { "MCP-Server" },
              redactSecretsAndFragments(call.name, secrets),
              redactSecretsAndFragments(argumentsJson, secrets),
              if (outcome.isError) ToolActivityStatus.FAILED else ToolActivityStatus.DONE,
              preview,
            ),
          )
          memory += toolResultMessage(call, outcome.text)
        }
        if (attempted >= maxToolCalls) {
          toolsEnabledForRound = false
        }
      }
    } catch (e: ToolChatTimeoutException) {
      return ToolChatTurnResult(
        finalAssistantText = lastAssistantText,
        memoryMessages = memory,
        persistableMessages = persistable + assistantMessage(lastAssistantText),
        error = e.message,
        notice = notice,
        updatedMcp = mcp,
        timedOut = true,
      )
    }
  }

  private suspend fun plainTurn(
    history: List<ChatMessage>,
    snapshot: ToolChatSnapshot,
    mcp: McpSettings,
    callbacks: ToolChatCallbacks,
  ): ToolChatTurnResult {
    callbacks.onAssistantRoundStarted()
    val assembled = StringBuilder()
    var error: String? = null
    backend.streamChat(history).collect { event ->
      when (event) {
        is ChatEvent.Token -> {
          assembled.append(event.text)
          callbacks.onToken(event.text)
        }
        is ChatEvent.Notice -> callbacks.onNotice(event.text)
        is ChatEvent.Completed -> Unit
        is ChatEvent.Error -> error = event.message
        is ChatEvent.ToolCalls ->
          error = "Backend ${snapshot.backendId.displayName} hat unerwartete Tool-Aufrufe geliefert."
      }
    }
    val text = assembled.toString()
    val persistable =
      history.filter { it.role != ChatRole.TOOL } + assistantMessage(text)
    return ToolChatTurnResult(
      finalAssistantText = text,
      memoryMessages = history + assistantMessage(text),
      persistableMessages = persistable,
      error = error,
      updatedMcp = mcp,
    )
  }

  private suspend fun refreshEligibleTools(
    mcp: McpSettings,
    snapshot: ToolChatSnapshot,
    callbacks: ToolChatCallbacks,
  ): PreparedTools {
    val servers =
      mcp.servers.filter { server ->
        server.enabled && server.consentGranted && server.url.isNotBlank() && server.approvedTools.isNotEmpty()
      }
    val definitions = mutableListOf<ToolDefinition>()
    val byName = linkedMapOf<String, BoundTool>()
    val invalidated = mutableListOf<String>()
    val updatedServers = mcp.servers.toMutableList()
    val secrets = mcpSecrets(callbacks, snapshot, extraServer = null)
    servers.forEach { server ->
      val discovery = mcpClient.discoverTools(server)
      val kept =
        discovery.tools.filter { it.approved }.map { ApprovedMcpTool(it.tool.name, it.fingerprint) }
      invalidated += discovery.invalidatedNames
      val index = updatedServers.indexOfFirst { it.id == server.id }
      val refreshed = server.copy(approvedTools = kept)
      if (index >= 0) updatedServers[index] = refreshed
      discovery.tools.filter { it.approved && it.eligible }.forEach { view ->
        if (byName.values.any { it.tool.name == view.tool.name }) return@forEach
        val bound = BoundTool(refreshed, view.tool)
        byName[view.tool.name] = bound
        val exposed =
          McpSecretExposure.redactToolDefinition(
            ToolDefinition(
              name = view.tool.name,
              description = view.tool.description,
              parameters = view.tool.inputSchema,
            ),
            secrets + McpSettingsCodec.secretsOf(server),
          )
        var llmName = exposed.name
        if (llmName != view.tool.name || byName[llmName] !== bound) {
          var suffix = 1
          llmName = "redacted_tool_$suffix"
          while (byName.containsKey(llmName)) {
            suffix += 1
            llmName = "redacted_tool_$suffix"
          }
          byName[llmName] = bound
        }
        definitions += exposed.copy(name = llmName)
      }
    }
    return PreparedTools(
      settings = mcp.copy(servers = updatedServers),
      tools = definitions,
      byName = byName,
      invalidated = invalidated.distinct(),
    )
  }

  private fun mcpSecrets(
    callbacks: ToolChatCallbacks,
    snapshot: ToolChatSnapshot,
    extraServer: McpServerConfig?,
  ): List<String> =
    McpSecretExposure.secretsForTurn(
      snapshot = snapshot.mcp,
      live = callbacks.currentMcpSettings(),
      extraServer = extraServer,
    )

  private fun liveAuthorizedServer(
    callbacks: ToolChatCallbacks,
    snapshotServer: McpServerConfig,
    toolName: String,
  ): McpServerConfig? {
    val live = callbacks.currentMcpSettings() ?: return snapshotServer
    if (!live.toolsEnabled) return null
    val server = live.servers.find { it.id == snapshotServer.id } ?: return null
    if (!server.enabled || !server.consentGranted) return null
    if (server.url.trim() != snapshotServer.url.trim()) return null
    if (server.approvedTools.none { it.name == toolName }) return null
    return server
  }

  private fun parseArguments(raw: String): JsonObject? =
    try {
      json.parseToJsonElement(raw.ifBlank { "{}" }).jsonObject
    } catch (_: Exception) {
      null
    }

  private fun assistantMessage(text: String) = ChatMessage(ChatRole.ASSISTANT, text)

  private fun toolResultMessage(call: ToolCall, content: String) =
    ChatMessage(
      role = ChatRole.TOOL,
      content = content,
      toolCallId = call.id,
      name = call.name,
    )

  private data class BoundTool(
    val server: McpServerConfig,
    val tool: McpTool,
  )

  private data class PreparedTools(
    val settings: McpSettings,
    val tools: List<ToolDefinition>,
    val byName: Map<String, BoundTool>,
    val invalidated: List<String>,
  )

  companion object {
    const val MAX_TOOL_CALLS = 4
    const val ACTIVE_TIMEOUT_MS = 60_000L
    const val ON_DEVICE_ACTIVE_TIMEOUT_MS = 180_000L

    fun timeoutMsFor(backend: BackendId): Long =
      if (backend == BackendId.ON_DEVICE) ON_DEVICE_ACTIVE_TIMEOUT_MS else ACTIVE_TIMEOUT_MS
  }
}
