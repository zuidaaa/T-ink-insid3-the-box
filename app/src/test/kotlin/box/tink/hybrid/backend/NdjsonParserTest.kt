package box.tink.hybrid.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NdjsonParserTest {
  @Test
  fun parsesCompleteAndSplitLines() {
    val parser = NdjsonParser()
    val first = parser.accept("{\"message\":{\"content\":\"Hal")
    assertTrue(first.isEmpty())
    val second =
      parser.accept(
        "lo\"},\"done\":false}\n{\"message\":{\"content\":\"\"},\"done\":true}\n",
      )
    assertEquals(2, second.size)
    val chunk1 = parseOllamaChunk(second[0])
    val chunk2 = parseOllamaChunk(second[1])
    assertEquals("Hallo", chunk1.text)
    assertEquals(false, chunk1.done)
    assertEquals(true, chunk2.done)
  }

  @Test
  fun parseNdjsonHelper() {
    val lines =
      parseNdjson(
        "{\"message\":{\"role\":\"assistant\",\"content\":\"A\"},\"done\":false}\n" +
          "{\"message\":{\"role\":\"assistant\",\"content\":\"B\"},\"done\":true}\n",
      )
    assertEquals(listOf("A", "B"), lines.map { parseOllamaChunk(it).text })
  }

  @Test
  fun readsModelNamesFromTags() {
    val body =
      """{"models":[{"name":"llama3:latest"},{"name":"gemma:2b"}]}"""
    assertEquals(listOf("llama3:latest", "gemma:2b"), parseOllamaModelNames(body))
  }
}
