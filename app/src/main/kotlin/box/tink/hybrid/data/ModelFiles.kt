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
}
