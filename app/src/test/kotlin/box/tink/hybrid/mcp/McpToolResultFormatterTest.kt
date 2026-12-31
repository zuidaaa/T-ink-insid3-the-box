package box.tink.hybrid.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpToolResultFormatterTest {
  private val json = Json { ignoreUnknownKeys = true }

  @Test
  fun keepsTextAndDropsImageWithGermanNotice() {
    val result =
      json.parseToJsonElement(
        """{"content":[{"type":"text","text":"Treffer"},{"type":"image","data":"abc","mimeType":"image/png"}],"isError":false}""",
      ).jsonObject
    val formatted = McpToolResultFormatter.format(result)
    assertTrue(formatted.text.contains("Treffer"))
    assertTrue(formatted.text.contains("nicht unterstützt"))
    assertFalse(formatted.isError)
  }

  @Test
  fun capsResultToEightKilobytes() {
    val huge = "ä".repeat(5000)
    val result =
      buildJsonObject {
        put(
          "content",
          buildJsonArray {
            add(
              buildJsonObject {
                put("type", "text")
                put("text", huge)
              },
            )
          },
        )
        put("isError", true)
      }
    val formatted = McpToolResultFormatter.format(result)
    assertTrue(formatted.isError)
    assertTrue(formatted.text.toByteArray(Charsets.UTF_8).size <= McpToolResultFormatter.MAX_RESULT_BYTES)
  }
}
