package box.tink.hybrid.backend

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MissingConfigErrorTest {
  private val client = OkHttpClient()
  private val online = NetworkChecker { true }
  private val offline = NetworkChecker { false }

  @Test
  fun geminiMissingKey() = runTest {
    val backend = GeminiBackend(apiKey = { "" }, network = online, client = client)
    val events = backend.streamChat(listOf(ChatMessage(ChatRole.USER, "hi"))).toList()
    assertEquals(ChatEvent.Error(BackendPreconditions.MISSING_GEMINI_KEY), events.single())
  }

  @Test
  fun geminiMissingNetwork() = runTest {
    val backend = GeminiBackend(apiKey = { "secret" }, network = offline, client = client)
    val events = backend.streamChat(listOf(ChatMessage(ChatRole.USER, "hi"))).toList()
    assertEquals(ChatEvent.Error(BackendPreconditions.MISSING_NETWORK), events.single())
  }

  @Test
  fun openAiMissingKeyHostAndModel() = runTest {
    val missingBase =
      OpenAiCompatBackend({ "" }, { "k" }, { "m" }, online, client)
        .streamChat(listOf(ChatMessage(ChatRole.USER, "hi")))
        .toList()
    assertEquals(ChatEvent.Error(BackendPreconditions.MISSING_OPENAI_BASE), missingBase.single())

    val missingKey =
      OpenAiCompatBackend({ "https://api.openai.com/v1" }, { "" }, { "m" }, online, client)
        .streamChat(listOf(ChatMessage(ChatRole.USER, "hi")))
        .toList()
    assertEquals(ChatEvent.Error(BackendPreconditions.MISSING_OPENAI_KEY), missingKey.single())

    val missingModel =
      OpenAiCompatBackend({ "https://api.openai.com/v1" }, { "k" }, { "" }, online, client)
        .streamChat(listOf(ChatMessage(ChatRole.USER, "hi")))
        .toList()
    assertEquals(ChatEvent.Error(BackendPreconditions.MISSING_OPENAI_MODEL), missingModel.single())
  }

  @Test
  fun openAiMissingNetwork() = runTest {
    val events =
      OpenAiCompatBackend(
          { "https://api.openai.com/v1" },
          { "k" },
          { "gpt" },
          offline,
          client,
        )
        .streamChat(listOf(ChatMessage(ChatRole.USER, "hi")))
        .toList()
    assertEquals(ChatEvent.Error(BackendPreconditions.MISSING_NETWORK), events.single())
  }

  @Test
  fun ollamaMissingHostAndModel() = runTest {
    val missingHost =
      OllamaLanBackend({ "" }, { "llama" }, online, client)
        .streamChat(listOf(ChatMessage(ChatRole.USER, "hi")))
        .toList()
    assertTrue(missingHost.single() is ChatEvent.Error)

    val missingModel =
      OllamaLanBackend({ "192.168.0.10" }, { "" }, online, client)
        .streamChat(listOf(ChatMessage(ChatRole.USER, "hi")))
        .toList()
    assertEquals(ChatEvent.Error(BackendPreconditions.MISSING_OLLAMA_MODEL), missingModel.single())
  }

  @Test
  fun ollamaMissingNetwork() = runTest {
    val events =
      OllamaLanBackend({ "https://ollama.example.com" }, { "llama" }, offline, client)
        .streamChat(listOf(ChatMessage(ChatRole.USER, "hi")))
        .toList()
    assertEquals(ChatEvent.Error(BackendPreconditions.MISSING_NETWORK), events.single())
  }

  @Test
  fun lanOllamaDoesNotRequireInternet() {
    assertEquals(
      null,
      BackendPreconditions.ollama("192.168.0.10", "llama", online = false, localEndpoint = true),
    )
  }

  @Test
  fun onDeviceMissingModel() {
    assertEquals(
      ChatEvent.Error(BackendPreconditions.MISSING_ON_DEVICE_MODEL),
      BackendPreconditions.onDevice(false),
    )
  }
}
