package box.tink.hybrid.backend

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteRtToolMappingTest {
  private val json = Json { ignoreUnknownKeys = true }

  @Test
  fun toolDescriptionKeepsNameAndSchema() {
    val definition =
      ToolDefinition(
        name = "lookup",
        description = "Find a record",
        parameters = json.parseToJsonElement("""{"type":"object","properties":{"q":{"type":"string"}}}""").jsonObject,
      )
    val parsed = json.parseToJsonElement(LiteRtToolMapping.toolDescriptionJson(definition)).jsonObject
    assertEquals("lookup", parsed["name"]!!.jsonPrimitive.content)
    assertEquals("Find a record", parsed["description"]!!.jsonPrimitive.content)
    assertEquals("object", parsed["parameters"]!!.jsonObject["type"]!!.jsonPrimitive.content)
  }

  @Test
  fun toolHistoryKeepsAssistantCallsAndToolResults() {
    val messages =
      listOf(
        ChatMessage(ChatRole.SYSTEM, "sys"),
        ChatMessage(ChatRole.USER, "Wetter?"),
        ChatMessage(
          ChatRole.ASSISTANT,
          "",
          toolCalls = listOf(ToolCall("call_0_lookup", "lookup", """{"q":"berlin"}""")),
        ),
        ChatMessage(ChatRole.TOOL, "sonnig", toolCallId = "call_0_lookup", name = "lookup"),
      )
    val turns = LiteRtToolMapping.conversationalTurns(messages)
    assertEquals(listOf(ChatRole.USER, ChatRole.ASSISTANT, ChatRole.TOOL), turns.map { it.role })
    assertEquals("lookup", turns[1].toolCalls.single().name)
    assertEquals("berlin", LiteRtToolMapping.decodeArguments(turns[1].toolCalls.single().arguments)["q"])
    assertEquals("lookup", turns.last().name)
  }

  @Test
  fun liteRtCallsBecomeStableAppCalls() {
    val mapped = LiteRtToolMapping.toAppCalls(listOf("lookup" to mapOf("q" to "berlin")))
    assertEquals("lookup", mapped.single().name)
    assertEquals("""{"q":"berlin"}""", mapped.single().arguments)
    assertTrue(mapped.single().id.endsWith("_0_lookup"))
  }

  @Test
  fun laterRoundsDoNotReuseEarlierToolIds() {
    val first = LiteRtToolMapping.toAppCalls(listOf("lookup" to mapOf("q" to "berlin")))
    val second = LiteRtToolMapping.toAppCalls(listOf("lookup" to mapOf("q" to "hamburg")))
    assertNotEquals(first.single().id, second.single().id)
  }
}
