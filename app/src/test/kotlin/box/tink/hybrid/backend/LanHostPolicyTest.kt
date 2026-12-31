package box.tink.hybrid.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanHostPolicyTest {
  @Test
  fun acceptsPrivateHttpWithDefaultPort() {
    val result = LanHostPolicy.resolve("192.168.1.20")
    assertTrue(result is LanHostResult.Ok)
    val endpoint = (result as LanHostResult.Ok).endpoint
    assertEquals("http", endpoint.scheme)
    assertEquals("192.168.1.20", endpoint.host)
    assertEquals(11434, endpoint.port)
    assertEquals("http://192.168.1.20:11434", endpoint.baseUrl)
  }

  @Test
  fun acceptsLocalhostAndDotLocal() {
    assertTrue(LanHostPolicy.resolve("localhost") is LanHostResult.Ok)
    assertTrue(LanHostPolicy.resolve("127.0.0.1:11434") is LanHostResult.Ok)
    assertTrue(LanHostPolicy.resolve("nas.local") is LanHostResult.Ok)
    assertTrue(LanHostPolicy.resolve("10.0.0.8") is LanHostResult.Ok)
    assertTrue(LanHostPolicy.resolve("172.16.4.1") is LanHostResult.Ok)
  }

  @Test
  fun rejectsPublicHttp() {
    val result = LanHostPolicy.resolve("http://example.com:11434")
    assertTrue(result is LanHostResult.Rejected)
    assertTrue((result as LanHostResult.Rejected).reason.contains("HTTPS"))
  }

  @Test
  fun allowsPublicHttps() {
    val result = LanHostPolicy.resolve("https://ollama.example.com")
    assertTrue(result is LanHostResult.Ok)
    val endpoint = (result as LanHostResult.Ok).endpoint
    assertEquals("https", endpoint.scheme)
    assertEquals("ollama.example.com", endpoint.host)
  }

  @Test
  fun rejectsEmptyHost() {
    val result = LanHostPolicy.resolve("  ")
    assertTrue(result is LanHostResult.Rejected)
  }
}
