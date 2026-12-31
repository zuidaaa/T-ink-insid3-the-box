package box.tink.hybrid.mcp

import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object McpToolPolicy {
  fun isReadOnlyEligible(tool: McpTool): Boolean =
    tool.annotations.readOnlyHint == true && tool.annotations.destructiveHint != true

  fun fingerprint(tool: McpTool): String {
    val payload =
      buildJsonObject {
        put("name", tool.name)
        put("description", tool.description.orEmpty())
        put("inputSchema", canonicalize(tool.inputSchema))
        put("annotations", canonicalize(tool.annotations.raw))
      }
    val digest = MessageDigest.getInstance("SHA-256").digest(payload.toString().toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { byte -> "%02x".format(byte) }
  }

  fun reconcile(
    discovered: List<McpTool>,
    previouslyApproved: List<ApprovedMcpTool>,
  ): Pair<List<DiscoveredMcpTool>, List<ApprovedMcpTool>> {
    val approvedByName = previouslyApproved.associateBy { it.name }
    val kept = mutableListOf<ApprovedMcpTool>()
    val views =
      discovered.map { tool ->
        val fingerprint = fingerprint(tool)
        val eligible = isReadOnlyEligible(tool)
        val previous = approvedByName[tool.name]
        val fingerprintMatches = previous != null && previous.fingerprint == fingerprint
        val approved = eligible && fingerprintMatches
        val invalidated = previous != null && !approved
        if (approved) {
          kept += ApprovedMcpTool(tool.name, fingerprint)
        }
        DiscoveredMcpTool(
          tool = tool,
          fingerprint = fingerprint,
          eligible = eligible,
          approved = approved,
          invalidated = invalidated,
        )
      }
    return views to kept
  }

  fun approve(tool: DiscoveredMcpTool): ApprovedMcpTool? {
    if (!tool.eligible) return null
    return ApprovedMcpTool(tool.tool.name, tool.fingerprint)
  }

  fun isCallAllowed(
    toolName: String,
    discovered: McpTool?,
    approved: List<ApprovedMcpTool>,
  ): Boolean {
    val tool = discovered ?: return false
    if (!isReadOnlyEligible(tool)) return false
    val fingerprint = fingerprint(tool)
    return approved.any { it.name == toolName && it.fingerprint == fingerprint }
  }

  internal fun canonicalize(element: JsonElement): JsonElement =
    when (element) {
      is JsonObject ->
        JsonObject(element.entries.sortedBy { it.key }.associate { it.key to canonicalize(it.value) })
      is JsonArray -> JsonArray(element.map { canonicalize(it) })
      is JsonPrimitive, JsonNull -> element
    }
}
