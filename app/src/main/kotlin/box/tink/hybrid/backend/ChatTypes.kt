package box.tink.hybrid.backend

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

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
  TOOL,
}

data class ToolDefinition(
  val name: String,
  val description: String? = null,
  val parameters: JsonObject = JsonObject(emptyMap()),
)

data class ToolCall(
  val id: String,
  val name: String,
  val arguments: String,
)

data class ToolResult(
  val toolCallId: String,
  val name: String,
  val content: String,
  val isError: Boolean = false,
)

data class ChatMessage(
  val role: ChatRole,
  val content: String,
  val toolCalls: List<ToolCall> = emptyList(),
  val toolCallId: String? = null,
  val name: String? = null,
)

sealed class ChatEvent {
  data class Token(val text: String) : ChatEvent()

  data class Notice(val text: String) : ChatEvent()

  data class Completed(val finishReason: String? = null) : ChatEvent()

  data class Error(val message: String) : ChatEvent()

  data class ToolCalls(
    val calls: List<ToolCall>,
    val finishReason: String? = null,
  ) : ChatEvent()
}

fun interface NetworkChecker {
  fun isOnline(): Boolean
}

fun interface LlmBackend {
  fun streamChat(messages: List<ChatMessage>): kotlinx.coroutines.flow.Flow<ChatEvent>
}

interface ToolCallingBackend {
  fun streamChatWithTools(
    messages: List<ChatMessage>,
    tools: List<ToolDefinition>,
  ): Flow<ChatEvent>
}

fun ChatMessage.isToolTurnMessage(): Boolean =
  role == ChatRole.TOOL || toolCalls.isNotEmpty()
