package box.tink.hybrid.ui

import box.tink.hybrid.backend.BackendId
import box.tink.hybrid.backend.BackendRouter
import box.tink.hybrid.backend.ChatEvent
import box.tink.hybrid.backend.ChatMessage
import box.tink.hybrid.backend.ChatRole
import box.tink.hybrid.backend.LlmBackend
import box.tink.hybrid.backend.SequentialRefineRunner
import box.tink.hybrid.data.AppSettings
import box.tink.hybrid.data.MessageEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.coroutineContext

class ChatViewModelSequentialTest {
  @Test
  fun modeOffUsesASingleBackendCall() = runTest {
    val backend = ScriptedBackend(listOf("einmal"))
    val session = Session(backend)
    session.settings = session.settings.copy(sequentialRefineEnabled = false)

    session.send("Hallo")

    assertEquals(1, backend.calls.size)
    assertEquals(listOf(ChatRole.USER.name, ChatRole.ASSISTANT.name), session.store.roles())
    assertEquals("einmal", session.store.contents().last())
    assertTrue(session.notices.none { it.startsWith("Schritt ") })
  }

  @Test
  fun sequentialHappyPathStreamsRevisionAndPersistsOnlyFinalAnswer() = runTest {
    val backend = ScriptedBackend(listOf("Entwurf", "Kritik", "Endantwort"))
    val cloud = ScriptedBackend(listOf("cloud"))
    val session = Session(backend, cloud)
    session.settings =
      session.settings.copy(sequentialRefineEnabled = true, selectedBackend = BackendId.ON_DEVICE)

    session.send("Bitte erklaeren")

    assertEquals(3, backend.calls.size)
    assertEquals(0, cloud.calls.size)
    assertEquals(listOf(ChatRole.USER.name, ChatRole.ASSISTANT.name), session.store.roles())
    assertEquals(listOf("Bitte erklaeren", "Endantwort"), session.store.contents())
    assertFalse(session.store.contents().any { it == "Entwurf" || it == "Kritik" })
    assertEquals("Endantwort", session.liveSnapshots.last())
    assertTrue(session.notices.any { it.contains("Schritt 1/3: Entwurf") })
    assertTrue(session.notices.any { it.contains("Schritt 2/3: Kritik") })
    assertTrue(session.notices.any { it.contains("Schritt 3/3: Ueberarbeitung") || it.contains("Schritt 3/3: Überarbeitung") })
    assertEquals("Entwurf", session.trace?.draft)
    assertEquals("Kritik", session.trace?.critique)
    assertNull(session.error)
  }

  @Test
  fun sequentialFailureDoesNotPersistDraftOrFallbackToCloud() = runTest {
    val local = FailingOnCallBackend(failOnCall = 2, message = "Host nicht erreichbar.")
    val cloud = ScriptedBackend(listOf("cloud"))
    val session = Session(local, cloud)
    session.settings =
      session.settings.copy(sequentialRefineEnabled = true, selectedBackend = BackendId.OLLAMA_LAN)

    session.send("Frage")

    assertEquals(2, local.calls)
    assertEquals(0, cloud.calls.size)
    assertEquals(listOf(ChatRole.USER.name), session.store.roles())
    assertTrue(session.error!!.contains("Schritt 2/3"))
    assertFalse(session.store.contents().any { it.contains("ok-") })
  }

  @Test
  fun cancellationMidStageDoesNotPersistPartialRevision() = runTest {
    val started = CompletableDeferred<Unit>()
    val backend = HangingRevisionBackend(started)
    val session = Session(backend)
    session.settings = session.settings.copy(sequentialRefineEnabled = true)
    val job = launch { session.send("Frage") }
    started.await()
    session.cancel()
    job.join()

    assertEquals(listOf(ChatRole.USER.name), session.store.roles())
    assertFalse(session.store.contents().contains("teil"))
    assertNull(session.live)
  }

