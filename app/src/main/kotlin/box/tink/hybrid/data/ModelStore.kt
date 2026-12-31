package box.tink.hybrid.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

data class StoredModel(
  val file: File,
  val sizeBytes: Long,
)

sealed class DownloadProgress {
  data class Running(val bytesRead: Long, val totalBytes: Long?) : DownloadProgress()

  data class Finished(val model: StoredModel) : DownloadProgress()
}

class ModelStore(
  private val context: Context,
  private val client: OkHttpClient,
) {
  private val dir: File
    get() = File(context.filesDir, "models").apply { mkdirs() }

  fun currentModel(): StoredModel? {
    val files = dir.listFiles { file -> file.isFile && ModelFiles.isModelFile(file.name) }.orEmpty()
    val file = files.maxByOrNull { it.lastModified() } ?: return null
    return StoredModel(file, file.length())
  }

  fun listModels(): List<StoredModel> =
    dir.listFiles { file -> file.isFile && ModelFiles.isModelFile(file.name) }
      .orEmpty()
      .map { StoredModel(it, it.length()) }
      .sortedByDescending { it.file.lastModified() }

  suspend fun importFromUri(uri: Uri): StoredModel =
    withContext(Dispatchers.IO) {
      val name = queryDisplayName(uri) ?: "imported.litertlm"
      if (!ModelFiles.isModelFile(name)) {
        throw IOException("Bitte eine .litertlm-Datei wählen.")
      }
      val target = File(dir, ModelFiles.sanitize(name))
      val partial = File(dir, "${target.name}.part")
      try {
        context.contentResolver.openInputStream(uri).use { input ->
          if (input == null) throw IOException("Datei konnte nicht gelesen werden.")
          partial.outputStream().use { output -> input.copyTo(output) }
        }
        if (partial.length() <= 0L) throw IOException("Die gewählte Datei ist leer.")
        replaceAtomically(partial, target)
        StoredModel(target, target.length())
      } catch (error: Exception) {
        partial.delete()
        throw error
      }
    }

  fun download(url: String): Flow<DownloadProgress> =
    flow {
        val trimmed = url.trim()
        if (!trimmed.startsWith("https://")) {
          throw IOException("Downloads sind nur über HTTPS erlaubt.")
        }
        val request = Request.Builder().url(trimmed).get().build()
        val call = client.newCall(request)
        val cancelHandle =
          coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
          }
        val fileName = ModelFiles.fileNameFromUrl(trimmed)
        val partial = File(dir, "$fileName.part")
        val target = File(dir, fileName)
        try {
          call.execute().use { response ->
            if (!response.request.url.isHttps) {
              throw IOException("Download wurde auf eine unverschlüsselte Adresse umgeleitet.")
            }
            if (!response.isSuccessful) {
              throw IOException("Download fehlgeschlagen: HTTP ${response.code}")
            }
            val body = response.body ?: throw IOException("Leerer Download.")
            val total = body.contentLength().takeIf { it > 0 }
            body.byteStream().use { input ->
              partial.outputStream().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var readTotal = 0L
                while (true) {
                  currentCoroutineContext().ensureActive()
                  val read = input.read(buffer)
                  if (read < 0) break
                  output.write(buffer, 0, read)
                  readTotal += read
                  emit(DownloadProgress.Running(readTotal, total))
                }
              }
            }
            if (partial.length() <= 0L) throw IOException("Leerer Download.")
            replaceAtomically(partial, target)
            emit(DownloadProgress.Finished(StoredModel(target, target.length())))
          }
        } catch (error: Exception) {
          partial.delete()
          currentCoroutineContext().ensureActive()
          throw error
        } finally {
          cancelHandle?.dispose()
        }
      }
      .flowOn(Dispatchers.IO)

  suspend fun delete(model: StoredModel) =
    withContext(Dispatchers.IO) {
      model.file.delete()
    }

  suspend fun deleteAll() =
    withContext(Dispatchers.IO) {
      dir.listFiles()?.forEach { it.delete() }
    }

  private fun replaceAtomically(partial: File, target: File) {
    val backup = File(target.parentFile, "${target.name}.bak")
    if (backup.exists()) backup.delete()
    if (target.exists() && !target.renameTo(backup)) {
      throw IOException("Vorhandenes Modell konnte nicht gesichert werden.")
    }
    val moved =
      if (partial.renameTo(target)) {
        true
      } else {
        partial.copyTo(target, overwrite = true)
        partial.delete()
        target.isFile && target.length() > 0L
      }
    if (!moved) {
      target.delete()
      if (backup.exists()) backup.renameTo(target)
      throw IOException("Modell konnte nicht gespeichert werden.")
    }
    backup.delete()
  }

  private fun queryDisplayName(uri: Uri): String? {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
      ?.use { cursor ->
        if (cursor.moveToFirst()) {
          val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
          if (idx >= 0) return cursor.getString(idx)
        }
      }
    return uri.lastPathSegment
  }

  companion object {
    const val DEFAULT_DOWNLOAD_URL =
      "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm"
    const val SIZE_WARNING =
      "Ein zu großes Modell kann die App vom System beenden lassen. Zielgerät: Galaxy S26 Ultra mit 12 GB RAM. Das Standardmodell ist etwa 2,48 GB groß."
  }
}
