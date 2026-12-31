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
      val obj = part as? JsonObject ?: return@mapNotNull null
      if (isGeminiThoughtPart(obj)) return@mapNotNull null
      (obj["text"] as? JsonPrimitive)?.contentOrNull
    }.joinToString("")
  return text.takeIf { it.isNotEmpty() }
}

/**
 * Assembles streamed Gemini `candidates[0].content.parts[]` for text,
 * `functionCall`, thought parts, and `thoughtSignature` values.
 */
class GeminiToolCallAccumulator {
  private data class PartialCall(
    var id: String? = null,
    var name: String? = null,
    var arguments: String = "{}",
    var thoughtSignature: String? = null,
    var argsComplete: Boolean = false,
  )

  private val calls = mutableListOf<PartialCall>()
  private val thoughtParts = mutableListOf<ModelThoughtPart>()
  var finishReason: String? = null
    private set
  var textThoughtSignature: String? = null
    private set

  val hasToolCalls: Boolean
    get() = calls.isNotEmpty()

  val collectedThoughtParts: List<ModelThoughtPart>
    get() = thoughtParts.toList()

  fun accept(payload: String): String? {
    requireNoProviderError(payload)
    val root =
      try {
        json.parseToJsonElement(payload).jsonObject
      } catch (_: Exception) {
        return null
      }
    val first = (root["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
    finishReasonOf(first["finishReason"] ?: first["finish_reason"])?.let { finishReason = it }
    val parts = (first["content"] as? JsonObject)?.get("parts") as? JsonArray ?: return null
    val text = StringBuilder()
    parts.forEach { element ->
      val part = element as? JsonObject ?: return@forEach
      val signature = thoughtSignatureOf(part)
      if (isGeminiThoughtPart(part)) {
        val thoughtText = (part["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        thoughtParts += ModelThoughtPart(thoughtText, signature)
        return@forEach
      }
      val functionCall = part["functionCall"] as? JsonObject ?: part["function_call"] as? JsonObject
      if (functionCall != null) {
        ingestFunctionCall(functionCall, signature)
        return@forEach
      }
      val piece = (part["text"] as? JsonPrimitive)?.contentOrNull
      if (!piece.isNullOrEmpty()) text.append(piece)
      if (!signature.isNullOrBlank()) {
        textThoughtSignature = signature
        // Parallel Gemini calls carry the signature on the first functionCall.
        // A late empty text part must not be copied onto a later unsigned call.
        if (piece.isNullOrEmpty() && calls.isNotEmpty() && calls.first().thoughtSignature.isNullOrBlank()) {
          calls.first().thoughtSignature = signature
        }
      }
    }
    return text.toString().takeIf { it.isNotEmpty() }
  }

  fun completedCalls(): List<ToolCall> =
    calls.mapIndexed { index, partial ->
      ToolCall(
        id = partial.id?.takeIf { it.isNotBlank() } ?: "call_$index",
        name = partial.name.orEmpty(),
        arguments = partial.arguments.ifBlank { "{}" },
        thoughtSignature = partial.thoughtSignature,
      )
    }

  fun malformedReason(): String? {
    val reason = finishReason?.uppercase()
    if ((reason == "MAX_TOKENS" || reason == "LENGTH") && hasToolCalls) {
      return "Tool-Aufruf wurde abgeschnitten (finish_reason: ${finishReason})."
    }
    calls.forEach { partial ->
      if (partial.name.isNullOrBlank()) {
        return "Ungültiger Tool-Aufruf: Name fehlt."
      }
      if (!partial.argsComplete) {
        return "Ungültiger Tool-Aufruf: Argumente sind unvollständig."
      }
      val parsed =
        try {
          json.parseToJsonElement(partial.arguments.ifBlank { "{}" })
        } catch (_: Exception) {
          return "Ungültiger Tool-Aufruf: Argumente sind kein JSON."
        }
      if (parsed !is JsonObject) {
        return "Ungültiger Tool-Aufruf: Argumente müssen ein JSON-Objekt sein."
      }
    }
    return null
  }

  private fun ingestFunctionCall(functionCall: JsonObject, signature: String?) {
    val id = (functionCall["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    val name = (functionCall["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    val existing =
      calls.lastOrNull()?.takeIf { partial ->
        val sameId = !id.isNullOrBlank() && partial.id == id
        val open = partial.name.isNullOrBlank() || !partial.argsComplete
        sameId || (id.isNullOrBlank() && open && (name == null || partial.name == null || partial.name == name))
      }
    val partial = existing ?: PartialCall().also { calls += it }
    if (!id.isNullOrBlank()) partial.id = id
    if (!name.isNullOrBlank()) partial.name = name
    if (!signature.isNullOrBlank()) partial.thoughtSignature = signature
    val argsElement = functionCall["args"] ?: functionCall["arguments"]
    if (argsElement != null && argsElement !is JsonNull) {
      when (argsElement) {
        is JsonObject -> {
          partial.arguments = argsElement.toString()
          partial.argsComplete = true
        }
        is JsonPrimitive -> {
          val raw = argsElement.contentOrNull.orEmpty()
          partial.arguments = raw.ifBlank { "{}" }
          partial.argsComplete =
            try {
              json.parseToJsonElement(partial.arguments) is JsonObject
            } catch (_: Exception) {
              false
            }
        }
        else -> {
          partial.arguments = argsElement.toString()
          partial.argsComplete = false
        }
      }
    } else if (existing == null) {
      partial.arguments = "{}"
      partial.argsComplete = true
    }
  }

  private fun finishReasonOf(element: kotlinx.serialization.json.JsonElement?): String? {
    if (element == null || element is JsonNull) return null
    return (element as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
  }
}

internal fun thoughtSignatureOf(part: JsonObject): String? =
  (part["thoughtSignature"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    ?: (part["thought_signature"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

internal fun isGeminiThoughtPart(part: JsonObject): Boolean {
  val thought = part["thought"]
  return thought?.toString() == "true" || (thought as? JsonPrimitive)?.content == "true"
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

/**
 * Assembles Ollama NDJSON `message.tool_calls[]`. Missing call IDs are filled
 * with deterministic `call_<index>_<name>` values after the stream ends.
 */
class OllamaToolCallAccumulator {
  private class Partial(
    var id: String? = null,
    var name: String? = null,
    var arguments: String = "",
    var argsComplete: Boolean = false,
    var index: Int? = null,
  )

  private val calls = mutableListOf<Partial>()
  var finishReason: String? = null
    private set
  var sawDone: Boolean = false
    private set

  val hasToolCalls: Boolean
    get() = calls.isNotEmpty()

  fun accept(line: String): String {
    val root =
      try {
        json.parseToJsonElement(line).jsonObject
      } catch (_: Exception) {
        return ""
      }
    val error = (root["error"] as? JsonPrimitive)?.contentOrNull
    if (!error.isNullOrBlank()) {
      throw IOException(error)
    }
    val done = (root["done"] as? JsonPrimitive)?.content == "true" || root["done"]?.toString() == "true"
    if (done) sawDone = true
    finishReasonOf(root["done_reason"] ?: root["doneReason"])?.let { finishReason = it }
    val message = root["message"] as? JsonObject
    ingestToolCalls(message?.get("tool_calls") as? JsonArray ?: message?.get("toolCalls") as? JsonArray)
    return (message?.get("content") as? JsonPrimitive)?.contentOrNull.orEmpty()
  }

  fun completedCalls(): List<ToolCall> =
    calls.mapIndexed { index, partial ->
      val name = partial.name.orEmpty()
      ToolCall(
        id = partial.id?.takeIf { it.isNotBlank() } ?: deterministicOllamaCallId(index, name),
        name = name,
        arguments = partial.arguments.ifBlank { "{}" },
      )
    }

  fun malformedReason(): String? {
    if (!sawDone && hasToolCalls) {
      return "Tool-Aufruf wurde abgeschnitten: Stream endete ohne Abschluss."
    }
    val reason = finishReason?.lowercase()
    if ((reason == "length" || reason == "max_tokens") && hasToolCalls) {
      return "Tool-Aufruf wurde abgeschnitten (finish_reason: ${finishReason})."
    }
    calls.forEach { partial ->
      if (partial.name.isNullOrBlank()) {
        return "Ungültiger Tool-Aufruf: Name fehlt."
      }
      val arguments = partial.arguments.ifBlank { "{}" }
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
    val claimed = mutableSetOf<Partial>()
    toolCalls.forEachIndexed { fallbackIndex, element ->
      val obj = element as? JsonObject ?: return@forEachIndexed
      val function = obj["function"] as? JsonObject ?: obj
      val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
      val name = (function["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
      val index =
        (obj["index"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
          ?: (function["index"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
          ?: fallbackIndex
      val argsElement = function["arguments"] ?: obj["arguments"]
      val incomingCompleteArgs = completeArgumentsOrNull(argsElement)
      val incomingHasArgumentPayload = argsElement != null && argsElement !is JsonNull
      val partial = resolvePartial(id, name, index, incomingCompleteArgs, incomingHasArgumentPayload, claimed)
      claimed += partial
      if (!id.isNullOrBlank()) partial.id = id
      if (!name.isNullOrBlank()) partial.name = name
      if (partial.index == null) partial.index = index
      if (argsElement != null && argsElement !is JsonNull) {
        when (argsElement) {
          is JsonObject -> {
            partial.arguments = argsElement.toString()
            partial.argsComplete = true
          }
          is JsonPrimitive -> {
            val fragment = argsElement.contentOrNull.orEmpty()
            if (partial.argsComplete && partial.arguments.isNotBlank() && fragment.startsWith("{")) {
              partial.arguments = fragment
            } else {
              partial.arguments += fragment
            }
            partial.argsComplete =
              try {
                json.parseToJsonElement(partial.arguments.ifBlank { "{}" }) is JsonObject
              } catch (_: Exception) {
                false
              }
          }
          else -> partial.arguments = argsElement.toString()
        }
      } else if (partial.arguments.isBlank()) {
        // Leave arguments incomplete until a later chunk supplies them.
        partial.argsComplete = false
      }
    }
  }

  private fun resolvePartial(
    id: String?,
    name: String?,
    index: Int,
    incomingCompleteArgs: String?,
    incomingHasArgumentPayload: Boolean,
    claimed: Set<Partial>,
  ): Partial {
    if (!id.isNullOrBlank()) {
      calls.find { it.id == id && it !in claimed }?.let { return it }
    }
    calls
      .find { existing ->
        existing !in claimed &&
          existing.index == index &&
          sameOllamaCall(existing, id, name) &&
          canMergeOllamaCall(existing, name, incomingCompleteArgs, incomingHasArgumentPayload)
      }
      ?.let { return it }
    if (!incomingCompleteArgs.isNullOrBlank()) {
      calls
        .find { existing ->
          existing !in claimed &&
            existing.argsComplete &&
            existing.index == index &&
            sameOllamaCall(existing, id, name) &&
            existing.arguments.ifBlank { "{}" } == incomingCompleteArgs
        }
        ?.let { return it }
    }
    return Partial(index = index).also { calls += it }
  }

  private fun canMergeOllamaCall(
    existing: Partial,
    incomingName: String?,
    incomingCompleteArgs: String?,
    incomingHasArgumentPayload: Boolean,
  ): Boolean {
    if (!existing.argsComplete) {
      val waitingForFirstArguments = existing.arguments.isBlank()
      val incomingIsCompleteNewCall =
        !incomingName.isNullOrBlank() && incomingHasArgumentPayload && !incomingCompleteArgs.isNullOrBlank()
      // A later complete same-name call is a new invocation, not arguments for a
      // name-only placeholder. Continuations still merge when they only add fragments.
      if (waitingForFirstArguments && incomingIsCompleteNewCall) {
        return false
      }
      return true
    }
    if (incomingCompleteArgs.isNullOrBlank()) return true
    return existing.arguments.ifBlank { "{}" } == incomingCompleteArgs
  }

  private fun completeArgumentsOrNull(argsElement: kotlinx.serialization.json.JsonElement?): String? {
    if (argsElement == null || argsElement is JsonNull) return null
    return when (argsElement) {
      is JsonObject -> argsElement.toString()
      is JsonPrimitive -> {
        val raw = argsElement.contentOrNull.orEmpty()
        if (raw.isBlank()) {
          null
        } else {
          try {
            if (json.parseToJsonElement(raw) is JsonObject) raw else null
          } catch (_: Exception) {
            null
          }
        }
      }
      else -> argsElement.toString()
    }
  }

  private fun sameOllamaCall(existing: Partial, id: String?, name: String?): Boolean {
    val sameId = id.isNullOrBlank() || existing.id.isNullOrBlank() || existing.id == id
    val sameName = name.isNullOrBlank() || existing.name.isNullOrBlank() || existing.name == name
    return sameId && sameName
  }

  private fun finishReasonOf(element: kotlinx.serialization.json.JsonElement?): String? {
    if (element == null || element is JsonNull) return null
    return (element as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
  }
}

internal fun deterministicOllamaCallId(index: Int, name: String): String {
  val safe = name.ifBlank { "tool" }.replace(Regex("[^A-Za-z0-9_-]"), "_")
  return "call_${index}_$safe"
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
