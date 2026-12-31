package box.tink.hybrid.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpSecretExposureTest {
  private val json = Json { ignoreUnknownKeys = true }

  @Test
  fun secretsForTurnUnionsSnapshotAndLiveValues() {
    val snapshot =
      McpSettings(
        servers = listOf(McpServerConfig(id = "srv", bearerToken = "old-token", headers = mapOf("X-Api-Key" to "old-header"))),
      )
    val live =
      McpSettings(
        servers = listOf(McpServerConfig(id = "srv", bearerToken = "new-token", headers = mapOf("X-Api-Key" to "new-header"))),
      )
    val secrets = McpSecretExposure.secretsForTurn(snapshot, live)
    assertTrue(secrets.containsAll(listOf("old-token", "old-header", "new-token", "new-header")))
  }

  @Test
  fun redactThenCapRemovesSecretThatWouldCrossTheLimit() {
    val secret = "super-secret-token"
    val text = "x".repeat(McpToolResultFormatter.MAX_RESULT_BYTES - 6) + secret
    val capped = McpSecretExposure.redactThenCap(text, listOf(secret))
    assertFalse(capped.contains(secret))
    assertFalse(capped.contains(secret.take(6)))
    assertTrue(capped.toByteArray(Charsets.UTF_8).size <= McpToolResultFormatter.MAX_RESULT_BYTES)
  }

  @Test
  fun redactSecretsLongestFirstWhenOneSecretIsPrefixOfAnother() {
    val redacted =
      McpSecretExposure.redactThenCap(
        "leak tok and tok-secret-long",
        listOf("tok", "tok-secret-long"),
      )
    assertFalse(redacted.contains("tok-secret-long"))
    assertFalse(redacted.contains("-secret-long"))
    assertTrue(redacted.contains("***"))
  }

  @Test
  fun redactJsonKeepsCollidingRedactedKeysDistinct() {
    val schema =
      json.parseToJsonElement(
        """{"short-secret":{"type":"string"},"short-secret-extra":{"type":"number"}}""",
      ).jsonObject
    val redacted = McpSecretExposure.redactJson(schema, listOf("short-secret", "short-secret-extra")).jsonObject
    assertEquals(2, redacted.size)
    assertFalse(redacted.toString().contains("short-secret"))
  }

  @Test
  fun requiredListFollowsUniquifiedRedactedPropertyKeys() {
    val schema =
      json.parseToJsonElement(
        """{"type":"object","properties":{"short-secret":{"type":"string"},"short-secret-extra":{"type":"number"}},"required":["short-secret","short-secret-extra"]}""",
      ).jsonObject
    val redacted = McpSecretExposure.redactJson(schema, listOf("short-secret", "short-secret-extra")).jsonObject
    val propertyKeys = redacted["properties"]!!.jsonObject.keys
    val required = redacted["required"]!!.jsonArray.map { it.jsonPrimitive.content }
    assertEquals(propertyKeys.toList(), required)
    assertEquals(2, required.toSet().size)
    assertFalse(required.any { it.contains("short-secret") })
  }

  @Test
  fun dependentRequiredKeysStayDistinctWhenPropertiesAreMissing() {
    val schema =
      json.parseToJsonElement(
        """{"type":"object","dependentRequired":{"short-secret":["q"],"short-secret-extra":["r"]}}""",
      ).jsonObject
    val redacted = McpSecretExposure.redactJson(schema, listOf("short-secret", "short-secret-extra")).jsonObject
    val dependent = redacted["dependentRequired"]!!.jsonObject
    assertEquals(2, dependent.size)
    assertFalse(dependent.toString().contains("short-secret"))
  }

  @Test
  fun redactToolDefinitionScrubsNameDescriptionAndSchema() {
    val schema =
      json.parseToJsonElement(
        """{"type":"object","properties":{"q":{"description":"token super-secret-token"}}}""",
      ).jsonObject
    val redacted =
      McpSecretExposure.redactToolDefinition(
        box.tink.hybrid.backend.ToolDefinition(
          name = "search",
          description = "Find super-secret-token",
          parameters = schema,
        ),
        listOf("super-secret-token"),
      )
    assertEquals("Find ***", redacted.description)
    assertFalse(redacted.parameters.toString().contains("super-secret-token"))
    assertEquals(
      "***",
      redacted.parameters["properties"]!!.jsonObject["q"]!!.jsonObject["description"]!!.jsonPrimitive.content
        .substringAfter("token "),
    )
  }
}
