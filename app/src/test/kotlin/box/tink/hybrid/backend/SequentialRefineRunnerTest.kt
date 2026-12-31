package box.tink.hybrid.backend

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SequentialRefineRunnerTest {
  @Test
  fun happyPathRunsDraftCritiqueReviseInOrder() = runTest {
    val backend = ScriptedBackend(listOf("Entwurf A", "Kritik B", "Fertig C"))
    val other = RecordingBackend("cloud")
    val router =
      BackendRouter(
        mapOf(
          BackendId.ON_DEVICE to backend,
          BackendId.GEMINI to other,
        ),
      )
    val callbacks = RecordingCallbacks()
    val history =
      listOf(
        ChatMessage(ChatRole.USER, "alte Frage"),
        ChatMessage(ChatRole.ASSISTANT, "alte Antwort"),
        ChatMessage(ChatRole.USER, "neue Frage"),
      )

    val result =
      SequentialRefineRunner(router, BackendId.ON_DEVICE).run(history, "neue Frage", callbacks)

    assertEquals("Fertig C", result.finalText)
    assertEquals("Entwurf A", result.draft)
    assertEquals("Kritik B", result.critique)
    assertEquals(null, result.error)
    assertEquals(3, backend.calls.size)
    assertEquals(0, other.calls)
    assertEquals(
      listOf(SequentialStage.DRAFT, SequentialStage.CRITIQUE, SequentialStage.REVISE),
      callbacks.stages,
    )
    assertEquals(
      listOf("Schritt 1/3: Entwurf …", "Schritt 2/3: Kritik …", "Schritt 3/3: Überarbeitung …"),
      callbacks.stages.map { it.notice() },
    )
    assertEquals("Fertig C", callbacks.revisionTokens.joinToString(""))
    assertEquals("Fertig C", callbacks.revision)

    val draftMessages = backend.calls[0]
    assertEquals(ChatRole.SYSTEM, draftMessages.first().role)
    assertEquals(SequentialPrompts.DRAFT, draftMessages.first().content)
    assertTrue(draftMessages.any { it.content == "neue Frage" })
    assertTrue(draftMessages.any { it.content == "alte Antwort" })

    val critiqueMessages = backend.calls[1]
    assertEquals(SequentialPrompts.CRITIQUE, critiqueMessages.first().content)
    assertTrue(critiqueMessages.any { it.content == "neue Frage" })
    assertTrue(critiqueMessages.any { it.content == "Entwurf A" })
    assertFalse(critiqueMessages.any { it.content == "alte Antwort" })
    assertEquals(ChatRole.USER, critiqueMessages.last().role)

    val reviseMessages = backend.calls[2]
    assertEquals(SequentialPrompts.REVISE, reviseMessages.first().content)
    assertTrue(reviseMessages.any { it.content == "Entwurf A" })
    assertTrue(reviseMessages.last().content.contains("Kritik B"))
    assertFalse(reviseMessages.any { it.content == "alte Antwort" })
    assertEquals(ChatRole.USER, reviseMessages.last().role)
  }

  @Test
  fun boundsDraftHistoryAndCritiqueContext() = runTest {
    val backend = ScriptedBackend(listOf("D", "K", "R"))
    val router = BackendRouter(mapOf(BackendId.OLLAMA_LAN to backend))
    val history = mutableListOf<ChatMessage>()
    repeat(8) { index ->
      history += ChatMessage(ChatRole.USER, "frage-$index-" + "x".repeat(2_000))
      history += ChatMessage(ChatRole.ASSISTANT, "antwort-$index-" + "y".repeat(2_000))
    }
    history += ChatMessage(ChatRole.USER, "aktuell")

    SequentialRefineRunner(router, BackendId.OLLAMA_LAN).run(history, "aktuell", RecordingCallbacks())

    val draft = backend.calls[0].filter { it.role != ChatRole.SYSTEM }
    assertTrue(draft.size <= SequentialContext.MAX_HISTORY_MESSAGES)
    assertTrue(draft.all { it.content.length <= SequentialContext.MAX_MESSAGE_CHARS + 2 })
    assertEquals("aktuell", draft.last().content)
    assertFalse(draft.any { it.content.startsWith("frage-0") })

    val critique = backend.calls[1]
    assertEquals(4, critique.size)
    assertFalse(critique.any { it.content.startsWith("frage-") })
  }

  @Test
  fun currentQuestionUsesTheSamePromptBoundInEveryStage() = runTest {
    val backend = ScriptedBackend(listOf("D", "K", "R"))
    val router = BackendRouter(mapOf(BackendId.GEMINI to backend))
    val question = "q".repeat(SequentialContext.MAX_MESSAGE_CHARS + 80)

    SequentialRefineRunner(router, BackendId.GEMINI)
      .run(listOf(ChatMessage(ChatRole.USER, question)), question, RecordingCallbacks())

    val expected = SequentialContext.clip(question, SequentialContext.MAX_PROMPT_CHARS)
    assertEquals(expected, backend.calls[0].last { it.role == ChatRole.USER }.content)
    assertEquals(expected, backend.calls[1].first { it.role == ChatRole.USER }.content)
    assertEquals(expected, backend.calls[2].first { it.role == ChatRole.USER }.content)
    assertTrue(expected.length > SequentialContext.MAX_MESSAGE_CHARS)
  }

  @Test
  fun stageFailureStopsWithoutCallingLaterStagesOrCloud() = runTest {
    val local = FailingOnCallBackend(failOnCall = 2, message = "Ollama-Host fehlt")
    val cloud = RecordingBackend("gemini")
    val router =
      BackendRouter(
        mapOf(
          BackendId.OLLAMA_LAN to local,
          BackendId.GEMINI to cloud,
        ),
      )

    val result =
      SequentialRefineRunner(router, BackendId.OLLAMA_LAN)
        .run(listOf(ChatMessage(ChatRole.USER, "hi")), "hi", RecordingCallbacks())

    assertTrue(result.error!!.contains("Schritt 2/3"))
    assertTrue(result.error!!.contains("Ollama-Host fehlt"))
    assertEquals(SequentialStage.CRITIQUE, result.failedStage)
    assertEquals(2, local.calls)
    assertEquals(0, cloud.calls)
    assertEquals("", result.finalText)
  }

  @Test
  fun firstStageFailureDoesNotStartCritique() = runTest {
    val local = FailingOnCallBackend(failOnCall = 1, message = "Kein On-Device-Modell vorhanden.")
    val cloud = RecordingBackend("openai")
    val router =
      BackendRouter(
        mapOf(
          BackendId.ON_DEVICE to local,
          BackendId.OPENAI_COMPAT to cloud,
        ),
      )

    val result =
      SequentialRefineRunner(router, BackendId.ON_DEVICE)
        .run(listOf(ChatMessage(ChatRole.USER, "hi")), "hi", RecordingCallbacks())

    assertTrue(result.error!!.contains("Schritt 1/3"))
    assertEquals(1, local.calls)
    assertEquals(0, cloud.calls)
  }

  @Test
  fun thirdStageFailureKeepsDraftAndCritiqueButNoFinalText() = runTest {
    val backend = FailingOnCallBackend(failOnCall = 3, message = "Gemini-API-Key fehlt.")
    val router = BackendRouter(mapOf(BackendId.GEMINI to backend))
    val callbacks = RecordingCallbacks()

    val result =
      SequentialRefineRunner(router, BackendId.GEMINI)
        .run(listOf(ChatMessage(ChatRole.USER, "hi")), "hi", callbacks)

    assertTrue(result.error!!.contains("Schritt 3/3"))
    assertEquals("ok-1", result.draft)
    assertEquals("ok-2", result.critique)
    assertEquals("", result.finalText)
    assertEquals(3, backend.calls)
  }

  @Test
  fun cancellationDuringCritiqueStopsPipeline() = runTest {
    val started = CompletableDeferred<Unit>()
    val backend =
      object : LlmBackend {
        var calls = 0

        override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> = flow {
          calls += 1
          if (calls == 1) {
            emit(ChatEvent.Token("Entwurf"))
            emit(ChatEvent.Completed("stop"))
          } else {
            started.complete(Unit)
            delay(60_000)
            emit(ChatEvent.Token("zu spaet"))
            emit(ChatEvent.Completed("stop"))
          }
        }
      }
    val router = BackendRouter(mapOf(BackendId.OPENAI_COMPAT to backend))
    val job =
      launch {
        SequentialRefineRunner(router, BackendId.OPENAI_COMPAT)
          .run(listOf(ChatMessage(ChatRole.USER, "hi")), "hi", RecordingCallbacks())
      }
    started.await()
    job.cancel()
    job.join()
    assertEquals(2, backend.calls)
    assertTrue(job.isCancelled)
  }

  @Test
  fun virtualTimeoutIsReportedAsTimeout() = runTest {
    val slow =
      object : LlmBackend {
        override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> = flow {
          delay(200_000)
          emit(ChatEvent.Token("spaet"))
          emit(ChatEvent.Completed("stop"))
        }
      }
    val router = BackendRouter(mapOf(BackendId.ON_DEVICE to slow))
    var stopped = 0
    val result =
      SequentialRefineRunner(router, BackendId.ON_DEVICE, timeoutMs = 180_000, onStopBackend = { stopped += 1 })
        .run(listOf(ChatMessage(ChatRole.USER, "hi")), "hi", RecordingCallbacks())
    assertTrue(result.timedOut)
    assertEquals(SequentialRefineRunner.TIMEOUT_MESSAGE, result.error)
    assertFalse(result.error!!.contains("abgebrochen", ignoreCase = true))
    assertEquals(1, stopped)
  }

  @Test
  fun unexpectedToolCallsStopThePipeline() = runTest {
    val backend =
      object : LlmBackend {
        override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> = flow {
          emit(
            ChatEvent.ToolCalls(
              listOf(ToolCall(id = "1", name = "search", arguments = "{}")),
            ),
          )
        }
      }
    val router = BackendRouter(mapOf(BackendId.GEMINI to backend))
    val result =
      SequentialRefineRunner(router, BackendId.GEMINI)
        .run(listOf(ChatMessage(ChatRole.USER, "hi")), "hi", RecordingCallbacks())
    assertTrue(result.error!!.contains("unerwartete Tool-Aufrufe"))
    assertEquals(SequentialStage.DRAFT, result.failedStage)
  }

  private class ScriptedBackend(private val answers: List<String>) : LlmBackend {
    val calls = mutableListOf<List<ChatMessage>>()

    override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> = flow {
      calls += messages
      val text = answers[calls.lastIndex]
      text.forEach { ch -> emit(ChatEvent.Token(ch.toString())) }
      emit(ChatEvent.Completed("stop"))
    }
  }

  private class RecordingBackend(private val token: String) : LlmBackend {
    var calls = 0

    override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> = flow {
      calls += 1
      emit(ChatEvent.Token(token))
      emit(ChatEvent.Completed("stop"))
    }
  }

  private class FailingOnCallBackend(
    private val failOnCall: Int,
    private val message: String,
  ) : LlmBackend {
    var calls = 0

    override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> = flow {
      calls += 1
      if (calls == failOnCall) {
        emit(ChatEvent.Error(message))
      } else {
        emit(ChatEvent.Token("ok-$calls"))
        emit(ChatEvent.Completed("stop"))
      }
    }
  }

  private class RecordingCallbacks : SequentialRefineCallbacks {
    val stages = mutableListOf<SequentialStage>()
    val revisionTokens = mutableListOf<String>()
    var revision: String = ""
      private set

    override suspend fun onStage(stage: SequentialStage) {
      stages += stage
    }

    override suspend fun onBackendNotice(text: String) = Unit

    override suspend fun onDraftReady(draft: String) = Unit

    override suspend fun onCritiqueReady(critique: String) = Unit

    override suspend fun onRevisionToken(text: String) {
      revisionTokens += text
      revision += text
    }
  }
}
