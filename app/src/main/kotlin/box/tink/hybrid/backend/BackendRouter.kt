package box.tink.hybrid.backend

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Routes chat to exactly one selected backend. Never substitutes another backend
 * when the chosen one fails or is incomplete.
 */
class BackendRouter(
  private val backends: Map<BackendId, LlmBackend>,
) {
  fun streamChat(selected: BackendId, messages: List<ChatMessage>): Flow<ChatEvent> {
    val backend = backends[selected]
      ?: return flow {
        emit(ChatEvent.Error("Backend ${selected.displayName} ist nicht verfügbar."))
      }
    return backend.streamChat(messages)
  }

  fun supportsToolCalling(selected: BackendId): Boolean = backends[selected] is ToolCallingBackend

  fun streamChatWithTools(
    selected: BackendId,
    messages: List<ChatMessage>,
    tools: List<ToolDefinition>,
  ): Flow<ChatEvent> {
    val backend =
      backends[selected]
        ?: return flow {
          emit(ChatEvent.Error("Backend ${selected.displayName} ist nicht verfügbar."))
        }
    val toolBackend = backend as? ToolCallingBackend
      ?: return flow {
        emit(
          ChatEvent.Error(
            "Backend ${selected.displayName} unterstützt keine MCP-Tools. Es gibt keinen automatischen Wechsel.",
          ),
        )
      }
    return toolBackend.streamChatWithTools(messages, tools)
  }
}
