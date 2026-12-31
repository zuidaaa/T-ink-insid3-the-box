package box.tink.hybrid.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SseParserTest {
  @Test
  fun parsesDataLinesAndStopsAtDone() {
    val raw =
      """
      data: {"choices":[{"delta":{"content":"Hallo"}}]}

      data: {"choices":[{"delta":{"content":" Welt"}}]}

      data: [DONE]

      data: {"choices":[{"delta":{"content":"ignored"}}]}

      """.trimIndent()

    val payloads = parseSse(raw)
    assertEquals(2, payloads.size)
    assertEquals("Hallo", parseOpenAiDelta(payloads[0]))
    assertEquals(" Welt", parseOpenAiDelta(payloads[1]))
  }

  @Test
  fun joinsMultiLineData() {
    val parser = SseParser()
    parser.accept("data: {\"a\":")
    parser.accept("data: 1}")
    val flushed = parser.accept("")
    assertEquals(listOf("{\"a\":\n1}"), flushed)
  }

  @Test
  fun geminiSseExtractsText() {
    val payload =
      """{"candidates":[{"content":{"parts":[{"text":"Hi"}]}}]}"""
    assertEquals("Hi", parseGeminiDelta(payload))
    assertTrue(parseSse("data: $payload\n\n").isNotEmpty())
  }
}
