package box.tink.hybrid.backend

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

  @Test
  fun treatsUnspecifiedTrailingDotAndLocalNamesAsLan() {
    assertTrue(LanHostPolicy.isLanHost("0.0.0.0"))
    assertTrue(LanHostPolicy.isLanHost("::"))
    assertTrue(LanHostPolicy.isLanHost("[::]"))
    assertTrue(LanHostPolicy.isLanHost("localhost."))
    assertTrue(LanHostPolicy.isLanHost("printer.local."))
    assertTrue(LanHostPolicy.isLanHost("127.0.0.1."))
    assertTrue(LanHostPolicy.isLoopback("localhost."))
    assertTrue(LanHostPolicy.isLoopback("0.0.0.0"))
    assertTrue(LanHostPolicy.resolve("localhost.") is LanHostResult.Ok)
    assertTrue(LanHostPolicy.resolve("nas.local.") is LanHostResult.Ok)
    assertFalse(LanHostPolicy.isLanHost("1.1.1.1"))
    assertTrue(LanHostPolicy.isLocalAddress(InetAddress.getByName("0.0.0.0")))
    assertTrue(LanHostPolicy.isLocalAddress(InetAddress.getByName("::")))
  }

  @Test
  fun mcpDefaultsToHttpsAndPreservesPath() {
    val result = LanHostPolicy.resolveMcp("mcp.example.com/mcp")
    assertTrue(result is McpUrlResult.Ok)
    val endpoint = (result as McpUrlResult.Ok).endpoint
    assertEquals("https", endpoint.scheme)
    assertEquals(443, endpoint.port)
    assertEquals("/mcp", endpoint.path)
    assertEquals("https://mcp.example.com/mcp", endpoint.url)
    assertFalse(endpoint.cleartextWarning)
  }

  @Test
  fun mcpRequiresHttpsForPublicHosts() {
    val result = LanHostPolicy.resolveMcp("http://mcp.example.com/mcp")
    assertTrue(result is McpUrlResult.Rejected)
    assertTrue((result as McpUrlResult.Rejected).reason.contains("HTTPS"))
  }

  @Test
  fun mcpAllowsLanHttpWithCleartextWarning() {
    val result = LanHostPolicy.resolveMcp("http://192.168.1.20:8080/mcp")
    assertTrue(result is McpUrlResult.Ok)
    val endpoint = (result as McpUrlResult.Ok).endpoint
    assertEquals("http", endpoint.scheme)
    assertEquals("/mcp", endpoint.path)
    assertEquals("http://192.168.1.20:8080/mcp", endpoint.url)
    assertTrue(endpoint.cleartextWarning)
  }

  @Test
  fun mcpRejectsEmbeddedCredentialsAndUnsupportedSchemes() {
    val credentials = LanHostPolicy.resolveMcp("https://user:secret@mcp.example.com/mcp")
    assertTrue(credentials is McpUrlResult.Rejected)
    assertTrue((credentials as McpUrlResult.Rejected).reason.contains("Zugangsdaten"))
    val scheme = LanHostPolicy.resolveMcp("ftp://mcp.example.com/mcp")
    assertTrue(scheme is McpUrlResult.Rejected)
  }
}
