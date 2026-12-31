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
    if (firstHop) {
      RedirectHopTracker.recordFirstHopLocal(RedirectHopPolicy.isExclusivelyLocalHop(url.host))
    }
    RedirectHopPolicy.check(
      originHost,
      url.scheme,
      url.host,
      firstHop = firstHop,
      firstHopWasLocal = RedirectHopTracker.firstHopWasLocal(),
    )?.let { throw IOException(it) }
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
    firstHopWasLocal: Boolean = false,
  ): String? {
    // Cleartext stays limited to literal LAN hosts. A hostname that merely
    // resolves privately must not authorize HTTP, including on a later hop
    // whose connect-time DNS can differ from this check.
    val hopLiteralLan = LanHostPolicy.isLanHost(hopHost)
    if (!hopScheme.equals("https", ignoreCase = true) && !hopLiteralLan) {
      return "Cleartext-HTTP ist nur für private LAN-Adressen, localhost oder .local erlaubt."
    }
    // The first hop is the host the user entered. A later hop may stay on that
    // same host only when every first-hop address was local. A mixed public and
    // private answer can connect publicly, so it must not unlock a later local
    // hop. A public first hop must not follow the same name onto loopback or
    // the LAN after DNS changes, including a redirect that only changes the
    // port. A different local hop stays blocked unless the origin itself is a
    // literal LAN host.
    if (
      !firstHop &&
        !LanHostPolicy.isLanHost(originHost) &&
        isLocalHop(hopHost, resolve) &&
        !(firstHopWasLocal && sameHost(originHost, hopHost))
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

  internal fun isExclusivelyLocalHop(
    host: String,
    resolve: (String) -> List<InetAddress> = LanHostPolicy::lookup,
  ): Boolean {
    if (LanHostPolicy.isLanHost(host)) return true
    val normalized = LanHostPolicy.normalizeHost(host)
    if (normalized.isEmpty() || LanHostPolicy.isIpLiteral(normalized)) return false
    val addresses = resolve(normalized)
    return addresses.isNotEmpty() && addresses.all { LanHostPolicy.isLocalAddress(it) }
  }

  private fun sameHost(left: String, right: String): Boolean =
    LanHostPolicy.normalizeHost(left).equals(LanHostPolicy.normalizeHost(right), ignoreCase = true)
}

/**
 * Counts network hops for one OkHttp call. [OriginHostInterceptor] opens the
 * counter before redirects and retries, and closes it when the call finishes.
 */
internal object RedirectHopTracker {
  private class State {
    var hops: Int = 0
    var firstHopWasLocal: Boolean = false
  }

  private val state = ThreadLocal<State>()

  fun begin() {
    state.set(State())
  }

  fun end() {
    state.remove()
  }

  fun consumeFirstHop(): Boolean {
    val current = state.get() ?: return true
    val first = current.hops == 0
    current.hops += 1
    return first
  }

  fun recordFirstHopLocal(local: Boolean) {
    state.get()?.firstHopWasLocal = local
  }

  fun firstHopWasLocal(): Boolean = state.get()?.firstHopWasLocal == true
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
