package box.tink.hybrid.mcp

import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

object McpHttp {
  const val TIMEOUT_SECONDS = 30L
  const val MAX_RESPONSE_BYTES = 64 * 1024
  const val MAX_TOOLS = 128
  const val MAX_LIST_PAGES = 32

  fun derive(base: OkHttpClient): OkHttpClient =
    base
      .newBuilder()
      .followRedirects(false)
      .followSslRedirects(false)
      .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .callTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .build()
}
