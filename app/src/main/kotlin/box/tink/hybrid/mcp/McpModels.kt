package box.tink.hybrid.mcp

import kotlinx.serialization.json.JsonObject

data class McpToolAnnotations(
  val readOnlyHint: Boolean? = null,
  val destructiveHint: Boolean? = null,
  val raw: JsonObject = JsonObject(emptyMap()),
)

data class McpTool(
  val name: String,
  val description: String? = null,
  val inputSchema: JsonObject = JsonObject(emptyMap()),
  val annotations: McpToolAnnotations = McpToolAnnotations(),
)

data class ApprovedMcpTool(
  val name: String,
  val fingerprint: String,
)

data class McpServerConfig(
  val id: String,
  val displayName: String = "",
  val url: String = "",
  val bearerToken: String = "",
  val headers: Map<String, String> = emptyMap(),
  val enabled: Boolean = true,
  val consentGranted: Boolean = false,
  val approvedTools: List<ApprovedMcpTool> = emptyList(),
)

data class McpSettings(
  val toolsEnabled: Boolean = false,
  val servers: List<McpServerConfig> = emptyList(),
  val llmPairings: List<String> = emptyList(),
)

data class DiscoveredMcpTool(
  val tool: McpTool,
  val fingerprint: String,
  val eligible: Boolean,
  val approved: Boolean,
  val invalidated: Boolean,
)

data class McpDiscoveryResult(
  val tools: List<DiscoveredMcpTool>,
  val invalidatedNames: List<String>,
  val cleartextWarning: Boolean,
)

class McpException(message: String) : java.io.IOException(message)
