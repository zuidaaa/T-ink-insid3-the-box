package box.tink.hybrid.backend

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiToolCallAccumulatorTest {
  @Test
  fun parsesFunctionCallAndThoughtSignature() {
    val accumulator = GeminiToolCallAccumulator()
    val text =
      accumulator.accept(
        """{"candidates":[{"content":{"parts":[{"functionCall":{"name":"search","args":{"q":"box"},"id":"fc_1"},"thoughtSignature":"sig-A"}]},"finishReason":"STOP"}]}""",
      )
    assertNull(text)
    assertNull(accumulator.malformedReason())
    val call = accumulator.completedCalls().single()
    assertEquals("fc_1", call.id)
    assertEquals("search", call.name)
    assertEquals("""{"q":"box"}""", call.arguments)
    assertEquals("sig-A", call.thoughtSignature)
  }

  @Test
  fun keepsLateSignatureFromEmptyTextPart() {
    val accumulator = GeminiToolCallAccumulator()
    accumulator.accept(
      """{"candidates":[{"content":{"parts":[{"text":"Suche"},{"functionCall":{"name":"search","args":{}}}]}}]}""",
    )
    accumulator.accept(
      """{"candidates":[{"content":{"parts":[{"text":"","thoughtSignature":"sig-late"}]},"finishReason":"STOP"}]}""",
    )
    assertEquals("sig-late", accumulator.completedCalls().single().thoughtSignature)
  }

  @Test
  fun lateSignatureStaysOnFirstParallelCall() {
    val accumulator = GeminiToolCallAccumulator()
    accumulator.accept(
      """{"candidates":[{"content":{"parts":[{"functionCall":{"name":"search","args":{"q":"a"}}},{"functionCall":{"name":"lookup","args":{"q":"b"}}}]}}]}""",
    )
    accumulator.accept(
      """{"candidates":[{"content":{"parts":[{"text":"","thoughtSignature":"sig-first"}]},"finishReason":"STOP"}]}""",
    )
    val calls = accumulator.completedCalls()
    assertEquals(2, calls.size)
    assertEquals("sig-first", calls[0].thoughtSignature)
    assertNull(calls[1].thoughtSignature)
  }

  @Test
  fun rejectsTruncatedMaxTokens() {
    val accumulator = GeminiToolCallAccumulator()
    accumulator.accept(
      """{"candidates":[{"content":{"parts":[{"functionCall":{"name":"search","args":{"q":"box"}}}]},"finishReason":"MAX_TOKENS"}]}""",
    )
    assertTrue(accumulator.malformedReason()!!.contains("MAX_TOKENS"))
  }

  @Test
  fun rejectsMalformedArguments() {
    val accumulator = GeminiToolCallAccumulator()
    accumulator.accept(
      """{"candidates":[{"content":{"parts":[{"functionCall":{"name":"search","args":"not-json"}}]},"finishReason":"STOP"}]}""",
    )
    assertTrue(accumulator.malformedReason()!!.contains("JSON") || accumulator.malformedReason()!!.contains("unvollständig"))
  }

  @Test
  fun providerErrorStillAborts() {
    val accumulator = GeminiToolCallAccumulator()
    val error =
      runCatching {
        accumulator.accept("""{"error":{"message":"quota exceeded"}}""")
      }.exceptionOrNull()
    assertTrue(error is IOException)
    assertEquals("quota exceeded", error?.message)
  }
}
