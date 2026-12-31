package box.tink.hybrid.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

data class FormattedMcpToolResult(
  val text: String,
  val isError: Boolean,
)

object McpToolResultFormatter {
  const val MAX_RESULT_BYTES = 8 * 1024
  const val UNSUPPORTED_MEDIA =
    "Bild- oder Audioinhalte werden nicht unterstützt und wurden verworfen."
  const val TRUNCATED_NOTICE = "Tool-Ergebnis wurde auf 8 KB gekürzt."

  fun format(result: JsonObject, maxBytes: Int = MAX_RESULT_BYTES): FormattedMcpToolResult {
    val isError = result["isError"]?.jsonPrimitive?.booleanOrNull == true
    val content = result["content"] as? JsonArray
    val parts = mutableListOf<String>()
    var droppedMedia = false
    if (content != null) {
      content.forEach { element ->
        val obj = element as? JsonObject ?: return@forEach
        when (obj["type"]?.jsonPrimitive?.contentOrNull) {
          "text" -> {
            val text = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (text.isNotEmpty()) parts += text
          }
          "image", "audio" -> droppedMedia = true
          else -> {
            val text = obj["text"]?.jsonPrimitive?.contentOrNull
            if (!text.isNullOrBlank()) {
              parts += text
            } else {
              droppedMedia = true
            }
          }
        }
      }
    } else {
      val fallback =
        (result["text"] as? JsonPrimitive)?.contentOrNull
          ?: result.toString()
      if (fallback.isNotBlank()) parts += fallback
    }
    if (droppedMedia) parts += UNSUPPORTED_MEDIA
    val joined = parts.joinToString("\n").ifBlank { if (isError) "Tool-Fehler ohne Text." else "" }
    return FormattedMcpToolResult(text = capUtf8(joined, maxBytes), isError = isError)
  }

  fun capUtf8(text: String, maxBytes: Int = MAX_RESULT_BYTES): String {
    val bytes = text.toByteArray(Charsets.UTF_8)
    if (bytes.size <= maxBytes) return text
    var end = maxBytes
    while (end > 0 && bytes[end - 1].toInt() and 0xC0 == 0x80) {
      end -= 1
    }
    var truncated = bytes.copyOf(end).toString(Charsets.UTF_8)
    val notice = "\n$TRUNCATED_NOTICE"
    val withNotice = truncated + notice
    if (withNotice.toByteArray(Charsets.UTF_8).size <= maxBytes) return withNotice
    while (truncated.isNotEmpty() && truncated.toByteArray(Charsets.UTF_8).size > maxBytes) {
      truncated = truncated.dropLast(1)
    }
    return truncated
  }
}
