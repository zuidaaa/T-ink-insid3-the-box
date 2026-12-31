package box.tink.hybrid.backend

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackendRouterTest {
  @Test
  fun selectsOnlyTheChosenBackend() = runTest {
    val onDevice = RecordingBackend("local")
    val ollama = RecordingBackend("lan")
    val gemini = RecordingBackend("gemini")
    val openai = RecordingBackend("openai")
    val router =
      BackendRouter(
        mapOf(
          BackendId.ON_DEVICE to onDevice,
          BackendId.OLLAMA_LAN to ollama,
          BackendId.GEMINI to gemini,
          BackendId.OPENAI_COMPAT to openai,
        ),
      )

    val events = router.streamChat(BackendId.OLLAMA_LAN, listOf(user("hi"))).toList()

    assertEquals(listOf(ChatEvent.Token("lan"), ChatEvent.Completed("stop")), events)
    assertEquals(1, ollama.calls)
    assertEquals(0, onDevice.calls)
    assertEquals(0, gemini.calls)
    assertEquals(0, openai.calls)
  }

  @Test
  fun doesNotFallBackToCloudWhenLocalFails() = runTest {
    val onDevice = FailingBackend("On-Device-Modell fehlt")
    val gemini = RecordingBackend("gemini")
    val openai = RecordingBackend("openai")
    val router =
      BackendRouter(
        mapOf(
          BackendId.ON_DEVICE to onDevice,
          BackendId.GEMINI to gemini,
          BackendId.OPENAI_COMPAT to openai,
        ),
      )

    val events = router.streamChat(BackendId.ON_DEVICE, listOf(user("hi"))).toList()

    assertTrue(events.single() is ChatEvent.Error)
    assertEquals(1, onDevice.calls)
    assertEquals(0, gemini.calls)
    assertEquals(0, openai.calls)
  }

  @Test
  fun toolCallingDoesNotFallBackToAnotherBackend() = runTest {
    val openai = RecordingToolBackend("openai")
    val gemini = RecordingBackend("gemini")
    val router =
      BackendRouter(
        mapOf(
          BackendId.OPENAI_COMPAT to openai,
          BackendId.GEMINI to gemini,
        ),
      )

    val events =
      router.streamChatWithTools(BackendId.OPENAI_COMPAT, listOf(user("hi")), emptyList()).toList()
    assertEquals(listOf(ChatEvent.Token("openai"), ChatEvent.Completed("stop")), events)
    assertEquals(1, openai.toolCalls)
    assertEquals(0, gemini.calls)

    val rejected =
      router.streamChatWithTools(BackendId.GEMINI, listOf(user("hi")), emptyList()).toList()
    assertTrue(rejected.single() is ChatEvent.Error)
    assertEquals(0, gemini.calls)
    assertEquals(1, openai.toolCalls)
  }

  @Test
  fun geminiAndOllamaToolBackendsStayPinned() = runTest {
    val gemini = RecordingToolBackend("gemini")
    val ollama = RecordingToolBackend("lan")
    val openai = RecordingToolBackend("openai")
    val router =
      BackendRouter(
        mapOf(
          BackendId.GEMINI to gemini,
          BackendId.OLLAMA_LAN to ollama,
          BackendId.OPENAI_COMPAT to openai,
        ),
      )

    val geminiEvents =
      router.streamChatWithTools(BackendId.GEMINI, listOf(user("hi")), emptyList()).toList()
    assertEquals(listOf(ChatEvent.Token("gemini"), ChatEvent.Completed("stop")), geminiEvents)
    assertEquals(1, gemini.toolCalls)
    assertEquals(0, ollama.toolCalls)
    assertEquals(0, openai.toolCalls)

    val ollamaEvents =
      router.streamChatWithTools(BackendId.OLLAMA_LAN, listOf(user("hi")), emptyList()).toList()
    assertEquals(listOf(ChatEvent.Token("lan"), ChatEvent.Completed("stop")), ollamaEvents)
    assertEquals(1, ollama.toolCalls)
    assertEquals(1, gemini.toolCalls)
    assertEquals(0, openai.toolCalls)
  }

  @Test
  fun doesNotFallBackWhenLanFails() = runTest {
    val ollama = FailingBackend("Ollama-Host fehlt")
    val gemini = RecordingBackend("gemini")
    val router =
      BackendRouter(
        mapOf(
          BackendId.OLLAMA_LAN to ollama,
          BackendId.GEMINI to gemini,
        ),
      )

    val events = router.streamChat(BackendId.OLLAMA_LAN, listOf(user("hi"))).toList()

    assertTrue(events.single() is ChatEvent.Error)
    assertEquals(0, gemini.calls)
  }

  private fun user(text: String) = ChatMessage(ChatRole.USER, text)

  private class RecordingBackend(private val token: String) : LlmBackend {
    var calls = 0

    override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> = flow {
      calls += 1
      emit(ChatEvent.Token(token))
      emit(ChatEvent.Completed("stop"))
    }
  }

  private class RecordingToolBackend(private val token: String) : LlmBackend, ToolCallingBackend {
    var calls = 0
    var toolCalls = 0

    override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> = flow {
      calls += 1
      emit(ChatEvent.Token(token))
      emit(ChatEvent.Completed("stop"))
    }

    override fun streamChatWithTools(
      messages: List<ChatMessage>,
      tools: List<ToolDefinition>,
    ): Flow<ChatEvent> = flow {
      toolCalls += 1
      emit(ChatEvent.Token(token))
      emit(ChatEvent.Completed("stop"))
    }
  }

  private class FailingBackend(private val message: String) : LlmBackend {
    var calls = 0

    override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> = flow {
      calls += 1
      emit(ChatEvent.Error(message))
    }
  }
}
