package box.tink.hybrid.backend

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderErrorParseTest {
  @Test
  fun openAiStreamErrorIsVisible() {
    val error =
      runCatching {
        parseOpenAiDelta("""{"error":{"message":"model overloaded"}}""")
      }.exceptionOrNull()
    assertTrue(error is IOException)
    assertEquals("model overloaded", error?.message)
  }

  @Test
  fun geminiStreamErrorIsVisible() {
    val error =
      runCatching {
        parseGeminiDelta("""{"error":{"message":"quota exceeded","code":429}}""")
      }.exceptionOrNull()
    assertTrue(error is IOException)
    assertEquals("quota exceeded", error?.message)
  }

  @Test
  fun nullErrorFieldIsNotAFailure() {
    assertEquals(
      "Hallo",
      parseOpenAiDelta(
        """{"error":null,"choices":[{"delta":{"content":"Hallo"}}]}""",
      ),
    )
  }
}
