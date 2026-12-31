package box.tink.hybrid.mcp

import box.tink.hybrid.backend.BackendId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

object McpSettingsCodec {
  private val json = Json { ignoreUnknownKeys = true }

  fun encode(settings: McpSettings): String =
    buildJsonObject {
        put("toolsEnabled", settings.toolsEnabled)
        put(
          "servers",
          buildJsonArray {
            settings.servers.forEach { server ->
              add(encodeServer(server))
            }
          },
        )
        put(
          "llmPairings",
          buildJsonArray {
            settings.llmPairings.forEach { add(JsonPrimitive(it)) }
          },
        )
      }
      .toString()

  fun decode(raw: String?): McpSettings {
    if (raw.isNullOrBlank()) return McpSettings()
    val root =
      try {
        json.parseToJsonElement(raw).jsonObject
      } catch (_: Exception) {
        return McpSettings()
      }
    val servers =
      (root["servers"] as? JsonArray)?.mapNotNull { element ->
        (element as? JsonObject)?.let { decodeServer(it) }
      } ?: emptyList()
    val pairings =
      (root["llmPairings"] as? JsonArray)?.mapNotNull { element ->
        (element as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
      } ?: emptyList()
    return McpSettings(
      toolsEnabled = root["toolsEnabled"]?.jsonPrimitive?.booleanOrNull == true,
      servers = servers,
      llmPairings = pairings,
    )
  }

  fun pairingKey(backend: String, baseUrl: String, model: String): String =
    "$backend|${baseUrl.trim()}|${model.trim()}"

  fun pairingKeyFor(
    backend: BackendId,
    openAiBaseUrl: String,
    openAiModel: String,
    ollamaHost: String,
    ollamaModel: String,
    geminiBaseUrl: String = "https://generativelanguage.googleapis.com",
    geminiModel: String = "gemini-3.8-flash",
  ): String =
    when (backend) {
      BackendId.OPENAI_COMPAT -> pairingKey(backend.name, openAiBaseUrl, openAiModel)
      BackendId.GEMINI -> pairingKey(backend.name, geminiBaseUrl, geminiModel)
      BackendId.OLLAMA_LAN -> pairingKey(backend.name, ollamaHost, ollamaModel)
      BackendId.ON_DEVICE -> pairingKey(backend.name, "on-device", "")
    }

  /**
   * Applies turn-local pairing and fingerprint invalidation onto the live settings.
   * Live revocations win: toolsEnabled, removed servers, consent, URLs, tokens, and
   * unapproved tools are never restored from the start-of-turn snapshot.
   */
  fun mergeTurnUpdates(
    live: McpSettings,
    snapshot: McpSettings,
    turn: McpSettings,
  ): McpSettings {
    val snapshotById = snapshot.servers.associateBy { it.id }
    val turnById = turn.servers.associateBy { it.id }
    val servers =
      live.servers.map { liveServer ->
        val snapshotServer = snapshotById[liveServer.id]
        val turnServer = turnById[liveServer.id]
        if (
          snapshotServer == null ||
            turnServer == null ||
            liveServer.url.trim() != snapshotServer.url.trim() ||
            liveServer.url.trim() != turnServer.url.trim()
        ) {
          return@map liveServer
        }
        val snapshotApprovals = snapshotServer.approvedTools.associateBy { it.name }
        val turnApprovals = turnServer.approvedTools.associateBy { it.name }
        val kept =
          liveServer.approvedTools.filter { liveApproval ->
            val snapshotApproval = snapshotApprovals[liveApproval.name]
            if (snapshotApproval == null) {
              true
            } else if (liveApproval.fingerprint != snapshotApproval.fingerprint) {
              true
            } else {
              val turnApproval = turnApprovals[liveApproval.name]
              turnApproval != null && turnApproval.fingerprint == liveApproval.fingerprint
            }
          }
        liveServer.copy(approvedTools = kept)
      }
    val newPairings = turn.llmPairings.filterNot { it in snapshot.llmPairings }
    return live.copy(
      servers = servers,
      llmPairings = (live.llmPairings + newPairings).distinct(),
    )
  }

  fun upsertServer(settings: McpSettings, incoming: McpServerConfig): McpSettings {
    val previous = settings.servers.find { it.id == incoming.id }
    val normalized = normalizeAfterUrlChange(previous, incoming)
    val servers =
      if (previous == null) {
        settings.servers + normalized
      } else {
        settings.servers.map { if (it.id == incoming.id) normalized else it }
      }
    return settings.copy(servers = servers)
  }

  fun normalizeAfterUrlChange(previous: McpServerConfig?, incoming: McpServerConfig): McpServerConfig {
    if (previous == null) return incoming
    if (previous.url.trim() == incoming.url.trim()) return incoming
    return incoming.copy(consentGranted = false, approvedTools = emptyList())
  }

  fun secretsOf(settings: McpSettings): List<String> =
    settings.servers.flatMap { secretsOf(it) }

  fun secretsOf(server: McpServerConfig): List<String> =
    buildList {
      if (server.bearerToken.isNotBlank()) add(server.bearerToken)
      server.headers.values.filter { it.isNotBlank() }.forEach { add(it) }
    }

  fun maskSecret(value: String): String = if (value.isBlank()) "" else "••••••••"

  fun parseHeaders(raw: String): Map<String, String> {
    val out = linkedMapOf<String, String>()
    raw.lineSequence().forEach { line ->
      val trimmed = line.trim()
      if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
      val idx = trimmed.indexOf(':')
      if (idx <= 0) return@forEach
      val name = trimmed.substring(0, idx).trim()
      val value = trimmed.substring(idx + 1).trim()
      if (name.isNotEmpty()) out[name] = value
    }
    return out
  }

  fun formatHeaders(headers: Map<String, String>): String =
    headers.entries.joinToString("\n") { "${it.key}: ${it.value}" }

  private fun encodeServer(server: McpServerConfig): JsonObject =
    buildJsonObject {
      put("id", server.id)
      put("displayName", server.displayName)
      put("url", server.url)
      put("bearerToken", server.bearerToken)
      put(
        "headers",
        buildJsonObject {
          server.headers.forEach { (key, value) -> put(key, value) }
        },
      )
      put("enabled", server.enabled)
      put("consentGranted", server.consentGranted)
      put(
        "approvedTools",
        buildJsonArray {
          server.approvedTools.forEach { tool ->
            add(
              buildJsonObject {
                put("name", tool.name)
                put("fingerprint", tool.fingerprint)
              },
            )
          }
        },
      )
    }

  private fun decodeServer(obj: JsonObject): McpServerConfig? {
    val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
    val headers = linkedMapOf<String, String>()
    (obj["headers"] as? JsonObject)?.forEach { (key, value) ->
      val text = (value as? JsonPrimitive)?.contentOrNull ?: return@forEach
      headers[key] = text
    }
    val approved =
      (obj["approvedTools"] as? JsonArray)?.mapNotNull { element ->
        val tool = element as? JsonObject ?: return@mapNotNull null
        val name = tool["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val fingerprint = tool["fingerprint"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        ApprovedMcpTool(name, fingerprint)
      } ?: emptyList()
    return McpServerConfig(
      id = id,
      displayName = obj["displayName"]?.jsonPrimitive?.contentOrNull.orEmpty(),
      url = obj["url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
      bearerToken = obj["bearerToken"]?.jsonPrimitive?.contentOrNull.orEmpty(),
      headers = headers,
      enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull != false,
      consentGranted = obj["consentGranted"]?.jsonPrimitive?.booleanOrNull == true,
      approvedTools = approved,
    )
  }
}
