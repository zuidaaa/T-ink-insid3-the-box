package box.tink.hybrid.ui

import box.tink.hybrid.backend.BackendId
import box.tink.hybrid.backend.BackendRouter
import box.tink.hybrid.backend.ChatEvent
import box.tink.hybrid.backend.ChatMessage
import box.tink.hybrid.backend.LlmBackend
import box.tink.hybrid.backend.NativeGenerationGuard
import box.tink.hybrid.data.MessageEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SequentialCancelRaceTest {
  @Test
  fun delayedSequentialCancelDoesNotStopNewerOnDeviceGeneration() = runTest {
    val backend = ScopedOnDeviceBackend()
    val store = InMemoryStore()
    var generation = 0
    var ownerTurn = 0
    val controller =
      ChatTurnController(store) { turn ->
        if (ownerTurn == turn) {
          backend.cancelOwned(backend.currentGenerationId())
        }
      }

    val firstStarted = CompletableDeferred<Unit>()
    backend.onStarted = { firstStarted.complete(Unit) }
    val firstGeneration = ++generation
    ownerTurn = firstGeneration
    val first =
      launch {
        controller.runSequentialTurn(
          router = BackendRouter(mapOf(BackendId.ON_DEVICE to backend)),
          backendId = BackendId.ON_DEVICE,
          userPrompt = "eins",
          assistantId = "asst-1",
          now = 1L,
          generation = firstGeneration,
          mcpPausedNotice = null,
          callbacks = callbacks { generation },
        )
      }
    firstStarted.await()

    generation += 1
    first.cancel()
    backend.cancelOwned(backend.currentGenerationId())

    val secondStarted = CompletableDeferred<Unit>()
    backend.onStarted = { secondStarted.complete(Unit) }
    val secondGeneration = ++generation
    ownerTurn = secondGeneration
    val second =
      launch {
        controller.runSequentialTurn(
          router = BackendRouter(mapOf(BackendId.ON_DEVICE to backend)),
          backendId = BackendId.ON_DEVICE,
          userPrompt = "zwei",
          assistantId = "asst-2",
          now = 2L,
          generation = secondGeneration,
          mcpPausedNotice = null,
          callbacks = callbacks { generation },
        )
      }
    secondStarted.await()
    first.join()

    val newer = backend.currentGenerationId()
    assertTrue(newer != 0L)
    assertFalse(backend.cancelledGenerations.contains(newer))
    backend.finishNewer.complete(Unit)
    second.join()
    assertEquals("fertig-2", store.rows.last().content)
  }

  private fun callbacks(current: () -> Int) =
    object : ChatTurnCallbacks {
      override fun isCurrent(generation: Int): Boolean = generation == current()

      override suspend fun onNotice(text: String) = Unit

      override suspend fun onError(text: String) = Unit

      override suspend fun onLiveAssistant(id: String, content: String, backendName: String) = Unit

      override suspend fun onClearLiveAssistant() = Unit

      override suspend fun onSequentialTrace(trace: SequentialTrace?) = Unit
    }

  private class InMemoryStore : ChatMessageStore {
    val rows = mutableListOf<MessageEntity>()

    override suspend fun getAll(): List<MessageEntity> = rows.toList()

    override suspend fun insert(message: MessageEntity) {
      rows += message
    }

    override suspend fun updateContent(id: String, content: String) = Unit

    override suspend fun deleteById(id: String) {
      rows.removeAll { it.id == id }
    }

    override suspend fun clear() {
      rows.clear()
    }
  }

  private class ScopedOnDeviceBackend : LlmBackend {
    private val guard = NativeGenerationGuard()
    val cancelledGenerations = mutableListOf<Long>()
    val finishNewer = CompletableDeferred<Unit>()
    var onStarted: () -> Unit = {}
    private var calls = 0

    fun currentGenerationId(): Long = guard.active

    fun cancelOwned(generationId: Long) {
      if (!guard.shouldCancel(generationId)) return
      cancelledGenerations += generationId
    }

    override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> =
      flow {
        calls += 1
        val mine = guard.begin()
        try {
          when (calls) {
            1 -> {
              emit(ChatEvent.Token("teil"))
              onStarted()
              CompletableDeferred<Unit>().await()
            }
            2 -> {
              emit(ChatEvent.Token("neu"))
              onStarted()
              finishNewer.await()
              if (mine in cancelledGenerations) return@flow
              emit(ChatEvent.Completed("stop"))
            }
            3 -> {
              emit(ChatEvent.Token("kritik"))
              emit(ChatEvent.Completed("stop"))
            }
            else -> {
              emit(ChatEvent.Token("fertig-2"))
              emit(ChatEvent.Completed("stop"))
            }
          }
        } finally {
          guard.end(mine)
        }
      }
  }
}
