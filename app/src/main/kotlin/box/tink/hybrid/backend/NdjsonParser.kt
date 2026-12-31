package box.tink.hybrid.backend

/**
 * Splits a byte/text stream into NDJSON objects. Incomplete trailing fragments
 * stay buffered until a newline or [finish].
 */
class NdjsonParser {
  private val buffer = StringBuilder()

  fun accept(chunk: String): List<String> {
    buffer.append(chunk)
    val out = mutableListOf<String>()
    while (true) {
      val idx = buffer.indexOf("\n")
      if (idx < 0) break
      val line = buffer.substring(0, idx).trim().removeSuffix("\r")
      buffer.delete(0, idx + 1)
      if (line.isNotEmpty()) out += line
    }
    return out
  }

  fun finish(): List<String> {
    val rest = buffer.toString().trim()
    buffer.clear()
    return if (rest.isEmpty()) emptyList() else listOf(rest)
  }
}

fun parseNdjson(text: String): List<String> {
  val parser = NdjsonParser()
  return parser.accept(text) + parser.finish()
}
