package box.tink.hybrid.backend

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OllamaToolCallAccumulatorTest {
  @Test
  fun parsesObjectArgumentsAndExplicitId() {
    val accumulator = OllamaToolCallAccumulator()
    accumulator.accept(
      """{"message":{"role":"assistant","content":"","tool_calls":[{"id":"call_abc","function":{"name":"search","arguments":{"q":"box"}}}]},"done":false}""",
    )
    accumulator.accept("""{"message":{"role":"assistant","content":""},"done":true,"done_reason":"stop"}""")
    assertNull(accumulator.malformedReason())
    val call = accumulator.completedCalls().single()
    assertEquals("call_abc", call.id)
    assertEquals("search", call.name)
    assertEquals("""{"q":"box"}""", call.arguments)
  }

  @Test
  fun generatesDeterministicIdWhenOmitted() {
    val accumulator = OllamaToolCallAccumulator()
    accumulator.accept(
      """{"message":{"tool_calls":[{"function":{"name":"search","arguments":{"q":"box"}}}]},"done":true}""",
    )
    assertEquals("call_0_search", accumulator.completedCalls().single().id)
  }

  @Test
  fun rejectsTruncatedStreamWithoutDone() {
    val accumulator = OllamaToolCallAccumulator()
    accumulator.accept(
      """{"message":{"tool_calls":[{"function":{"name":"search","arguments":{"q":"box"}}}]},"done":false}""",
    )
    assertTrue(accumulator.malformedReason()!!.contains("abgeschnitten"))
  }

  @Test
  fun rejectsLengthFinish() {
    val accumulator = OllamaToolCallAccumulator()
    accumulator.accept(
      """{"message":{"tool_calls":[{"id":"call_1","function":{"name":"search","arguments":{}}}]},"done":true,"done_reason":"length"}""",
    )
    assertTrue(accumulator.malformedReason()!!.contains("length"))
  }

  @Test
  fun providerErrorStillAborts() {
    val accumulator = OllamaToolCallAccumulator()
    val error =
      runCatching {
        accumulator.accept("""{"error":"model overloaded"}""")
      }.exceptionOrNull()
    assertTrue(error is IOException)
    assertEquals("model overloaded", error?.message)
  }
}
