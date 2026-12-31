package box.tink.hybrid.backend

import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val json = Json { ignoreUnknownKeys = true }

fun parseProviderError(payload: String): String? {
  val root =
    try {
      json.parseToJsonElement(payload)
    } catch (_: Exception) {
      return null
    }
  val obj = root as? JsonObject ?: return null
  val error = obj["error"] ?: return null
  if (error is JsonNull) return null
  val message =
    when (error) {
      is JsonPrimitive -> error.contentOrNull
      is JsonObject ->
        (error["message"] as? JsonPrimitive)?.contentOrNull
          ?: error.toString()
      else -> error.toString()
    }
  return message?.takeIf { it.isNotBlank() } ?: "Anbieterfehler ohne Meldung."
}

fun requireNoProviderError(payload: String) {
  parseProviderError(payload)?.let { throw IOException(it) }
}

fun parseOpenAiDelta(payload: String): String? {
  requireNoProviderError(payload)
  val root = json.parseToJsonElement(payload).jsonObject
  val choices = root["choices"] as? JsonArray ?: return null
  val first = choices.firstOrNull()?.jsonObject ?: return null
  val delta = first["delta"] as? JsonObject ?: return null
  val content = delta["content"] as? JsonPrimitive ?: return null
  return content.contentOrNull?.takeIf { it.isNotEmpty() }
}

/**
 * Assembles streamed OpenAI `choices[0].delta.tool_calls[]` fragments by index
 * and records `finish_reason`. Provider errors still abort via [requireNoProviderError].
 */
class OpenAiToolCallAccumulator {
  private data class Partial(
    var id: String? = null,
    var name: String? = null,
    val arguments: StringBuilder = StringBuilder(),
  )

  private val byIndex = sortedMapOf<Int, Partial>()
  var finishReason: String? = null
    private set

  val hasToolCalls: Boolean
    get() = byIndex.isNotEmpty()

  fun accept(payload: String) {
    requireNoProviderError(payload)
    val root =
      try {
        json.parseToJsonElement(payload).jsonObject
      } catch (_: Exception) {
        return
      }
    val first = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return
    finishReasonOf(first["finish_reason"])?.let { finishReason = it }
    val delta = first["delta"] as? JsonObject
    ingestToolCalls(delta?.get("tool_calls") as? JsonArray)
    val message = first["message"] as? JsonObject
    if (message != null && byIndex.isEmpty()) {
      ingestToolCalls(message["tool_calls"] as? JsonArray)
    }
  }

  fun completedCalls(): List<ToolCall> =
    byIndex.values.mapIndexed { index, partial ->
      ToolCall(
        id = partial.id?.takeIf { it.isNotBlank() } ?: "call_$index",
        name = partial.name.orEmpty(),
        arguments = partial.arguments.toString().ifBlank { "{}" },
      )
    }

  fun malformedReason(): String? {
    if (finishReason == "length" && hasToolCalls) {
      return "Tool-Aufruf wurde abgeschnitten (finish_reason: length)."
    }
    if (finishReason == "tool_calls" && !hasToolCalls) {
      return "Modellantwort kündigte Tool-Aufrufe an, lieferte aber keine gültigen Aufrufe."
    }
    byIndex.values.forEach { partial ->
      if (partial.id.isNullOrBlank() || partial.name.isNullOrBlank()) {
        return "Ungültiger Tool-Aufruf: ID oder Name fehlt."
      }
      val arguments = partial.arguments.toString().ifBlank { "{}" }
      val parsed =
        try {
          json.parseToJsonElement(arguments)
        } catch (_: Exception) {
          return "Ungültiger Tool-Aufruf: Argumente sind kein JSON."
        }
      if (parsed !is JsonObject) {
        return "Ungültiger Tool-Aufruf: Argumente müssen ein JSON-Objekt sein."
      }
    }
    return null
  }

  private fun ingestToolCalls(toolCalls: JsonArray?) {
    toolCalls ?: return
    toolCalls.forEachIndexed { fallbackIndex, element ->
      val obj = element as? JsonObject ?: return@forEachIndexed
      val index = (obj["index"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: fallbackIndex
      val partial = byIndex.getOrPut(index) { Partial() }
      (obj["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { partial.id = it }
      val function = obj["function"] as? JsonObject
      (function?.get("name") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let {
        partial.name = it
      }
      (function?.get("arguments") as? JsonPrimitive)?.contentOrNull?.let { fragment ->
        partial.arguments.append(fragment)
      }
    }
  }

  private fun finishReasonOf(element: kotlinx.serialization.json.JsonElement?): String? {
    if (element == null || element is JsonNull) return null
    return (element as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
  }
}

fun parseGeminiDelta(payload: String): String? {
  requireNoProviderError(payload)
  val root = json.parseToJsonElement(payload).jsonObject
  val candidates = root["candidates"] as? JsonArray ?: return null
  val first = candidates.firstOrNull()?.jsonObject ?: return null
  val content = first["content"] as? JsonObject ?: return null
  val parts = content["parts"] as? JsonArray ?: return null
  val text =
    parts.mapNotNull { part ->
      (part as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull
    }.joinToString("")
  return text.takeIf { it.isNotEmpty() }
}

data class OllamaChunk(
  val text: String,
  val done: Boolean,
  val error: String? = null,
)

fun parseOllamaChunk(line: String): OllamaChunk {
  val root = json.parseToJsonElement(line).jsonObject
  val error = (root["error"] as? JsonPrimitive)?.contentOrNull
  val message = root["message"] as? JsonObject
  val text = (message?.get("content") as? JsonPrimitive)?.contentOrNull.orEmpty()
  val done = (root["done"] as? JsonPrimitive)?.content == "true" ||
    root["done"]?.toString() == "true"
  return OllamaChunk(text = text, done = done, error = error)
}

fun parseOllamaModelNames(body: String): List<String> {
  val root = json.parseToJsonElement(body).jsonObject
  val models = root["models"] as? JsonArray ?: return emptyList()
  return models.mapNotNull { item ->
    val obj = item as? JsonObject ?: return@mapNotNull null
    (obj["name"] as? JsonPrimitive)?.contentOrNull
      ?: (obj["model"] as? JsonPrimitive)?.contentOrNull
  }
}
