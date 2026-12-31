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
