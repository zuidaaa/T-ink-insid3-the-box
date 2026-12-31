package box.tink.hybrid.backend

/**
 * Incremental Server-Sent Events parser. Emits the payload of each `data:` field.
 * Stops at the OpenAI sentinel `[DONE]`.
 */
class SseParser {
  private val dataLines = mutableListOf<String>()
  var completed: Boolean = false
    private set

  fun accept(line: String): List<String> {
    if (completed) return emptyList()
    if (line.isEmpty()) {
      return flush()
    }
    if (line.startsWith(":")) return emptyList()
    if (line.startsWith("data:")) {
      val value = line.removePrefix("data:").let { if (it.startsWith(" ")) it.drop(1) else it }
      dataLines += value
    }
    return emptyList()
  }

  fun finish(): List<String> = if (completed) emptyList() else flush()

  private fun flush(): List<String> {
    if (dataLines.isEmpty()) return emptyList()
    val payload = dataLines.joinToString("\n")
    dataLines.clear()
    if (payload == "[DONE]") {
      completed = true
      return emptyList()
    }
    return listOf(payload)
  }
}

fun parseSse(text: String): List<String> {
  val parser = SseParser()
  val out = mutableListOf<String>()
  text.split('\n').forEach { raw ->
    val line = raw.removeSuffix("\r")
    out += parser.accept(line)
  }
  out += parser.finish()
  return out
}
