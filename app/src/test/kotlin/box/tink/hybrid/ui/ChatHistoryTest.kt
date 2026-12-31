package box.tink.hybrid.ui

import box.tink.hybrid.backend.ChatRole
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatHistoryTest {
  @Test
  fun statusRowsStayOutOfTheNextRequest() {
    assertFalse(ChatHistory.includeInRequest(ChatRole.ASSISTANT, ""))
    assertFalse(ChatHistory.includeInRequest(ChatRole.ASSISTANT, "(abgebrochen)"))
    assertFalse(ChatHistory.includeInRequest(ChatRole.ASSISTANT, "Fehler: Kein Netz"))
    assertTrue(ChatHistory.includeInRequest(ChatRole.ASSISTANT, "Eine echte Antwort"))
    assertTrue(ChatHistory.includeInRequest(ChatRole.USER, "Hallo"))
  }
}
