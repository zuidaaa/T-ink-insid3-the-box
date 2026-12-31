package box.tink.hybrid.backend

import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException

data class ResolvedLanEndpoint(
  val scheme: String,
  val host: String,
  val port: Int,
  val baseUrl: String,
)

sealed class LanHostResult {
  data class Ok(val endpoint: ResolvedLanEndpoint) : LanHostResult()

  data class Rejected(val reason: String) : LanHostResult()
}

/**
 * Validates a user-entered Ollama host. Cleartext HTTP is allowed only for
 * private/LAN addresses, localhost, or .local names. Public hosts must use HTTPS.
 */
object LanHostPolicy {
  const val DEFAULT_PORT = 11434

  fun resolve(rawHost: String): LanHostResult {
    val trimmed = rawHost.trim()
    if (trimmed.isEmpty()) {
      return LanHostResult.Rejected(BackendPreconditions.MISSING_OLLAMA_HOST)
    }

    val withScheme =
      if (trimmed.contains("://")) trimmed else "http://$trimmed"
    val uri =
      try {
        URI(withScheme)
      } catch (_: Exception) {
        return LanHostResult.Rejected("Ungültiger Ollama-Host.")
      }

    val scheme = (uri.scheme ?: "http").lowercase()
    if (scheme != "http" && scheme != "https") {
      return LanHostResult.Rejected("Ollama-Host muss http oder https verwenden.")
    }

    val host = uri.host?.trim()?.lowercase().orEmpty()
    if (host.isEmpty()) {
      return LanHostResult.Rejected("Ungültiger Ollama-Host.")
    }

    val port =
      when {
        uri.port > 0 -> uri.port
        scheme == "https" && trimmed.contains("://") && !trimmed.contains(":$DEFAULT_PORT") -> 443
        else -> DEFAULT_PORT
      }

    val lan = isLanHost(host)
    if (scheme == "http" && !lan) {
      return LanHostResult.Rejected(
        "Cleartext-HTTP ist nur für private LAN-Adressen, localhost oder .local erlaubt. Öffentliche Hosts brauchen HTTPS.",
      )
    }

    val defaultPort = if (scheme == "https") 443 else 80
    val authority = if (port == defaultPort) host else "$host:$port"
    val path = uri.path?.trimEnd('/') ?: ""
    val baseUrl = "$scheme://$authority$path"
    return LanHostResult.Ok(ResolvedLanEndpoint(scheme, host, port, baseUrl))
  }

  fun isLoopback(host: String): Boolean {
    val h = host.lowercase().removePrefix("[").removeSuffix("]")
    if (h == "localhost" || h == "127.0.0.1" || h == "::1") return true
    return parseIp(h)?.isLoopbackAddress == true
  }

  fun isLanHost(host: String): Boolean {
    val h = host.lowercase().removePrefix("[").removeSuffix("]")
    if (h == "localhost" || h.endsWith(".local")) return true
    val ip = parseIp(h) ?: return false
    return ip.isLoopbackAddress ||
      ip.isSiteLocalAddress ||
      ip.isLinkLocalAddress ||
      isUniqueLocalIpv6(ip)
  }

  private fun isUniqueLocalIpv6(address: InetAddress): Boolean {
    val bytes = address.address
    if (bytes.size != 16) return false
    val first = bytes[0].toInt() and 0xFF
    return first == 0xFC || first == 0xFD
  }

  private fun parseIp(host: String): InetAddress? {
    val looksLikeIp =
      host.all { it.isDigit() || it == '.' } || host.contains(':')
    if (!looksLikeIp) return null
    return try {
      InetAddress.getByName(host)
    } catch (_: UnknownHostException) {
      null
    }
  }
}