  @Test
  fun clearHistoryCancelsInFlightSequentialTurn() = runTest {
    val started = CompletableDeferred<Unit>()
    val backend = HangingFirstCallBackend(started)
    val session = Session(backend)
    session.settings = session.settings.copy(sequentialRefineEnabled = true)
    val job = launch { session.send("Frage") }
    started.await()
    session.clearHistory()
    job.join()

    assertTrue(session.store.getAll().isEmpty())
    assertNull(session.trace)
    assertEquals(1, backend.calls)
  }

  @Test
  fun cancelledSequentialCleanupDoesNotHideNewerLiveAnswer() = runTest {
    val started = CompletableDeferred<Unit>()
    val backend = HangingRevisionBackend(started)
    val session = Session(backend)
    session.settings = session.settings.copy(sequentialRefineEnabled = true)
    val job = launch { session.send("Frage") }
    started.await()
    session.cancel()
    session.live = "neue Antwort"
    job.join()

    assertEquals("neue Antwort", session.live)
  }

  @Test
  fun virtualTimeoutSurfacesTimeoutErrorWithoutPersistingAssistant() = runTest {
    val session = Session(SlowBackend(), timeoutMs = 180_000)
    session.settings = session.settings.copy(sequentialRefineEnabled = true)

    session.send("Frage")

    assertEquals(SequentialRefineRunner.TIMEOUT_MESSAGE, session.error)
    assertEquals(listOf(ChatRole.USER.name), session.store.roles())
    assertFalse(session.error!!.contains("Job was cancelled"))
  }

  @Test
  fun sequentialModePausesMcpToolsForTheTurn() = runTest {
    val backend = ScriptedBackend(listOf("E", "K", "R"))
    val session = Session(backend)
    session.settings = session.settings.copy(sequentialRefineEnabled = true)
    session.mcpToolsEnabled = true

    session.send("Frage")

    assertEquals(ChatTurnMode.SEQUENTIAL, session.lastMode)
    assertTrue(session.notices.any { it.contains(ChatTurnPlanner.MCP_PAUSED_NOTICE) })
    assertEquals(3, backend.calls.size)
  }

  private class Session(
    private val selected: LlmBackend,
    private val cloud: LlmBackend = ScriptedBackend(listOf("cloud")),
    timeoutMs: Long = SequentialRefineRunner.OVERALL_TIMEOUT_MS,
  ) {
    val store = InMemoryChatMessageStore()
    var settings = AppSettings(selectedBackend = BackendId.ON_DEVICE)
    var mcpToolsEnabled = false
    var lastMode: ChatTurnMode? = null
    val notices = mutableListOf<String>()
    var error: String? = null
    var live: String? = null
    val liveSnapshots = mutableListOf<String>()
    var trace: SequentialTrace? = null
    private var generation = 0
    private var sendJob: Job? = null
    private val controller = ChatTurnController(store, timeoutMs)

    suspend fun send(text: String) {
      sendJob = coroutineContext.job
      val snapshot = settings
      val current = ++generation
      store.insert(MessageEntity("user-$current", ChatRole.USER.name, text, null, current.toLong()))
      lastMode =
        ChatTurnPlanner.mode(
          sequentialEnabled = snapshot.sequentialRefineEnabled,
          mcpToolsEnabled = mcpToolsEnabled,
          backendSupportsTools = mcpToolsEnabled,
        )
      val callbacks = turnCallbacks(current)
      if (lastMode == ChatTurnMode.SEQUENTIAL) {
        controller.runSequentialTurn(
          router = pinnedRouter(snapshot),
          backendId = snapshot.selectedBackend,
          userPrompt = text,
          assistantId = "asst-$current",
          now = current.toLong(),
          generation = current,
          mcpPausedNotice =
            ChatTurnPlanner.mcpPausedNotice(
              sequentialEnabled = true,
              mcpToolsEnabled = mcpToolsEnabled,
              backendSupportsTools = mcpToolsEnabled,
            ),
          callbacks = callbacks,
        )
      } else {
        controller.runPlainTurn(
          router = pinnedRouter(snapshot),
          backendId = snapshot.selectedBackend,
          assistantId = "asst-$current",
          now = current.toLong(),
          generation = current,
          callbacks = callbacks,
        )
      }
    }

    fun cancel() {
      generation += 1
      sendJob?.cancel()
      sendJob = null
      live = null
    }

    suspend fun clearHistory() {
      val inFlight = sendJob
      cancel()
      inFlight?.join()
      store.clear()
      trace = null
      live = null
    }

    private fun pinnedRouter(snapshot: AppSettings): BackendRouter {
      val chosen = if (snapshot.selectedBackend == BackendId.GEMINI) cloud else selected
      return BackendRouter(
        mapOf(
          snapshot.selectedBackend to chosen,
          BackendId.GEMINI to cloud,
        ),
      )
    }

    private fun turnCallbacks(current: Int) =
      object : ChatTurnCallbacks {
        override fun isCurrent(generation: Int): Boolean = generation == lgeneration()

        override suspend fun onNotice(text: String) {
          notices += text
        }

        override suspend fun onError(text: String) {
          error = text
        }

        override suspend fun onLiveAssistant(id: String, content: String, backendName: String) {
          live = content
          liveSnapshots += content
        }

        override suspend fun onClearLiveAssistant() {
          live = null
        }

        override suspend fun onSequentialTrace(traceValue: SequentialTrace?) {
          trace = traceValue
        }
      }

    private fun lgeneration() = generation
  }

