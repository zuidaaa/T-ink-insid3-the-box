package box.tink.hybrid.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelFilesTest {
  @Test
  fun uppercaseExtensionBecomesLowercaseModelName() {
    assertTrue(ModelFiles.isModelFile("Gemma.LITERTLM"))
    assertEquals("Gemma.litertlm", ModelFiles.sanitize("Gemma.LITERTLM"))
  }

  @Test
  fun downloadNameKeepsModelSuffix() {
    assertEquals(
      "gemma-4-E2B-it.litertlm",
      ModelFiles.fileNameFromUrl(
        "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
      ),
    )
  }
}
