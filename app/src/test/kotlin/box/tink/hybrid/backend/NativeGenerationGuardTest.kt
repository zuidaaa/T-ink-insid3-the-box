package box.tink.hybrid.backend

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeGenerationGuardTest {
  @Test
  fun delayedCancelOfOlderGenerationDoesNotMatchNewerGeneration() {
    val guard = NativeGenerationGuard()
    val first = guard.begin()
    guard.end(first)
    val second = guard.begin()

    assertFalse(guard.shouldCancel(first))
    assertTrue(guard.shouldCancel(second))
  }

  @Test
  fun endingOlderGenerationDoesNotClearNewerGeneration() {
    val guard = NativeGenerationGuard()
    val first = guard.begin()
    val second = guard.begin()
    guard.end(first)
    assertTrue(guard.shouldCancel(second))
  }
}
