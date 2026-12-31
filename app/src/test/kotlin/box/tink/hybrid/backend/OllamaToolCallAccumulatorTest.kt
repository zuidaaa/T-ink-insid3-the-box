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
  fun collidingZeroIndexesKeepDistinctCalls() {
    val accumulator = OllamaToolCallAccumulator()
    accumulator.accept(
      """{"message":{"tool_calls":[{"function":{"index":0,"name":"search","arguments":{"q":"a"}}},{"function":{"index":0,"name":"lookup","arguments":{"q":"b"}}}]},"done":true}""",
    )
    assertNull(accumulator.malformedReason())
    val calls = accumulator.completedCalls()
    assertEquals(2, calls.size)
    assertEquals("search", calls[0].name)
    assertEquals("""{"q":"a"}""", calls[0].arguments)
    assertEquals("lookup", calls[1].name)
    assertEquals("""{"q":"b"}""", calls[1].arguments)
    assertEquals("call_0_search", calls[0].id)
    assertEquals("call_1_lookup", calls[1].id)
    accumulator.accept(
      """{"message":{"tool_calls":[{"function":{"index":0,"name":"search","arguments":{"q":"a"}}},{"function":{"index":0,"name":"lookup","arguments":{"q":"b"}}}]},"done":true}""",
    )
    assertEquals(2, accumulator.completedCalls().size)
  }

  @Test
  fun sameNameCallsStayDistinctAcrossChunksWithIncreasingIndexes() {
    val accumulator = OllamaToolCallAccumulator()
    accumulator.accept(
      """{"message":{"tool_calls":[{"function":{"index":0,"name":"search","arguments":{"q":"a"}}}]},"done":false}""",
    )
    accumulator.accept(
      """{"message":{"tool_calls":[{"function":{"index":1,"name":"search","arguments":{"q":"b"}}}]},"done":false}""",
    )
    accumulator.accept("""{"message":{"role":"assistant","content":""},"done":true,"done_reason":"stop"}""")
    assertNull(accumulator.malformedReason())
    val calls = accumulator.completedCalls()
    assertEquals(2, calls.size)
    assertEquals("search", calls[0].name)
    assertEquals("""{"q":"a"}""", calls[0].arguments)
    assertEquals("search", calls[1].name)
    assertEquals("""{"q":"b"}""", calls[1].arguments)
    assertEquals("call_0_search", calls[0].id)
    assertEquals("call_1_search", calls[1].id)
  }

  @Test
  fun sameNameCallsStayDistinctWhenIndexRepeatsAcrossChunks() {
    val accumulator = OllamaToolCallAccumulator()
    accumulator.accept(
      """{"message":{"tool_calls":[{"function":{"index":0,"name":"search","arguments":{"q":"a"}}}]},"done":false}""",
    )
    accumulator.accept(
      """{"message":{"tool_calls":[{"function":{"index":0,"name":"search","arguments":{"q":"b"}}}]},"done":true}""",
    )
    assertNull(accumulator.malformedReason())
    val calls = accumulator.completedCalls()
    assertEquals(2, calls.size)
    assertEquals("""{"q":"a"}""", calls[0].arguments)
    assertEquals("""{"q":"b"}""", calls[1].arguments)
    assertEquals("call_0_search", calls[0].id)
    assertEquals("call_1_search", calls[1].id)
  }

  @Test
  fun sameNameCallsInOneChunkStayDistinct() {
    val accumulator = OllamaToolCallAccumulator()
    accumulator.accept(
      """{"message":{"tool_calls":[{"function":{"index":0,"name":"search","arguments":{"q":"a"}}},{"function":{"index":1,"name":"search","arguments":{"q":"b"}}}]},"done":true}""",
    )
    assertNull(accumulator.malformedReason())
    val calls = accumulator.completedCalls()
    assertEquals(2, calls.size)
    assertEquals("""{"q":"a"}""", calls[0].arguments)
    assertEquals("""{"q":"b"}""", calls[1].arguments)
  }

  @Test
  fun argumentFragmentsStillMergeIntoTheSameCall() {
    val accumulator = OllamaToolCallAccumulator()
    accumulator.accept(
      """{"message":{"tool_calls":[{"function":{"index":0,"name":"search","arguments":"{\"q\":"}}]},"done":false}""",
    )
    accumulator.accept(
      """{"message":{"tool_calls":[{"function":{"index":0,"arguments":"\"box\"}"}}]},"done":true}""",
    )
    assertNull(accumulator.malformedReason())
    val call = accumulator.completedCalls().single()
    assertEquals("search", call.name)
    assertEquals("""{"q":"box"}""", call.arguments)
  }

  @Test
  fun distinctLaterSameNameCallIsNotMergedIntoUnfinishedCall() {
    val accumulator = OllamaToolCallAccumulator()
    accumulator.accept(
      """{"message":{"tool_calls":[{"function":{"index":0,"name":"search"}}]},"done":false}""",
    )
    accumulator.accept(
      """{"message":{"tool_calls":[{"function":{"index":0,"name":"search","arguments":{"q":"b"}}}]},"done":true}""",
    )
    assertNull(accumulator.malformedReason())
    val calls = accumulator.completedCalls()
    assertEquals(2, calls.size)
    assertEquals("search", calls[0].name)
    assertEquals("{}", calls[0].arguments)
    assertEquals("search", calls[1].name)
    assertEquals("""{"q":"b"}""", calls[1].arguments)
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
