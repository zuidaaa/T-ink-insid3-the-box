package box.tink.hybrid.backend

import java.io.IOException
import java.net.InetAddress
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Re-checks every hop, including redirects. HTTPS is always allowed for public hosts.
 * Cleartext is allowed only for LAN hosts. A public origin must not redirect onto
 * loopback, link-local, or the LAN. API keys are not forwarded to another host.
 *
 * The origin host travels in a request header that this interceptor removes
 * before the request leaves the device. Redirected requests keep the header
 * because OkHttp copies headers onto the next hop. The first hop is counted for
 * the current call so a retry or copied header cannot mark a later hop as the
 * user-entered origin.
 */
class RedirectPolicyInterceptor : Interceptor {
  override fun intercept(chain: Interceptor.Chain): Response {
    val request = chain.request()
    val url = request.url
    val originHost = request.header(ORIGIN_HEADER) ?: url.host
    val firstHop = RedirectHopTracker.consumeFirstHop()
    RedirectHopPolicy.check(originHost, url.scheme, url.host, firstHop = firstHop)
      ?.let { throw IOException(it) }
    val outbound =
      request.newBuilder()
        .removeHeader(ORIGIN_HEADER)
        .apply {
          if (!sameHost(originHost, url.host)) {
            removeHeader("Authorization")
            removeHeader("x-goog-api-key")
          }
        }
        .build()
    return chain.proceed(outbound)
  }

  companion object {
    const val ORIGIN_HEADER = "X-Tink-Origin-Host"

    internal fun sameHost(left: String, right: String): Boolean =
      LanHostPolicy.normalizeHost(left).equals(LanHostPolicy.normalizeHost(right), ignoreCase = true)
  }
}

object RedirectHopPolicy {
  const val LOCAL_REDIRECT =
    "Weiterleitung von einem öffentlichen Host auf localhost, Link-Local oder das LAN ist nicht erlaubt."

  fun check(
    originHost: String,
    hopScheme: String,
    hopHost: String,
    resolve: (String) -> List<InetAddress> = LanHostPolicy::lookup,
    firstHop: Boolean = false,
  ): String? {
    // Cleartext stays limited to literal LAN hosts. A hostname that merely
    // resolves privately must not authorize HTTP, including on a later hop
    // whose connect-time DNS can differ from this check.
    val hopLiteralLan = LanHostPolicy.isLanHost(hopHost)
    if (!hopScheme.equals("https", ignoreCase = true) && !hopLiteralLan) {
      return "Cleartext-HTTP ist nur für private LAN-Adressen, localhost oder .local erlaubt."
    }
    // The first hop is the host the user entered. A later hop may stay on that
    // same host, including a relative redirect. A different local hop is blocked
    // unless the origin itself is a literal LAN host. Origin stays classified by
    // the literal first host so DNS changes cannot turn it local.
    if (
      !firstHop &&
        !LanHostPolicy.isLanHost(originHost) &&
        !sameHost(originHost, hopHost) &&
        isLocalHop(hopHost, resolve)
    ) {
      return LOCAL_REDIRECT
    }
    return null
  }

  internal fun isLocalHop(
    host: String,
    resolve: (String) -> List<InetAddress> = LanHostPolicy::lookup,
  ): Boolean {
    if (LanHostPolicy.isLanHost(host)) return true
    val normalized = LanHostPolicy.normalizeHost(host)
    if (normalized.isEmpty() || LanHostPolicy.isIpLiteral(normalized)) return false
    return resolve(normalized).any { LanHostPolicy.isLocalAddress(it) }
  }

  private fun sameHost(left: String, right: String): Boolean =
    LanHostPolicy.normalizeHost(left).equals(LanHostPolicy.normalizeHost(right), ignoreCase = true)
}

/**
 * Counts network hops for one OkHttp call. [OriginHostInterceptor] opens the
 * counter before redirects and retries, and closes it when the call finishes.
 */
internal object RedirectHopTracker {
  private val hops = ThreadLocal<Int>()

  fun begin() {
    hops.set(0)
  }

  fun end() {
    hops.remove()
  }

  fun consumeFirstHop(): Boolean {
    val current = hops.get() ?: 0
    hops.set(current + 1)
    return current == 0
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
    RedirectHopTracker.begin()
    try {
      return chain.proceed(tagged)
    } finally {
      RedirectHopTracker.end()
    }
  }
}
