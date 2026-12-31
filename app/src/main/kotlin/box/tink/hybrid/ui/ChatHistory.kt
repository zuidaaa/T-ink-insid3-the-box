package box.tink.hybrid.ui

import box.tink.hybrid.backend.ChatRole

object ChatHistory {
  fun includeInRequest(role: ChatRole, content: String): Boolean {
    if (role != ChatRole.ASSISTANT) return content.isNotBlank()
    val trimmed = content.trim()
    if (trimmed.isEmpty()) return false
    if (trimmed == "(abgebrochen)") return false
    if (trimmed.startsWith("Fehler:")) return false
    return true
  }
}
