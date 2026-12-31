package box.tink.hybrid.ui

enum class ChatTurnMode {
  PLAIN,
  TOOLS,
  SEQUENTIAL,
}

/**
 * Sequential refine and MCP tools stay mutually exclusive for a turn.
 * Sequential wins when both are on, so no tool call runs without the existing
 * live pairing and per-call authorization path.
 */
object ChatTurnPlanner {
  const val MCP_PAUSED_NOTICE =
    "3-Schritte-Modus: MCP-Tools werden in diesem Durchlauf nicht verwendet."

  fun mode(
    sequentialEnabled: Boolean,
    mcpToolsEnabled: Boolean,
    backendSupportsTools: Boolean,
  ): ChatTurnMode {
    if (sequentialEnabled) return ChatTurnMode.SEQUENTIAL
    if (mcpToolsEnabled && backendSupportsTools) return ChatTurnMode.TOOLS
    return ChatTurnMode.PLAIN
  }

  fun mcpPausedNotice(
    sequentialEnabled: Boolean,
    mcpToolsEnabled: Boolean,
    backendSupportsTools: Boolean,
  ): String? =
    if (sequentialEnabled && mcpToolsEnabled && backendSupportsTools) MCP_PAUSED_NOTICE else null
}
