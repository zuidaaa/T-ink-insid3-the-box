package box.tink.hybrid.backend

import java.io.IOException
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Re-checks every hop, including redirects. HTTPS is always allowed.
 * Cleartext is allowed only for LAN hosts. API keys are not forwarded to another host.
 *
 * The origin host travels in a request header that this interceptor removes
 * before the request leaves the device. Redirected requests keep the header
 * because OkHttp copies headers onto the next hop.
 */
class RedirectPolicyInterceptor : Interceptor {
  override fun intercept(chain: Interceptor.Chain): Response {
    val request = chain.request()
    val url = request.url
    if (!url.isHttps && !LanHostPolicy.isLanHost(url.host)) {
      throw IOException(
        "Cleartext-HTTP ist nur für private LAN-Adressen, localhost oder .local erlaubt.",
      )
    }
    val originHost = request.header(ORIGIN_HEADER) ?: url.host
    val outbound =
      request.newBuilder()
        .removeHeader(ORIGIN_HEADER)
        .apply {
          if (!originHost.equals(url.host, ignoreCase = true)) {
            removeHeader("Authorization")
            removeHeader("x-goog-api-key")
          }
        }
        .build()
    return chain.proceed(outbound)
  }

  companion object {
    const val ORIGIN_HEADER = "X-Tink-Origin-Host"
  }
}

/** Records the first host so [RedirectPolicyInterceptor] can strip keys after a cross-host redirect. */
class OriginHostInterceptor : Interceptor {
  override fun intercept(chain: Interceptor.Chain): Response {
    val request = chain.request()
    val tagged =
      if (request.header(RedirectPolicyInterceptor.ORIGIN_HEADER) == null) {
        request.newBuilder()
          .header(RedirectPolicyInterceptor.ORIGIN_HEADER, request.url.host)
          .build()
      } else {
        request
      }
    return chain.proceed(tagged)
  }
}
