package box.tink.hybrid.backend

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamAndRedirectTest {
  @Test
  fun slowCollectorReceivesEveryLine() = runTest {
    val server = MockWebServer()
    val body = (1..120).joinToString("\n") { "line-$it" } + "\n"
    server.enqueue(MockResponse().setBody(body))
    server.start()
    try {
      val client = OkHttpClient()
      val request = Request.Builder().url(server.url("/stream")).build()
      val lines = mutableListOf<String>()
      runBlocking {
        client.streamLines(request).collect { line ->
          Thread.sleep(2)
          lines += line
        }
      }
      assertEquals(120, lines.size)
      assertEquals("line-1", lines.first())
      assertEquals("line-120", lines.last())
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun publicHttpRedirectIsRejected() {
    val server = MockWebServer()
    server.enqueue(
      MockResponse()
        .setResponseCode(302)
        .addHeader("Location", "http://example.com/secret"),
    )
    server.start()
    try {
      val client =
        OkHttpClient.Builder()
          .addInterceptor(OriginHostInterceptor())
          .addNetworkInterceptor(RedirectPolicyInterceptor())
          .build()
      val error =
        runCatching {
          client.newCall(Request.Builder().url(server.url("/chat")).get().build()).execute().close()
        }.exceptionOrNull()
      assertTrue(error?.message?.contains("Cleartext") == true || error?.cause?.message?.contains("Cleartext") == true)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun crossHostRedirectDropsApiKey() {
    val first = MockWebServer()
    val second = MockWebServer()
    second.enqueue(MockResponse().setBody("ok"))
    second.start()
    val redirectHost = second.url("/next").toString().replace("localhost", "127.0.0.1")
    first.enqueue(
      MockResponse()
        .setResponseCode(302)
        .addHeader("Location", redirectHost),
    )
    first.start()
    try {
      val client =
        OkHttpClient.Builder()
          .addInterceptor(OriginHostInterceptor())
          .addNetworkInterceptor(RedirectPolicyInterceptor())
          .build()
      client.newCall(
        Request.Builder()
          .url(first.url("/chat"))
          .header("x-goog-api-key", "secret-key")
          .header("Authorization", "Bearer secret-key")
          .build(),
      ).execute().use { response ->
        assertEquals(200, response.code)
      }
      val original = first.takeRequest()
      val redirected = second.takeRequest()
      assertEquals(null, original.getHeader(RedirectPolicyInterceptor.ORIGIN_HEADER))
      assertEquals(null, redirected.getHeader("x-goog-api-key"))
      assertEquals(null, redirected.getHeader("Authorization"))
      assertEquals(null, redirected.getHeader(RedirectPolicyInterceptor.ORIGIN_HEADER))
    } finally {
      first.shutdown()
      second.shutdown()
    }
  }

  @Test
  fun redirectedHopDoesNotKeepFirstHopMarker() {
    val first = MockWebServer()
    val second = MockWebServer()
    second.enqueue(MockResponse().setBody("ok"))
    second.start()
    first.enqueue(
      MockResponse()
        .setResponseCode(302)
        .addHeader("Location", second.url("/next").toString()),
    )
    first.start()
    val seenOrigin = mutableListOf<String?>()
    try {
      val client =
        OkHttpClient.Builder()
          .addInterceptor(OriginHostInterceptor())
          .addNetworkInterceptor { chain ->
            seenOrigin += chain.request().header(RedirectPolicyInterceptor.ORIGIN_HEADER)
            chain.proceed(chain.request())
          }
          .addNetworkInterceptor(RedirectPolicyInterceptor())
          .build()
      client.newCall(Request.Builder().url(first.url("/chat")).get().build()).execute().use { response ->
        assertEquals(200, response.code)
      }
      assertEquals(2, seenOrigin.size)
      assertTrue(seenOrigin.all { !it.isNullOrBlank() })
    } finally {
      first.shutdown()
      second.shutdown()
    }
  }

  @Test
  fun unfollowedRedirectDoesNotAffectTheNextCall() {
    val server = MockWebServer()
    server.start()
    server.enqueue(
      MockResponse()
        .setResponseCode(302)
        .addHeader("Location", server.url("/next").toString()),
    )
    server.enqueue(MockResponse().setBody("ok"))
    try {
      val client =
        OkHttpClient.Builder()
          .followRedirects(false)
          .followSslRedirects(false)
          .addInterceptor(OriginHostInterceptor())
          .addNetworkInterceptor(RedirectPolicyInterceptor())
          .build()
      client.newCall(Request.Builder().url(server.url("/chat")).get().build()).execute().use { response ->
        assertEquals(302, response.code)
      }
      client.newCall(Request.Builder().url(server.url("/again")).get().build()).execute().use { response ->
        assertEquals(200, response.code)
      }
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun localOpenAiWorksWithoutInternet() = runTest {
    val server = MockWebServer()
    server.enqueue(
      MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"Hallo\"}}]}\n\ndata: [DONE]\n\n"),
    )
    server.start()
    try {
      val client = OkHttpClient()
      val backend =
        OpenAiCompatBackend(
          baseUrl = { server.url("/v1").toString().trimEnd('/') },
          apiKey = { "local-key" },
          model = { "local-model" },
          network = { false },
          client = client,
        )
      val events = backend.streamChat(listOf(ChatMessage(ChatRole.USER, "hi"))).toList()
      assertTrue(events.any { it is ChatEvent.Token && it.text == "Hallo" })
      assertTrue(events.last() is ChatEvent.Completed)
      assertFalse(events.any { it is ChatEvent.Error })
    } finally {
      server.shutdown()
    }
  }
}
