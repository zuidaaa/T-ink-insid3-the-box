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
    RedirectHopTracker.end()
    RedirectHopTracker.begin()
    try {
      assertTrue(RedirectHopTracker.consumeFirstHop())
    } finally {
      RedirectHopTracker.end()
    }
  }
}
