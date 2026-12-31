package box.tink.hybrid.backend

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiToolCallAccumulatorTest {
  @Test
  fun assemblesFragmentedToolCallsByIndex() {
    val accumulator = OpenAiToolCallAccumulator()
    accumulator.accept(
      """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"search","arguments":"{\"q\":"}}]}}]}""",
    )
    accumulator.accept(
      """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"tink\"}"}}]},"finish_reason":null}]}""",
    )
    accumulator.accept("""{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""")

    assertEquals("tool_calls", accumulator.finishReason)
    assertNull(accumulator.malformedReason())
    val call = accumulator.completedCalls().single()
    assertEquals("call_1", call.id)
    assertEquals("search", call.name)
    assertEquals("""{"q":"tink"}""", call.arguments)
  }

  @Test
  fun rejectsTruncatedLengthFinish() {
    val accumulator = OpenAiToolCallAccumulator()
    accumulator.accept(
      """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"search","arguments":"{\"q\":"}}]},"finish_reason":"length"}]}""",
    )
    assertTrue(accumulator.malformedReason()!!.contains("length"))
  }

  @Test
  fun rejectsMalformedArguments() {
    val accumulator = OpenAiToolCallAccumulator()
    accumulator.accept(
      """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"search","arguments":"not-json"}}]},"finish_reason":"tool_calls"}]}""",
    )
    assertTrue(accumulator.malformedReason()!!.contains("JSON"))
  }

  @Test
  fun providerErrorStillAborts() {
    val accumulator = OpenAiToolCallAccumulator()
    val error =
      runCatching {
        accumulator.accept("""{"error":{"message":"model overloaded"}}""")
      }.exceptionOrNull()
    assertTrue(error is IOException)
    assertEquals("model overloaded", error?.message)
  }
}
