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
    val prefixed = redactSecrets("tok-secret-long", listOf("tok", "tok-secret-long"))
    assertEquals("***", prefixed)
    assertEquals("••••••••", McpSettingsCodec.maskSecret(server.bearerToken))
    assertEquals("", McpSettingsCodec.maskSecret(""))
  }

  @Test
  fun mergeTurnUpdatesKeepsLiveRevocations() {
    val snapshotServer =
      McpServerConfig(
        id = "srv-1",
        url = "https://mcp.example.com/mcp",
        bearerToken = "old-token",
        consentGranted = true,
        approvedTools = listOf(ApprovedMcpTool("search", "abc"), ApprovedMcpTool("lookup", "def")),
      )
    val snapshot =
      McpSettings(
        toolsEnabled = true,
        servers = listOf(snapshotServer),
        llmPairings = emptyList(),
      )
    val turn =
      snapshot.copy(
        llmPairings = listOf("OPENAI_COMPAT|https://api.example|model"),
      )
    val live =
      McpSettings(
        toolsEnabled = false,
        servers =
          listOf(
            snapshotServer.copy(
              bearerToken = "new-token",
              approvedTools = listOf(ApprovedMcpTool("lookup", "def")),
            ),
          ),
        llmPairings = emptyList(),
      )
    val merged = McpSettingsCodec.mergeTurnUpdates(live, snapshot, turn)
    assertFalse(merged.toolsEnabled)
    assertEquals("new-token", merged.servers.single().bearerToken)
    assertEquals(listOf(ApprovedMcpTool("lookup", "def")), merged.servers.single().approvedTools)
    assertEquals(listOf("OPENAI_COMPAT|https://api.example|model"), merged.llmPairings)
  }

  @Test
  fun mergeTurnUpdatesDropsFingerprintInvalidationWithoutRestoringRemovedServers() {
    val snapshotServer =
      McpServerConfig(
        id = "srv-1",
        url = "https://mcp.example.com/mcp",
        consentGranted = true,
        approvedTools = listOf(ApprovedMcpTool("search", "old")),
      )
    val snapshot = McpSettings(toolsEnabled = true, servers = listOf(snapshotServer, McpServerConfig(id = "gone")))
    val turn = snapshot.copy(servers = listOf(snapshotServer.copy(approvedTools = emptyList())))
    val live = McpSettings(toolsEnabled = true, servers = listOf(snapshotServer))
    val merged = McpSettingsCodec.mergeTurnUpdates(live, snapshot, turn)
    assertEquals(1, merged.servers.size)
    assertTrue(merged.servers.single().approvedTools.isEmpty())
  }

  @Test
  fun pairingKeysAreDistinctPerBackend() {
    val openai =
      McpSettingsCodec.pairingKeyFor(
        backend = box.tink.hybrid.backend.BackendId.OPENAI_COMPAT,
        openAiBaseUrl = "https://api.example",
        openAiModel = "model",
        ollamaHost = "192.168.0.10",
        ollamaModel = "llama",
      )
    val gemini =
      McpSettingsCodec.pairingKeyFor(
        backend = box.tink.hybrid.backend.BackendId.GEMINI,
        openAiBaseUrl = "https://api.example",
        openAiModel = "model",
        ollamaHost = "192.168.0.10",
        ollamaModel = "llama",
      )
    val ollama =
      McpSettingsCodec.pairingKeyFor(
        backend = box.tink.hybrid.backend.BackendId.OLLAMA_LAN,
        openAiBaseUrl = "https://api.example",
        openAiModel = "model",
        ollamaHost = "192.168.0.10",
        ollamaModel = "llama",
      )
    assertEquals("OPENAI_COMPAT|https://api.example|model", openai)
    assertTrue(gemini.startsWith("GEMINI|"))
    assertTrue(ollama.startsWith("OLLAMA_LAN|"))
    assertTrue(setOf(openai, gemini, ollama).size == 3)
  }

  @Test
  fun appSettingsKeysStaySeparateFromMcpPayload() {
    val encoded = McpSettingsCodec.encode(McpSettings(servers = listOf(McpServerConfig(id = "a"))))
    assertTrue(encoded.contains("\"servers\""))
    assertFalse(encoded.contains("gemini_key"))
    assertFalse(encoded.contains("openai_key"))
  }
}
