package box.tink.hybrid.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RedirectHopPolicyTest {
  @Test
  fun publicOriginCannotRedirectOntoLoopbackOrLan() {
    assertEquals(
      RedirectHopPolicy.LOCAL_REDIRECT,
      RedirectHopPolicy.check("api.openai.com", "http", "127.0.0.1"),
    )
    assertEquals(
      RedirectHopPolicy.LOCAL_REDIRECT,
      RedirectHopPolicy.check("generativelanguage.googleapis.com", "https", "192.168.1.10"),
    )
    assertEquals(
      RedirectHopPolicy.LOCAL_REDIRECT,
      RedirectHopPolicy.check("huggingface.co", "http", "169.254.169.254"),
    )
  }

  @Test
  fun lanOriginMayStayOnTheLan() {
    assertNull(RedirectHopPolicy.check("192.168.1.10", "http", "192.168.1.20"))
    assertNull(RedirectHopPolicy.check("localhost", "http", "127.0.0.1"))
  }

  @Test
  fun publicHttpsRedirectStaysPublic() {
    assertNull(RedirectHopPolicy.check("huggingface.co", "https", "cdn.example.com"))
    assertEquals(
      "Cleartext-HTTP ist nur für private LAN-Adressen, localhost oder .local erlaubt.",
      RedirectHopPolicy.check("huggingface.co", "http", "cdn.example.com"),
    )
  }
}
