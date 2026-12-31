package box.tink.hybrid.ui

import box.tink.hybrid.backend.ChatMessage
import box.tink.hybrid.backend.ChatRole

object ChatHistory {
  fun includeInRequest(role: ChatRole, content: String): Boolean {
    if (role == ChatRole.TOOL) return false
    if (role != ChatRole.ASSISTANT) return content.isNotBlank()
    val trimmed = content.trim()
    if (trimmed.isEmpty()) return false
    if (trimmed == "(abgebrochen)") return false
    return true
  }

  /**
   * Builds the next request. An unanswered user turn stays in the transcript,
   * but it is omitted here so the model history keeps alternating roles.
   * The latest user message is kept, because that is the prompt being sent.
   */
  fun forRequest(messages: List<ChatMessage>): List<ChatMessage> {
    val kept = messages.filter { includeInRequest(it.role, it.content) }
    val out = mutableListOf<ChatMessage>()
    var pendingUser: ChatMessage? = null
    for (message in kept) {
      when (message.role) {
        ChatRole.USER -> pendingUser = message
        ChatRole.ASSISTANT -> {
          val user = pendingUser
          if (user != null) {
            out += user
            out += message
            pendingUser = null
          }
        }
        ChatRole.SYSTEM -> out += message
        ChatRole.TOOL -> Unit
      }
    }
    pendingUser?.let { out += it }
    return out
  }
}
