package box.tink.hybrid.mcp

import box.tink.hybrid.backend.ToolDefinition
import box.tink.hybrid.backend.redactSecrets
import box.tink.hybrid.backend.redactSecretsAndFragments
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Collects snapshot and live MCP secrets and redacts them from anything that
 * can reach the UI or an LLM backend.
 */
object McpSecretExposure {
  fun secretsForTurn(
    snapshot: McpSettings,
    live: McpSettings?,
    extraServer: McpServerConfig? = null,
  ): List<String> {
    val values =
      buildList {
        addAll(McpSettingsCodec.secretsOf(snapshot))
        live?.let { addAll(McpSettingsCodec.secretsOf(it)) }
        extraServer?.let { addAll(McpSettingsCodec.secretsOf(it)) }
      }
    return values.filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }
  }

  fun redactText(text: String, secrets: List<String>): String = redactSecretsAndFragments(text, secrets)

  fun redactThenCap(
    text: String,
    secrets: List<String>,
    maxBytes: Int = McpToolResultFormatter.MAX_RESULT_BYTES,
  ): String {
    val redacted = redactText(text, secrets)
    val capped = McpToolResultFormatter.capUtf8(redacted, maxBytes)
    return redactText(capped, secrets)
  }

  fun redactToolDefinition(tool: ToolDefinition, secrets: List<String>): ToolDefinition =
    ToolDefinition(
      name = redactSecrets(tool.name, secrets),
      description = tool.description?.let { redactSecrets(it, secrets) },
      parameters = redactJson(tool.parameters, secrets) as JsonObject,
    )

  fun redactJson(element: JsonElement, secrets: List<String>): JsonElement =
    when (element) {
      is JsonObject -> {
        val redacted = linkedMapOf<String, JsonElement>()
        element.forEach { (key, value) ->
          val base = redactSecrets(key, secrets)
          var next = base
          var suffix = 2
          while (redacted.containsKey(next)) {
            next = "${base}_$suffix"
            suffix += 1
          }
          redacted[next] = redactJson(value, secrets)
        }
        JsonObject(redacted)
      }
      is JsonArray -> JsonArray(element.map { redactJson(it, secrets) })
      is JsonPrimitive ->
        if (element.isString) {
          JsonPrimitive(redactSecrets(element.content, secrets))
        } else {
          element
        }
      JsonNull -> JsonNull
    }
}
