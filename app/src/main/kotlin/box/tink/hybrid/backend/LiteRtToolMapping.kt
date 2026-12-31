package box.tink.hybrid.backend

import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Maps MCP tool definitions and chat history for On-Device tool turns.
 * Native LiteRT objects are built in [LiteRtBackend]; this stays JVM-testable.
 */
object LiteRtToolMapping {
  private val json = Json { ignoreUnknownKeys = true }
  private val nextCallId = AtomicLong(1)

  fun toolDescriptionJson(definition: ToolDefinition): String =
    buildJsonObject {
      put("name", definition.name)
      put("description", definition.description.orEmpty())
      put("parameters", definition.parameters)
    }.toString()

  fun toAppCalls(calls: List<Pair<String, Map<String, *>>>): List<ToolCall> =
    calls.mapIndexed { index, (name, arguments) ->
      ToolCall(
        id = "call_${nextCallId.getAndIncrement()}_${index}_$name",
        name = name,
        arguments = encodeArguments(arguments),
      )
    }

  fun encodeArguments(arguments: Map<String, *>): String =
    JsonObject(arguments.mapValues { (_, value) -> toJson(value) }).toString()

  fun decodeArguments(raw: String): Map<String, Any?> {
    val parsed = runCatching { json.parseToJsonElement(raw.ifBlank { "{}" }) }.getOrNull()
    val obj = parsed as? JsonObject ?: return emptyMap()
    return obj.mapValues { (_, value) -> fromJson(value) }
  }

  fun conversationalTurns(messages: List<ChatMessage>): List<ChatMessage> =
    messages.filter { it.role != ChatRole.SYSTEM }

  private fun toJson(value: Any?): JsonElement =
    when (value) {
      null -> JsonNull
      is JsonElement -> value
      is String -> JsonPrimitive(value)
      is Boolean -> JsonPrimitive(value)
      is Int -> JsonPrimitive(value)
      is Long -> JsonPrimitive(value)
      is Float -> JsonPrimitive(value)
      is Double -> JsonPrimitive(value)
      is Number -> JsonPrimitive(value.toDouble())
      is Map<*, *> ->
        JsonObject(
          value.entries.associate { (key, nested) -> key.toString() to toJson(nested) },
        )
      is Iterable<*> -> JsonArray(value.map { toJson(it) })
      is Array<*> -> JsonArray(value.map { toJson(it) })
      else -> JsonPrimitive(value.toString())
    }

  private fun fromJson(value: JsonElement): Any? =
    when (value) {
      JsonNull -> null
      is JsonPrimitive ->
        when {
          value.isString -> value.content
          value.content == "true" || value.content == "false" -> value.content.toBoolean()
          value.content.toLongOrNull() != null -> value.content.toLong()
          value.content.toDoubleOrNull() != null -> value.content.toDouble()
          else -> value.content
        }
      is JsonObject -> value.mapValues { (_, nested) -> fromJson(nested) }
      is JsonArray -> value.map { fromJson(it) }
    }
}