  private class InMemoryChatMessageStore : ChatMessageStore {
    private val rows = mutableListOf<MessageEntity>()

    override suspend fun getAll(): List<MessageEntity> = rows.sortedBy { it.createdAt }

    override suspend fun insert(message: MessageEntity) {
      rows += message
    }

    override suspend fun updateContent(id: String, content: String) {
      val index = rows.indexOfFirst { it.id == id }
      if (index >= 0) rows[index] = rows[index].copy(content = content)
    }

    override suspend fun deleteById(id: String) {
      rows.removeAll { it.id == id }
    }

    override suspend fun clear() {
      rows.clear()
    }

    fun roles(): List<String> = rows.sortedBy { it.createdAt }.map { it.role }

    fun contents(): List<String> = rows.sortedBy { it.createdAt }.map { it.content }
  }

  private class ScriptedBackend(private val answers: List<String>) : LlmBackend {
    val calls = mutableListOf<List<ChatMessage>>()

    override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> =
      flow {
        calls += messages
        val text = answers.getOrElse(calls.lastIndex) { answers.last() }
        emit(ChatEvent.Token(text))
        emit(ChatEvent.Completed("stop"))
      }
  }

  private class FailingOnCallBackend(
    private val failOnCall: Int,
    private val message: String,
  ) : LlmBackend {
    var calls = 0

    override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> =
      flow {
        calls += 1
        if (calls == failOnCall) {
          emit(ChatEvent.Error(message))
        } else {
          emit(ChatEvent.Token("ok-" + calls))
          emit(ChatEvent.Completed("stop"))
        }
      }
  }

  private class HangingRevisionBackend(
    private val started: CompletableDeferred<Unit>,
  ) : LlmBackend {
    var calls = 0

    override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> =
      flow {
        calls += 1
        when (calls) {
          1 -> {
            emit(ChatEvent.Token("Entwurf"))
            emit(ChatEvent.Completed("stop"))
          }
          2 -> {
            emit(ChatEvent.Token("Kritik"))
            emit(ChatEvent.Completed("stop"))
          }
          else -> {
            emit(ChatEvent.Token("teil"))
            started.complete(Unit)
            delay(60_000)
            emit(ChatEvent.Token("weise"))
            emit(ChatEvent.Completed("stop"))
          }
        }
      }
  }

  private class HangingFirstCallBackend(
    private val started: CompletableDeferred<Unit>,
  ) : LlmBackend {
    var calls = 0

    override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> =
      flow {
        calls += 1
        started.complete(Unit)
        delay(60_000)
        emit(ChatEvent.Token("spaet"))
        emit(ChatEvent.Completed("stop"))
      }
  }

  private class SlowBackend : LlmBackend {
    override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> =
      flow {
        delay(200_000)
        emit(ChatEvent.Token("spaet"))
        emit(ChatEvent.Completed("stop"))
      }
  }
}
