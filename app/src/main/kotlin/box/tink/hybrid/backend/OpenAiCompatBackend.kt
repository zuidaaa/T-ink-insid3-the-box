package box.tink.hybrid.backend

import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class OpenAiCompatBackend(
  private val baseUrl: () -> String,
  private val apiKey: () -> String,
  private val model: () -> String,
  private val network: NetworkChecker,
  private val client: OkHttpClient,
  private val lanClient: OkHttpClient = client,
) : LlmBackend {
  override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> = flow {
    val base = baseUrl().trim()
    val key = apiKey()
    val modelName = model().trim()
    val normalized = normalizeBaseUrl(base)
    val host = normalized?.let { URI(it).host }
    val local = host != null && LanHostPolicy.isLanHost(host)
    val bindLan = host != null && local && !LanHostPolicy.isLoopback(host)
    BackendPreconditions.openAi(base, key, modelName, network.isOnline(), local)?.let {
      emit(it)
      return@flow
    }
    if (normalized == null) {
      emit(ChatEvent.Error("Ungültige OpenAI-Base-URL. Öffentliche Hosts brauchen HTTPS."))
      return@flow
    }
    val payload =
      buildJsonObject {
        put("model", JsonPrimitive(modelName))
        put("stream", JsonPrimitive(true))
        put(
          "messages",
          buildJsonArray {
            messages.forEach { message ->
              add(
                buildJsonObject {
                  put(
                    "role",
                    JsonPrimitive(
                      when (message.role) {
                        ChatRole.USER -> "user"
                        ChatRole.ASSISTANT -> "assistant"
                        ChatRole.SYSTEM -> "system"
                      },
                    ),
                  )
                  put("content", JsonPrimitive(message.content))
                },
              )
            }
          },
        )
      }
    val request =
      Request.Builder()
        .url("$normalized/chat/completions")
        .header("Authorization", "Bearer $key")
        .header("Content-Type", "application/json")
        .post(payload.toString().toRequestBody(JSON))
        .build()
    val parser = SseParser()
    try {
      val http = if (bindLan) lanClient else client
      http.streamLines(request).collect { line ->
        parser.accept(line).forEach { data ->
          parseOpenAiDelta(data)?.let { emit(ChatEvent.Token(it)) }
        }
      }
      parser.finish().forEach { data ->
        parseOpenAiDelta(data)?.let { emit(ChatEvent.Token(it)) }
      }
      emit(ChatEvent.Completed("stop"))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      rethrowIfCancelled(e)
      emit(ChatEvent.Error(redactSecrets(e.message ?: "OpenAI-Fehler", listOf(key))))
    }
  }

  companion object {
    private val JSON = "application/json; charset=utf-8".toMediaType()

    fun normalizeBaseUrl(raw: String): String? {
      val trimmed = raw.trim().trimEnd('/')
      if (trimmed.isEmpty()) return null
      val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
      val uri =
        try {
          URI(withScheme)
        } catch (_: Exception) {
          return null
        }
      val scheme = (uri.scheme ?: return null).lowercase()
      val host = uri.host?.lowercase() ?: return null
      if (scheme == "http" && !LanHostPolicy.isLanHost(host)) return null
      if (scheme != "http" && scheme != "https") return null
      return withScheme.trimEnd('/')
    }
  }
}
