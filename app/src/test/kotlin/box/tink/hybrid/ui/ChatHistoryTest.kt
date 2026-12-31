package box.tink.hybrid.ui

import box.tink.hybrid.backend.ChatMessage
import box.tink.hybrid.backend.ChatRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatHistoryTest {
  @Test
  fun emptyAndCancelledRepliesStayOutOfTheNextRequest() {
    assertFalse(ChatHistory.includeInRequest(ChatRole.ASSISTANT, ""))
    assertFalse(ChatHistory.includeInRequest(ChatRole.ASSISTANT, "(abgebrochen)"))
    assertTrue(ChatHistory.includeInRequest(ChatRole.ASSISTANT, "Fehler: das ist eine echte Antwort"))
    assertTrue(ChatHistory.includeInRequest(ChatRole.USER, "Hallo"))
    assertFalse(ChatHistory.includeInRequest(ChatRole.TOOL, "tool-result"))
  }

  @Test
  fun unansweredUserTurnDoesNotBreakAlternation() {
    val history =
      ChatHistory.forRequest(
        listOf(
          ChatMessage(ChatRole.USER, "erste"),
          ChatMessage(ChatRole.ASSISTANT, "antwort"),
          ChatMessage(ChatRole.USER, "fehlgeschlagen"),
          ChatMessage(ChatRole.USER, "nochmal"),
        ),
      )
    assertEquals(
      listOf(
        ChatMessage(ChatRole.USER, "erste"),
        ChatMessage(ChatRole.ASSISTANT, "antwort"),
        ChatMessage(ChatRole.USER, "nochmal"),
      ),
      history,
    )
  }
}
