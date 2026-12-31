package box.tink.hybrid.backend

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class LiteRtBackend(
  private val context: Context,
  private val modelPath: () -> String?,
) : LlmBackend {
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
    flow {
        val path = modelPath()
        val present = !path.isNullOrBlank() && File(path).isFile
        BackendPreconditions.onDevice(present)?.let {
          emit(it)
          return@flow
        }
        if (messages.any { it.role == ChatRole.TOOL || it.toolCalls.isNotEmpty() }) {
          emit(ChatEvent.Error("On-Device unterstützt keine Tool-Nachrichten."))
          return@flow
        }
        val lastUser = messages.lastOrNull { it.role == ChatRole.USER }
        if (lastUser == null || lastUser.content.isBlank()) {
          emit(ChatEvent.Error("Keine Nutzernachricht zum Senden."))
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
            val history = messages.dropLastWhile { it.role != ChatRole.USER }.dropLast(1)
            val initial =
              history.mapNotNull { msg ->
                when (msg.role) {
                  ChatRole.USER -> Message.user(msg.content)
                  ChatRole.ASSISTANT -> Message.model(msg.content)
                  ChatRole.SYSTEM, ChatRole.TOOL -> null
                }
              }
            val system =
              messages.filter { it.role == ChatRole.SYSTEM }.joinToString("\n") { it.content }
            val config =
              ConversationConfig(
                systemInstruction =
                  if (system.isBlank()) null
                  else com.google.ai.edge.litertlm.Contents.of(system),
                initialMessages = initial,
              )
            val conv = engine!!.createConversation(config)
            conversation = conv
            activeConversation = conv
            activeGenerationId = generations.begin()
            conv.sendMessageStream(lastUser.content).collect { message ->
              if (message.finishReason == null) {
                val text = message.toString()
                if (text.isNotEmpty()) emit(ChatEvent.Token(text))
              }
            }
            emit(ChatEvent.Completed("stop"))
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
