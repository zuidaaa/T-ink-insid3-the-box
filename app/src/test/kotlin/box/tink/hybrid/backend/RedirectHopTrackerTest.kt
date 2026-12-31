package box.tink.hybrid.backend

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedirectHopTrackerTest {
  @Test
  fun onlyTheFirstConsumedHopIsTheFirstHop() {
    RedirectHopTracker.begin()
    try {
      assertTrue(RedirectHopTracker.consumeFirstHop())
      assertFalse(RedirectHopTracker.consumeFirstHop())
      assertFalse(RedirectHopTracker.consumeFirstHop())
    } finally {
      RedirectHopTracker.end()
    }
  }

  @Test
  fun endingTheCallResetsTheHopCounter() {
    RedirectHopTracker.begin()
    RedirectHopTracker.consumeFirstHop()
    RedirectHopTracker.recordFirstHopLocal(true)
    RedirectHopTracker.end()
    RedirectHopTracker.begin()
    try {
      assertTrue(RedirectHopTracker.consumeFirstHop())
      assertFalse(RedirectHopTracker.firstHopWasLocal())
    } finally {
      RedirectHopTracker.end()
    }
  }

  @Test
  fun laterHopsRememberWhetherTheFirstHopWasLocal() {
    RedirectHopTracker.begin()
    try {
      assertTrue(RedirectHopTracker.consumeFirstHop())
      RedirectHopTracker.recordFirstHopLocal(true)
      assertFalse(RedirectHopTracker.consumeFirstHop())
      assertTrue(RedirectHopTracker.firstHopWasLocal())
    } finally {
      RedirectHopTracker.end()
    }
  }
}
