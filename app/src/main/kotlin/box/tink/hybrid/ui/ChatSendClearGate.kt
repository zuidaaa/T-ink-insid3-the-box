package box.tink.hybrid.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Serializes send and Leeren so a delayed Room wipe cannot delete a message
 * that was sent after clear started, and a cancelled reply still cannot reappear.
 */
class ChatSendClearGate {
  var generation: Int = 0
    private set

  var sendJob: Job? = null

  var clearJob: Job? = null
    private set

  val isClearing: Boolean
    get() = clearJob?.isActive == true

  fun isCurrent(value: Int): Boolean = value == generation

  fun nextGeneration(): Int {
    generation += 1
    return generation
  }

  fun cancelSend() {
    generation += 1
    sendJob?.cancel()
    sendJob = null
  }

  suspend fun awaitClear() {
    clearJob?.join()
  }

  fun launchClear(
    scope: CoroutineScope,
    sending: Boolean,
    wipe: suspend () -> Unit,
  ): Job {
    val inFlight = sendJob
    if (sending) {
      cancelSend()
    }
    val job =
      scope.launch {
        inFlight?.join()
        wipe()
      }
    clearJob = job
    return job
  }
}
