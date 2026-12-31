package box.tink.hybrid

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import androidx.room.Room
import box.tink.hybrid.backend.BackendId
import box.tink.hybrid.backend.BackendRouter
import box.tink.hybrid.backend.GeminiBackend
import box.tink.hybrid.backend.LiteRtBackend
import box.tink.hybrid.backend.OllamaLanBackend
import box.tink.hybrid.backend.OpenAiCompatBackend
import box.tink.hybrid.backend.OriginHostInterceptor
import box.tink.hybrid.backend.RedirectPolicyInterceptor
import box.tink.hybrid.data.AndroidNetworkChecker
import box.tink.hybrid.data.ChatDatabase
import box.tink.hybrid.data.LanSocketFactory
import box.tink.hybrid.data.ModelStore
import box.tink.hybrid.data.SecureSettingsStore
import box.tink.hybrid.mcp.McpClient
import box.tink.hybrid.mcp.McpHttp
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.OkHttpClient

class HybridApplication : Application() {
  lateinit var settingsStore: SecureSettingsStore
    private set
  lateinit var modelStore: ModelStore
    private set
  lateinit var database: ChatDatabase
    private set
  lateinit var liteRtBackend: LiteRtBackend
    private set
  lateinit var ollamaBackend: OllamaLanBackend
    private set
  lateinit var geminiBackend: GeminiBackend
    private set
  lateinit var openAiBackend: OpenAiCompatBackend
    private set
  lateinit var router: BackendRouter
    private set
  lateinit var mcpClient: McpClient
    private set
  private lateinit var httpClient: OkHttpClient
  private lateinit var lanHttpClient: OkHttpClient
  private lateinit var networkChecker: AndroidNetworkChecker

  override fun onCreate() {
    super.onCreate()
    settingsStore = SecureSettingsStore(this)
    val client = baseClient()
    httpClient = client
    val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val lanSockets = LanSocketFactory(connectivity)
    val lanClient =
      client.newBuilder()
        .socketFactory(lanSockets)
        .dns(
          object : Dns {
            override fun lookup(hostname: String) =
              lanSockets.lanNetwork()?.getAllByName(hostname)?.toList()
                ?: Dns.SYSTEM.lookup(hostname)
          },
        )
        .build()
    lanHttpClient = lanClient
    val network = AndroidNetworkChecker(this)
    networkChecker = network
    mcpClient =
      McpClient(
        client = McpHttp.derive(client),
        lanClient = McpHttp.derive(lanClient),
        network = network,
      )
    modelStore = ModelStore(this, client)
    database =
      Room.databaseBuilder(this, ChatDatabase::class.java, "tink-chat.db")
        .fallbackToDestructiveMigration(dropAllTables = true)
        .build()
    liteRtBackend = LiteRtBackend(this) { modelStore.currentModel()?.file?.absolutePath }
    ollamaBackend =
      OllamaLanBackend(
        host = { settingsStore.load().ollamaHost },
        model = { settingsStore.load().ollamaModel },
        network = network,
        client = client,
        lanClient = lanClient,
      )
    geminiBackend =
      GeminiBackend(
        apiKey = { settingsStore.load().geminiApiKey },
        network = network,
        client = client,
      )
    openAiBackend =
      OpenAiCompatBackend(
        baseUrl = { settingsStore.load().openAiBaseUrl },
        apiKey = { settingsStore.load().openAiApiKey },
        model = { settingsStore.load().openAiModel },
        network = network,
        client = client,
        lanClient = lanClient,
      )
    router =
      BackendRouter(
        mapOf(
          BackendId.ON_DEVICE to liteRtBackend,
          BackendId.OLLAMA_LAN to ollamaBackend,
          BackendId.GEMINI to geminiBackend,
          BackendId.OPENAI_COMPAT to openAiBackend,
        ),
      )
  }

  fun snapshotOpenAiBackend(settings: box.tink.hybrid.data.AppSettings): OpenAiCompatBackend =
    OpenAiCompatBackend(
      baseUrl = { settings.openAiBaseUrl },
      apiKey = { settings.openAiApiKey },
      model = { settings.openAiModel },
      network = networkChecker,
      client = httpClient,
      lanClient = lanHttpClient,
    )

  fun snapshotToolBackend(settings: box.tink.hybrid.data.AppSettings): box.tink.hybrid.backend.LlmBackend =
    snapshotChatBackend(settings)

  fun snapshotChatBackend(settings: box.tink.hybrid.data.AppSettings): box.tink.hybrid.backend.LlmBackend =
    when (settings.selectedBackend) {
      BackendId.OPENAI_COMPAT -> snapshotOpenAiBackend(settings)
      BackendId.GEMINI ->
        GeminiBackend(
          apiKey = { settings.geminiApiKey },
          network = networkChecker,
          client = httpClient,
        )
      BackendId.OLLAMA_LAN ->
        OllamaLanBackend(
          host = { settings.ollamaHost },
          model = { settings.ollamaModel },
          network = networkChecker,
          client = httpClient,
          lanClient = lanHttpClient,
        )
      BackendId.ON_DEVICE -> liteRtBackend
    }

  fun snapshotRouter(settings: box.tink.hybrid.data.AppSettings): BackendRouter =
    BackendRouter(mapOf(settings.selectedBackend to snapshotChatBackend(settings)))

  private fun baseClient(): OkHttpClient =
    OkHttpClient.Builder()
      .connectTimeout(30, TimeUnit.SECONDS)
      .readTimeout(0, TimeUnit.MILLISECONDS)
      .writeTimeout(30, TimeUnit.SECONDS)
      .addInterceptor(OriginHostInterceptor())
      .addNetworkInterceptor(RedirectPolicyInterceptor())
      .build()
}
