package box.tink.hybrid.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import box.tink.hybrid.backend.BackendId
import box.tink.hybrid.mcp.McpSettings
import box.tink.hybrid.mcp.McpSettingsCodec

data class AppSettings(
  val selectedBackend: BackendId = BackendId.ON_DEVICE,
  val geminiApiKey: String = "",
  val openAiBaseUrl: String = "",
  val openAiApiKey: String = "",
  val openAiModel: String = "",
  val ollamaHost: String = "",
  val ollamaModel: String = "",
  val downloadUrl: String = ModelStore.DEFAULT_DOWNLOAD_URL,
  val sequentialRefineEnabled: Boolean = false,
)

class SecureSettingsStore(context: Context) {
  private val prefs: SharedPreferences

  init {
    val masterKey =
      MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
    prefs =
      EncryptedSharedPreferences.create(
        context,
        "tink_secure_prefs",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
      )
  }

  fun load(): AppSettings =
    AppSettings(
      selectedBackend =
        runCatching { BackendId.valueOf(prefs.getString(KEY_BACKEND, BackendId.ON_DEVICE.name)!!) }
          .getOrDefault(BackendId.ON_DEVICE),
      geminiApiKey = prefs.getString(KEY_GEMINI, "").orEmpty(),
      openAiBaseUrl = prefs.getString(KEY_OPENAI_BASE, "").orEmpty(),
      openAiApiKey = prefs.getString(KEY_OPENAI_KEY, "").orEmpty(),
      openAiModel = prefs.getString(KEY_OPENAI_MODEL, "").orEmpty(),
      ollamaHost = prefs.getString(KEY_OLLAMA_HOST, "").orEmpty(),
      ollamaModel = prefs.getString(KEY_OLLAMA_MODEL, "").orEmpty(),
      downloadUrl = prefs.getString(KEY_DOWNLOAD_URL, ModelStore.DEFAULT_DOWNLOAD_URL)
        ?: ModelStore.DEFAULT_DOWNLOAD_URL,
      sequentialRefineEnabled = prefs.getBoolean(KEY_SEQUENTIAL_REFINE, false),
    )

  fun save(settings: AppSettings) {
    prefs
      .edit()
      .putString(KEY_BACKEND, settings.selectedBackend.name)
      .putString(KEY_GEMINI, settings.geminiApiKey)
      .putString(KEY_OPENAI_BASE, settings.openAiBaseUrl)
      .putString(KEY_OPENAI_KEY, settings.openAiApiKey)
      .putString(KEY_OPENAI_MODEL, settings.openAiModel)
      .putString(KEY_OLLAMA_HOST, settings.ollamaHost)
      .putString(KEY_OLLAMA_MODEL, settings.ollamaModel)
      .putString(KEY_DOWNLOAD_URL, settings.downloadUrl)
      .putBoolean(KEY_SEQUENTIAL_REFINE, settings.sequentialRefineEnabled)
      .apply()
  }

  fun loadMcpSettings(): McpSettings = McpSettingsCodec.decode(prefs.getString(KEY_MCP_SERVERS, null))

  fun saveMcpSettings(settings: McpSettings) {
    prefs.edit().putString(KEY_MCP_SERVERS, McpSettingsCodec.encode(settings)).apply()
  }

  companion object {
    private const val KEY_BACKEND = "backend"
    private const val KEY_GEMINI = "gemini_key"
    private const val KEY_OPENAI_BASE = "openai_base"
    private const val KEY_OPENAI_KEY = "openai_key"
    private const val KEY_OPENAI_MODEL = "openai_model"
    private const val KEY_OLLAMA_HOST = "ollama_host"
    private const val KEY_OLLAMA_MODEL = "ollama_model"
    private const val KEY_DOWNLOAD_URL = "download_url"
    private const val KEY_SEQUENTIAL_REFINE = "sequential_refine"
    const val KEY_MCP_SERVERS = "mcp_servers"
  }
}
