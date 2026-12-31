package box.tink.hybrid.data

/** Normalizes model file names so listing and import agree on a lowercase .litertlm suffix. */
object ModelFiles {
  const val EXTENSION = ".litertlm"

  fun isModelFile(name: String): Boolean = name.endsWith(EXTENSION, ignoreCase = true)

  fun sanitize(name: String): String {
    val cleaned = name.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")
    val base =
      if (cleaned.endsWith(EXTENSION, ignoreCase = true)) {
        cleaned.dropLast(EXTENSION.length)
      } else {
        cleaned
      }
    val stem = base.trim('.', '_', '-').ifBlank { "imported" }
    return stem + EXTENSION
  }

  fun fileNameFromUrl(url: String): String {
    val last = url.substringAfterLast('/').substringBefore('?')
    return if (isModelFile(last)) sanitize(last) else "model.litertlm"
  }

  fun replace(partial: java.io.File, target: java.io.File) {
    val backup = java.io.File(target.parentFile, "${target.name}.bak")
    if (!target.exists() && backup.exists() && !backup.renameTo(target)) {
      throw java.io.IOException("Vorhandenes Modell konnte nicht wiederhergestellt werden.")
    }
    if (backup.exists()) backup.delete()
    if (target.exists() && !target.renameTo(backup)) {
      throw java.io.IOException("Vorhandenes Modell konnte nicht gesichert werden.")
    }
    try {
      val moved =
        if (partial.renameTo(target)) {
          true
        } else {
          partial.copyTo(target, overwrite = true)
          partial.delete()
          target.isFile && target.length() > 0L
        }
      if (!moved) {
        throw java.io.IOException("Modell konnte nicht gespeichert werden.")
      }
      backup.delete()
    } catch (error: Exception) {
      target.delete()
      if (backup.exists() && !backup.renameTo(target)) {
        throw java.io.IOException("Vorheriges Modell konnte nicht wiederhergestellt werden.", error)
      }
      throw error
    }
  }
}
