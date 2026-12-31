package box.tink.hybrid.data

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelReplaceTest {
  @get:Rule val folder = TemporaryFolder()

  @Test
  fun failedReplaceRestoresPreviousModel() {
    val target = folder.newFile("gemma.litertlm").apply { writeText("old-model") }
    val missingPartial = File(folder.root, "missing.part")
    val error = runCatching { ModelFiles.replace(missingPartial, target) }.exceptionOrNull()
    assertTrue(error != null)
    assertEquals("old-model", target.readText())
    assertFalse(File(folder.root, "gemma.litertlm.bak").exists())
  }

  @Test
  fun successfulReplaceInstallsNewModel() {
    val target = folder.newFile("gemma.litertlm").apply { writeText("old-model") }
    val partial = folder.newFile("gemma.litertlm.part").apply { writeText("new-model") }
    ModelFiles.replace(partial, target)
    assertEquals("new-model", target.readText())
    assertFalse(partial.exists())
  }
}
