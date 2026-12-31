package box.tink.hybrid.backend

import java.util.concurrent.atomic.AtomicLong

/**
 * Scopes native cancellation to the generation that started the work.
 * A delayed cancel for an older generation cannot stop a newer one.
 */
class NativeGenerationGuard {
  private val sequence = AtomicLong(0)

  @Volatile
  var active: Long = 0
    private set

  fun begin(): Long {
    val id = sequence.incrementAndGet()
    active = id
    return id
  }

  fun end(id: Long) {
    if (active == id) {
      active = 0
    }
  }

  fun shouldCancel(id: Long): Boolean = id != 0L && active == id
}
