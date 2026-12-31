package box.tink.hybrid.mcp

import box.tink.hybrid.backend.redactSecrets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpSettingsCodecTest {
  @Test
  fun roundTripKeepsServersAndApprovals() {
    val settings =
      McpSettings(
        toolsEnabled = true,
        servers =
          listOf(
            McpServerConfig(
              id = "srv-1",
              displayName = "Lokal",
              url = "https://mcp.example.com/mcp",
              bearerToken = "super-secret-token",
              headers = mapOf("X-Api-Key" to "header-secret"),
              enabled = true,
              consentGranted = true,
              approvedTools = listOf(ApprovedMcpTool("search", "abc123")),
            ),
          ),
      )
    val decoded = McpSettingsCodec.decode(McpSettingsCodec.encode(settings))
    assertEquals(settings, decoded)
  }

  @Test
  fun changingUrlResetsConsentAndApprovals() {
    val previous =
      McpServerConfig(
        id = "srv-1",
        url = "https://old.example.com/mcp",
        consentGranted = true,
        approvedTools = listOf(ApprovedMcpTool("search", "abc")),
      )
    val updated =
      McpSettingsCodec.normalizeAfterUrlChange(
        previous,
        previous.copy(url = "https://new.example.com/mcp"),
      )
    assertFalse(updated.consentGranted)
    assertTrue(updated.approvedTools.isEmpty())
    val sameUrl = McpSettingsCodec.normalizeAfterUrlChange(previous, previous.copy(displayName = "Neu"))
    assertTrue(sameUrl.consentGranted)
    assertEquals(previous.approvedTools, sameUrl.approvedTools)
  }

  @Test
  fun secretsAreRedactedAndMasked() {
    val server =
      McpServerConfig(
        id = "srv-1",
        bearerToken = "super-secret-token",
        headers = mapOf("X-Api-Key" to "header-secret"),
      )
    val leaked = "Authorization Bearer super-secret-token and header-secret"
    val redacted = redactSecrets(leaked, McpSettingsCodec.secretsOf(server))
    assertFalse(redacted.contains("super-secret-token"))
    assertFalse(redacted.contains("header-secret"))
    assertEquals("••••••••", McpSettingsCodec.maskSecret(server.bearerToken))
    assertEquals("", McpSettingsCodec.maskSecret(""))
  }

  @Test
  fun appSettingsKeysStaySeparateFromMcpPayload() {
    val encoded = McpSettingsCodec.encode(McpSettings(servers = listOf(McpServerConfig(id = "a"))))
    assertTrue(encoded.contains("\"servers\""))
    assertFalse(encoded.contains("gemini_key"))
    assertFalse(encoded.contains("openai_key"))
  }
}
