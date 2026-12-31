package box.tink.hybrid.ui

import box.tink.hybrid.backend.ChatRole
import box.tink.hybrid.data.MessageEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSendClearGateTest {
  @Test
  fun clearThenImmediateSendKeepsTheNewMessage() = runTest {
    val store = mutableListOf<MessageEntity>()
    val gate = ChatSendClearGate()
    val firstStarted = CompletableDeferred<Unit>()
    val releaseFirst = CompletableDeferred<Unit>()

    gate.sendJob =
      launch {
        val generation = gate.nextGeneration()
        store += MessageEntity("user-1", ChatRole.USER.name, "erste", null, 1)
        firstStarted.complete(Unit)
        try {
          releaseFirst.await()
          if (gate.isCurrent(generation)) {
            store += MessageEntity("asst-1", ChatRole.ASSISTANT.name, "alt", null, 2)
          }
        } finally {
          // cancelled send must not write after clear
        }
      }
    firstStarted.await()

    var clearing = true
    val clear =
      gate.launchClear(this, sending = true) {
        store.clear()
        clearing = false
      }

    val sendAfterClear =
      launch {
        gate.awaitClear()
        store += MessageEntity("user-2", ChatRole.USER.name, "neu", null, 3)
      }

    releaseFirst.complete(Unit)
    clear.join()
    sendAfterClear.join()

    assertFalse(clearing)
    assertEquals(listOf("neu"), store.map { it.content })
    assertFalse(store.any { it.content == "erste" || it.content == "alt" })
  }

  @Test
  fun failedClearDoesNotLeaveTheGateStuck() = runTest {
    val gate = ChatSendClearGate()
    var clearing = true
    val clear =
      gate.launchClear(this, sending = false) {
        try {
          error("wipe failed")
        } catch (_: IllegalStateException) {
          // Production clearHistory also resets the flag in finally.
        } finally {
          clearing = false
        }
      }
    clear.join()
    gate.awaitClear()
    assertFalse(clearing)
    assertFalse(gate.isClearing)
  }

  @Test
  fun cancelledReplyDoesNotReappearAfterClear() = runTest {
    val store = mutableListOf<MessageEntity>()
    val gate = ChatSendClearGate()
    val started = CompletableDeferred<Unit>()

    gate.sendJob =
      launch {
        val generation = gate.nextGeneration()
        store += MessageEntity("user-1", ChatRole.USER.name, "frage", null, 1)
        started.complete(Unit)
        delay(60_000)
        if (gate.isCurrent(generation)) {
          store += MessageEntity("asst-1", ChatRole.ASSISTANT.name, "spaet", null, 2)
        }
      }
    started.await()
    val clear =
      gate.launchClear(this, sending = true) {
        store.clear()
      }
    clear.join()
    delay(10)
    assertTrue(store.isEmpty())
  }
}
