package box.tink.hybrid.backend

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

fun OkHttpClient.streamLines(request: Request): Flow<String> =
  callbackFlow {
      val call = newCall(request)
      call.enqueue(
        object : Callback {
          override fun onFailure(call: Call, e: IOException) {
            close(e)
          }

          override fun onResponse(call: Call, response: Response) {
            response.use { resp ->
              if (!resp.isSuccessful) {
                val body = resp.body?.string().orEmpty().take(400)
                close(IOException("HTTP ${resp.code}: $body"))
                return
              }
              val source = resp.body?.source()
              if (source == null) {
                close(IOException("Leere Antwort."))
                return
              }
              try {
                while (!source.exhausted()) {
                  val line = source.readUtf8Line() ?: break
                  // Block the OkHttp thread until the collector accepts the line.
                  // trySend would drop SSE/NDJSON lines once the default buffer fills.
                  runBlocking { send(line) }
                }
                close()
              } catch (e: CancellationException) {
                close()
              } catch (e: Exception) {
                close(e)
              }
            }
          }
        },
      )
      awaitClose { call.cancel() }
    }
    .flowOn(Dispatchers.IO)

fun redactSecrets(text: String, secrets: List<String>): String {
  var out = text
  secrets.filter { it.isNotBlank() }.forEach { secret ->
    out = out.replace(secret, "***")
  }
  return out
}

/** User cancel and coroutine cancellation must not become a chat error. */
suspend fun rethrowIfCancelled(error: Exception) {
  if (error is CancellationException) throw error
  currentCoroutineContext().ensureActive()
}
