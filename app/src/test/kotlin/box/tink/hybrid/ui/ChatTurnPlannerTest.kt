package box.tink.hybrid.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatTurnPlannerTest {
  @Test
  fun defaultChatStaysPlain() {
    assertEquals(
      ChatTurnMode.PLAIN,
      ChatTurnPlanner.mode(
        sequentialEnabled = false,
        mcpToolsEnabled = false,
        backendSupportsTools = true,
      ),
    )
  }

  @Test
  fun toolsRunOnlyWhenSequentialIsOff() {
    assertEquals(
      ChatTurnMode.TOOLS,
      ChatTurnPlanner.mode(
        sequentialEnabled = false,
        mcpToolsEnabled = true,
        backendSupportsTools = true,
      ),
    )
  }

  @Test
  fun sequentialWinsAndPausesMcpTools() {
    assertEquals(
      ChatTurnMode.SEQUENTIAL,
      ChatTurnPlanner.mode(
        sequentialEnabled = true,
        mcpToolsEnabled = true,
        backendSupportsTools = true,
      ),
    )
    assertEquals(
      ChatTurnPlanner.MCP_PAUSED_NOTICE,
      ChatTurnPlanner.mcpPausedNotice(
        sequentialEnabled = true,
        mcpToolsEnabled = true,
        backendSupportsTools = true,
      ),
    )
    assertNull(
      ChatTurnPlanner.mcpPausedNotice(
        sequentialEnabled = true,
        mcpToolsEnabled = true,
        backendSupportsTools = false,
      ),
    )
  }
}
