package box.tink.hybrid.backend

enum class BackendId(val displayName: String) {
  ON_DEVICE("On-Device"),
  OLLAMA_LAN("Ollama-LAN"),
  GEMINI("Gemini"),
  OPENAI_COMPAT("OpenAI-kompatibel"),
}

enum class ChatRole {
  USER,
  ASSISTANT,
  SYSTEM,
}

data class ChatMessage(
  val role: ChatRole,
  val content: String,
)

sealed class ChatEvent {
  data class Token(val text: String) : ChatEvent()

  data class Notice(val text: String) : ChatEvent()

  data class Completed(val finishReason: String? = null) : ChatEvent()

  data class Error(val message: String) : ChatEvent()
}

fun interface NetworkChecker {
  fun isOnline(): Boolean
}

fun interface LlmBackend {
  fun streamChat(messages: List<ChatMessage>): kotlinx.coroutines.flow.Flow<ChatEvent>
}
