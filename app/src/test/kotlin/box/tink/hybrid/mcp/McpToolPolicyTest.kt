package box.tink.hybrid.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpToolPolicyTest {
  @Test
  fun onlyReadOnlyNonDestructiveToolsAreEligible() {
    assertTrue(McpToolPolicy.isReadOnlyEligible(tool("search", readOnly = true, destructive = false)))
    assertTrue(McpToolPolicy.isReadOnlyEligible(tool("search", readOnly = true, destructive = null)))
    assertFalse(McpToolPolicy.isReadOnlyEligible(tool("write", readOnly = false, destructive = false)))
    assertFalse(McpToolPolicy.isReadOnlyEligible(tool("delete", readOnly = true, destructive = true)))
    assertFalse(McpToolPolicy.isReadOnlyEligible(tool("plain", readOnly = null, destructive = null)))
  }

  @Test
  fun fingerprintChangesDisablePreviouslyApprovedTools() {
    val original = tool("search", readOnly = true, destructive = false, description = "Find")
    val approved = listOf(ApprovedMcpTool("search", McpToolPolicy.fingerprint(original)))
    val unchanged = McpToolPolicy.reconcile(listOf(original), approved).first.single()
    assertTrue(unchanged.approved)
    assertFalse(unchanged.invalidated)

    val changed = original.copy(description = "Find differently")
    val (views, kept) = McpToolPolicy.reconcile(listOf(changed), approved)
    assertFalse(views.single().approved)
    assertTrue(views.single().invalidated)
    assertTrue(kept.isEmpty())
  }

  @Test
  fun schemaAndAnnotationChangesInvalidateFingerprint() {
    val original = tool("search", readOnly = true, destructive = false)
    val fingerprint = McpToolPolicy.fingerprint(original)
    val schemaChanged =
      original.copy(
        inputSchema =
          buildJsonObject {
            put("type", "object")
            put("required", "q")
          },
      )
    val annotationChanged =
      original.copy(
        annotations =
          original.annotations.copy(
            raw = buildJsonObject { put("readOnlyHint", true) },
          ),
      )
    assertTrue(fingerprint != McpToolPolicy.fingerprint(schemaChanged))
    assertTrue(fingerprint != McpToolPolicy.fingerprint(annotationChanged))
  }

  @Test
  fun callIsBlockedUnlessAllowlistedAndUnchanged() {
    val tool = tool("search", readOnly = true, destructive = false)
    val approved = listOf(ApprovedMcpTool("search", McpToolPolicy.fingerprint(tool)))
    assertTrue(McpToolPolicy.isCallAllowed("search", tool, approved))
    assertFalse(McpToolPolicy.isCallAllowed("search", tool, emptyList()))
    assertFalse(
      McpToolPolicy.isCallAllowed(
        "search",
        tool.copy(description = "changed"),
        approved,
      ),
    )
  }

  private fun tool(
    name: String,
    readOnly: Boolean?,
    destructive: Boolean?,
    description: String = "desc",
  ): McpTool {
    val raw =
      buildJsonObject {
        if (readOnly != null) put("readOnlyHint", readOnly)
        if (destructive != null) put("destructiveHint", destructive)
      }
    return McpTool(
      name = name,
      description = description,
      inputSchema = JsonObject(mapOf("type" to JsonPrimitive("object"))),
      annotations =
        McpToolAnnotations(
          readOnlyHint = readOnly,
          destructiveHint = destructive,
          raw = raw,
        ),
    )
  }
}
