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

data class ResolvedMcpEndpoint(
  val scheme: String,
  val host: String,
  val port: Int,
  val path: String,
  val url: String,
  val cleartextWarning: Boolean,
)

sealed class LanHostResult {
  data class Ok(val endpoint: ResolvedLanEndpoint) : LanHostResult()

  data class Rejected(val reason: String) : LanHostResult()
}

sealed class McpUrlResult {
  data class Ok(val endpoint: ResolvedMcpEndpoint) : McpUrlResult()

  data class Rejected(val reason: String) : McpUrlResult()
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

  /**
   * Validates a user-entered remote MCP server URL. Defaults to HTTPS on port 443.
   * Cleartext HTTP is allowed only for LAN hosts and is flagged with [ResolvedMcpEndpoint.cleartextWarning].
   * Embedded credentials and non-HTTP schemes are rejected. Paths such as `/mcp` are preserved.
   */
  fun resolveMcp(rawUrl: String): McpUrlResult {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) {
      return McpUrlResult.Rejected("MCP-Server-URL fehlt.")
    }

    val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
    val uri =
      try {
        URI(withScheme)
      } catch (_: Exception) {
        return McpUrlResult.Rejected("Ungültige MCP-Server-URL.")
      }

    if (!uri.userInfo.isNullOrEmpty() || withScheme.substringAfter("://").substringBefore("/").contains("@")) {
      return McpUrlResult.Rejected("MCP-URLs dürfen keine eingebetteten Zugangsdaten enthalten.")
    }

    val scheme = (uri.scheme ?: "").lowercase()
    if (scheme != "http" && scheme != "https") {
      return McpUrlResult.Rejected("MCP-Server-URL muss http oder https verwenden.")
    }

    val host = uri.host?.trim()?.lowercase().orEmpty()
    if (host.isEmpty()) {
      return McpUrlResult.Rejected("Ungültige MCP-Server-URL.")
    }

    val lan = isLanHost(host)
    if (scheme == "http" && !lan) {
      return McpUrlResult.Rejected(
        "Cleartext-HTTP ist nur für private LAN-Adressen, localhost oder .local erlaubt. Öffentliche Hosts brauchen HTTPS.",
      )
    }

    val port =
      when {
        uri.port > 0 -> uri.port
        scheme == "https" -> 443
        else -> 80
      }
    val defaultPort = if (scheme == "https") 443 else 80
    val authority = if (port == defaultPort) hostForUrl(host) else "${hostForUrl(host)}:$port"
    val path = uri.rawPath.orEmpty()
    val query = uri.rawQuery?.let { "?$it" }.orEmpty()
    val url = "$scheme://$authority$path$query"
    return McpUrlResult.Ok(
      ResolvedMcpEndpoint(
        scheme = scheme,
        host = host,
        port = port,
        path = path,
        url = url,
        cleartextWarning = scheme == "http" && lan,
      ),
    )
  }

  private fun hostForUrl(host: String): String =
    if (host.contains(':') && !host.startsWith("[")) "[$host]" else host

  /** Lowercases, strips brackets/zone IDs, and drops a trailing DNS root dot. */
  fun normalizeHost(host: String): String {
    var normalized = host.trim().lowercase().removePrefix("[").removeSuffix("]")
    val zone = normalized.indexOf('%')
    if (zone >= 0) {
      normalized = normalized.substring(0, zone)
    }
    return normalized.trimEnd('.')
  }

  fun isLoopback(host: String): Boolean {
    val h = normalizeHost(host)
    if (h == "localhost" || h.endsWith(".localhost")) return true
    val ip = parseIp(h) ?: return false
    val address = mappedIpv4(ip) ?: ip
    return address.isLoopbackAddress || address.isAnyLocalAddress
  }

  fun isLanHost(host: String): Boolean {
    val h = normalizeHost(host)
    if (h.isEmpty()) return false
    if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local")) return true
    val ip = parseIp(h) ?: return false
    return isLocalAddress(ip)
  }

  fun isIpLiteral(host: String): Boolean = parseIp(normalizeHost(host)) != null

  fun isLocalAddress(address: InetAddress): Boolean {
    val ip = mappedIpv4(address) ?: address
    return ip.isAnyLocalAddress ||
      ip.isLoopbackAddress ||
      ip.isSiteLocalAddress ||
      ip.isLinkLocalAddress ||
      isUniqueLocalIpv6(ip)
  }

  fun lookup(host: String): List<InetAddress> {
    val h = normalizeHost(host)
    if (h.isEmpty()) return emptyList()
    return try {
      InetAddress.getAllByName(h).toList()
    } catch (_: Exception) {
      emptyList()
    }
  }

  private fun isUniqueLocalIpv6(address: InetAddress): Boolean {
    val bytes = address.address
    if (bytes.size != 16) return false
    val first = bytes[0].toInt() and 0xFF
    return first == 0xFC || first == 0xFD
  }

  private fun mappedIpv4(address: InetAddress): InetAddress? {
    val bytes = address.address
    if (bytes.size != 16) return null
    val mapped =
      bytes[0] == 0.toByte() &&
        bytes[1] == 0.toByte() &&
        bytes[2] == 0.toByte() &&
        bytes[3] == 0.toByte() &&
        bytes[4] == 0.toByte() &&
        bytes[5] == 0.toByte() &&
        bytes[6] == 0.toByte() &&
        bytes[7] == 0.toByte() &&
        bytes[8] == 0.toByte() &&
        bytes[9] == 0.toByte() &&
        bytes[10] == 0xff.toByte() &&
        bytes[11] == 0xff.toByte()
    if (!mapped) return null
    return try {
      InetAddress.getByAddress(bytes.copyOfRange(12, 16))
    } catch (_: Exception) {
      null
    }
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
