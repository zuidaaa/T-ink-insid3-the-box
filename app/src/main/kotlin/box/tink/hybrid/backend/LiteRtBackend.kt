package box.tink.hybrid.backend

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.ToolCall as LiteRtToolCall
import com.google.ai.edge.litertlm.ToolException
import com.google.ai.edge.litertlm.tool
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class LiteRtBackend(
  private val context: Context,
  private val modelPath: () -> String?,
) : LlmBackend, ToolCallingBackend {
  private val mutex = Mutex()
  private var engine: Engine? = null
  private var loadedPath: String? = null
  private var conversation: Conversation? = null

  @Volatile var usingCpuFallback: Boolean = false
    private set

  @Volatile var activeConversation: Conversation? = null
    private set

  private val generations = NativeGenerationGuard()

  @Volatile private var activeGenerationId: Long = 0

  @Volatile private var ownerTurn: Int = 0

  override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> =
    stream(messages, tools = null)

  override fun streamChatWithTools(
    messages: List<ChatMessage>,
    tools: List<ToolDefinition>,
  ): Flow<ChatEvent> = stream(messages, tools)

  private fun stream(
    messages: List<ChatMessage>,
    tools: List<ToolDefinition>?,
  ): Flow<ChatEvent> =
    flow {
        val path = modelPath()
        val present = !path.isNullOrBlank() && File(path).isFile
        BackendPreconditions.onDevice(present)?.let {
          emit(it)
          return@flow
        }
        val toolMode = tools != null
        if (!toolMode && messages.any { it.isToolTurnMessage() }) {
          emit(ChatEvent.Error("On-Device unterstützt keine Tool-Nachrichten."))
          return@flow
        }
        if (!toolMode) {
          val lastUser = messages.lastOrNull { it.role == ChatRole.USER }
          if (lastUser == null || lastUser.content.isBlank()) {
            emit(ChatEvent.Error("Keine Nutzernachricht zum Senden."))
            return@flow
          }
        } else if (messages.none { it.role == ChatRole.USER && it.content.isNotBlank() }) {
          emit(ChatEvent.Error("Keine Nutzernachricht zum Senden."))
          return@flow
        } else if (LiteRtToolMapping.conversationalTurns(messages).isEmpty()) {
          emit(ChatEvent.Error("Keine Nachricht zum Senden."))
          return@flow
        }
        mutex.withLock {
          try {
            ensureEngine(path!!)
            if (usingCpuFallback) {
              emit(
                ChatEvent.Notice(
                  "GPU-Initialisierung fehlgeschlagen. On-Device läuft auf der CPU.",
                ),
              )
            }
            conversation?.close()
            val system =
              messages.filter { it.role == ChatRole.SYSTEM }.joinToString("\n") { it.content }
            val (initial, next) =
              if (toolMode) {
                val turns = LiteRtToolMapping.conversationalTurns(messages)
                turns.dropLast(1).map { toLiteRtMessage(it) } to toLiteRtMessage(turns.last())
              } else {
                val history = messages.dropLastWhile { it.role != ChatRole.USER }.dropLast(1)
                val mapped =
                  history.mapNotNull { msg ->
                    when (msg.role) {
                      ChatRole.USER -> Message.user(msg.content)
                      ChatRole.ASSISTANT -> Message.model(msg.content)
                      ChatRole.SYSTEM, ChatRole.TOOL -> null
                    }
                  }
                mapped to Message.user(messages.last { it.role == ChatRole.USER }.content)
              }
            val config =
              ConversationConfig(
                systemInstruction =
                  if (system.isBlank()) null
                  else com.google.ai.edge.litertlm.Contents.of(system),
                initialMessages = initial,
                tools = tools.orEmpty().map { tool(manualTool(it)) },
                automaticToolCalling = false,
              )
            val conv = engine!!.createConversation(config)
            conversation = conv
            activeConversation = conv
            activeGenerationId = generations.begin()
            emitGenerated(conv, next, toolMode)
          } catch (e: CancellationException) {
            try {
              conversation?.cancelProcess()
            } catch (_: Exception) {
              // Native cancellation is best-effort; the collector still stops.
            }
            throw e
          } catch (e: Exception) {
            rethrowIfCancelled(e)
            emit(ChatEvent.Error(e.message ?: "LiteRT-LM-Fehler"))
          } finally {
            generations.end(activeGenerationId)
            activeGenerationId = 0
            activeConversation = null
          }
        }
      }
      .flowOn(Dispatchers.IO)

  private suspend fun FlowCollector<ChatEvent>.emitGenerated(
    conv: Conversation,
    next: Message,
    toolMode: Boolean,
  ) {
    var pendingCalls = emptyList<ToolCall>()
    conv.sendMessageStream(next).collect { message ->
      if (toolMode && message.toolCalls.isNotEmpty()) {
        pendingCalls =
          LiteRtToolMapping.toAppCalls(message.toolCalls.map { it.name to it.arguments })
      }
      if (message.finishReason == null) {
        val text = message.toString()
        if (text.isNotEmpty()) emit(ChatEvent.Token(text))
      }
    }
    if (toolMode && pendingCalls.isNotEmpty()) {
      emit(ChatEvent.ToolCalls(calls = pendingCalls, finishReason = "tool_calls"))
    } else {
      emit(ChatEvent.Completed("stop"))
    }
  }

  private fun manualTool(definition: ToolDefinition): OpenApiTool =
    object : OpenApiTool {
      override fun getToolDescriptionJsonString(): String =
        LiteRtToolMapping.toolDescriptionJson(definition)

      override fun execute(paramsJsonString: String): String {
        throw ToolException("MCP-Tools werden erst nach Bestätigung ausgeführt.")
      }
    }

  private fun toLiteRtMessage(message: ChatMessage): Message =
    when (message.role) {
      ChatRole.USER -> Message.user(message.content)
      ChatRole.ASSISTANT ->
        if (message.toolCalls.isEmpty()) {
          Message.model(message.content)
        } else {
          Message.model(
            Contents.of(message.content),
            message.toolCalls.map {
              LiteRtToolCall(it.name, LiteRtToolMapping.decodeArguments(it.arguments))
            },
            emptyMap(),
          )
        }
      ChatRole.TOOL ->
        Message.tool(
          Contents.of(
            Content.ToolResponse(
              message.name.orEmpty(),
              message.content,
            ),
          ),
        )
      ChatRole.SYSTEM -> Message.user(message.content)
    }

  fun bindOwner(turn: Int) {
    ownerTurn = turn
  }

  fun cancel() {
    cancelOwned(generations.active)
  }

  fun cancelOwned(generationId: Long) {
    if (!generations.shouldCancel(generationId)) return
    try {
      activeConversation?.cancelProcess()
    } catch (_: Exception) {
      // Cancellation is best-effort; the UI still stops collecting.
    }
  }

  fun cancelOwnedTurn(turn: Int) {
    if (turn == 0 || ownerTurn != turn) return
    cancel()
  }

  fun currentGenerationId(): Long = generations.active

  suspend fun unload() =
    withContext(Dispatchers.IO) {
      mutex.withLock {
        conversation?.close()
        conversation = null
        engine?.close()
        engine = null
        loadedPath = null
        usingCpuFallback = false
      }
    }

  private fun ensureEngine(path: String) {
    if (engine != null && loadedPath == path && engine!!.isInitialized()) return
    conversation?.close()
    conversation = null
    engine?.close()
    engine = null
    usingCpuFallback = false
    val cacheDir = context.cacheDir.path
    val gpuError =
      try {
        engine = createEngine(path, Backend.GPU(), cacheDir)
        loadedPath = path
        null
      } catch (gpu: Exception) {
        engine?.close()
        engine = null
        gpu
      }
    if (gpuError != null) {
      engine = createEngine(path, Backend.CPU(), cacheDir)
      loadedPath = path
      usingCpuFallback = true
    }
  }

  private fun createEngine(path: String, backend: Backend, cacheDir: String): Engine {
    val created =
      Engine(
        EngineConfig(
          modelPath = path,
          backend = backend,
          cacheDir = cacheDir,
        ),
      )
    try {
      created.initialize()
      return created
    } catch (error: Throwable) {
      try {
        created.close()
      } catch (_: Exception) {
        // The initialize failure is the one the caller needs.
      }
      throw error
    }
  }
}
