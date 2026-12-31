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
  lateinit var router: BackendRouter
    private set

  override fun onCreate() {
    super.onCreate()
    settingsStore = SecureSettingsStore(this)
    val client = baseClient()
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
    modelStore = ModelStore(this, client)
    database =
      Room.databaseBuilder(this, ChatDatabase::class.java, "tink-chat.db")
        .fallbackToDestructiveMigration(dropAllTables = true)
        .build()
    val network = AndroidNetworkChecker(this)
    liteRtBackend = LiteRtBackend(this) { modelStore.currentModel()?.file?.absolutePath }
    ollamaBackend =
      OllamaLanBackend(
        host = { settingsStore.load().ollamaHost },
        model = { settingsStore.load().ollamaModel },
        network = network,
        client = client,
        lanClient = lanClient,
      )
    val gemini =
      GeminiBackend(
        apiKey = { settingsStore.load().geminiApiKey },
        network = network,
        client = client,
      )
    val openAi =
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
          BackendId.GEMINI to gemini,
          BackendId.OPENAI_COMPAT to openAi,
        ),
      )
  }

  private fun baseClient(): OkHttpClient =
    OkHttpClient.Builder()
      .connectTimeout(30, TimeUnit.SECONDS)
      .readTimeout(0, TimeUnit.MILLISECONDS)
      .writeTimeout(30, TimeUnit.SECONDS)
      .addInterceptor(OriginHostInterceptor())
      .addNetworkInterceptor(RedirectPolicyInterceptor())
      .build()
}
