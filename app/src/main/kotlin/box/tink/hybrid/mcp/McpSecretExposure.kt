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
    redactJson(element, secrets, emptyMap())

  private fun redactJson(
    element: JsonElement,
    secrets: List<String>,
    propertyRenames: Map<String, String>,
  ): JsonElement =
    when (element) {
      is JsonObject -> {
        val localRenames = uniqueRedactedKeys(element.keys, secrets)
        val nestedPropertyRenames =
          (element["properties"] as? JsonObject)?.let { uniqueRedactedKeys(it.keys, secrets) }
            ?: localRenames
        val redacted = linkedMapOf<String, JsonElement>()
        element.forEach { (key, value) ->
          val next = localRenames.getValue(key)
          redacted[next] =
            when {
              (key == "required" || key == "dependentRequired") && value is JsonArray ->
                JsonArray(value.map { rewriteSchemaName(it, secrets, nestedPropertyRenames) })
              key == "properties" && value is JsonObject ->
                redactProperties(value, secrets)
              key == "dependentRequired" && value is JsonObject ->
                redactDependentRequired(value, secrets, nestedPropertyRenames)
              else -> redactJson(value, secrets, nestedPropertyRenames)
            }
        }
        JsonObject(redacted)
      }
      is JsonArray -> JsonArray(element.map { redactJson(it, secrets, propertyRenames) })
      is JsonPrimitive ->
        if (element.isString) {
          JsonPrimitive(redactSecrets(element.content, secrets))
        } else {
          element
        }
      JsonNull -> JsonNull
    }

  private fun redactProperties(properties: JsonObject, secrets: List<String>): JsonObject {
    val renames = uniqueRedactedKeys(properties.keys, secrets)
    val redacted = linkedMapOf<String, JsonElement>()
    properties.forEach { (key, value) ->
      redacted[renames.getValue(key)] = redactJson(value, secrets, emptyMap())
    }
    return JsonObject(redacted)
  }

  private fun redactDependentRequired(
    value: JsonObject,
    secrets: List<String>,
    propertyRenames: Map<String, String>,
  ): JsonObject {
    val rewrittenKeys =
      value.keys.associateWith { key ->
        propertyRenames[key] ?: redactSecrets(key, secrets)
      }
    val uniqueKeys = uniquifyMappedKeys(rewrittenKeys)
    val redacted = linkedMapOf<String, JsonElement>()
    value.forEach { (key, nested) ->
      redacted[uniqueKeys.getValue(key)] =
        if (nested is JsonArray) {
          JsonArray(nested.map { rewriteSchemaName(it, secrets, propertyRenames) })
        } else {
          redactJson(nested, secrets, propertyRenames)
        }
    }
    return JsonObject(redacted)
  }

  private fun rewriteSchemaName(
    element: JsonElement,
    secrets: List<String>,
    propertyRenames: Map<String, String>,
  ): JsonElement {
    if (element is JsonPrimitive && element.isString) {
      val original = element.content
      propertyRenames[original]?.let { return JsonPrimitive(it) }
      return JsonPrimitive(redactSecrets(original, secrets))
    }
    return redactJson(element, secrets, propertyRenames)
  }

  private fun uniqueRedactedKeys(keys: Set<String>, secrets: List<String>): Map<String, String> =
    uniquifyMappedKeys(keys.associateWith { key -> redactSecrets(key, secrets) })

  private fun uniquifyMappedKeys(mapped: Map<String, String>): Map<String, String> {
    val used = linkedSetOf<String>()
    val renames = linkedMapOf<String, String>()
    mapped.forEach { (key, base) ->
      var next = base
      var suffix = 2
      while (!used.add(next)) {
        next = "${base}_$suffix"
        suffix += 1
      }
      renames[key] = next
    }
    return renames
  }
}
