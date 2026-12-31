package box.tink.hybrid.backend

object BackendPreconditions {
  const val MISSING_NETWORK = "Kein Netz verfügbar. Das gewählte Backend bleibt aktiv, es gibt keinen automatischen Wechsel."
  const val MISSING_GEMINI_KEY = "Gemini-API-Key fehlt. Bitte in den Einstellungen eintragen."
  const val MISSING_OPENAI_KEY = "OpenAI-API-Key fehlt. Bitte in den Einstellungen eintragen."
  const val MISSING_OPENAI_BASE = "OpenAI-Base-URL fehlt. Bitte in den Einstellungen eintragen."
  const val MISSING_OPENAI_MODEL = "OpenAI-Modellname fehlt. Bitte in den Einstellungen eintragen."
  const val MISSING_OLLAMA_HOST = "Ollama-Host fehlt. Bitte in den Einstellungen eintragen."
  const val MISSING_OLLAMA_MODEL = "Ollama-Modell fehlt. Bitte Host prüfen und ein Modell wählen."
  const val MISSING_ON_DEVICE_MODEL =
    "Kein On-Device-Modell vorhanden. Bitte eine .litertlm-Datei importieren oder herunterladen."

  fun gemini(apiKey: String, online: Boolean): ChatEvent.Error? {
    if (apiKey.isBlank()) return ChatEvent.Error(MISSING_GEMINI_KEY)
    if (!online) return ChatEvent.Error(MISSING_NETWORK)
    return null
  }

  fun openAi(
    baseUrl: String,
    apiKey: String,
    model: String,
    online: Boolean,
    localEndpoint: Boolean = false,
  ): ChatEvent.Error? {
    if (baseUrl.isBlank()) return ChatEvent.Error(MISSING_OPENAI_BASE)
    if (apiKey.isBlank()) return ChatEvent.Error(MISSING_OPENAI_KEY)
    if (model.isBlank()) return ChatEvent.Error(MISSING_OPENAI_MODEL)
    if (!online && !localEndpoint) return ChatEvent.Error(MISSING_NETWORK)
    return null
  }

  fun ollama(host: String, model: String, online: Boolean, localEndpoint: Boolean): ChatEvent.Error? {
    if (host.isBlank()) return ChatEvent.Error(MISSING_OLLAMA_HOST)
    if (model.isBlank()) return ChatEvent.Error(MISSING_OLLAMA_MODEL)
    if (!online && !localEndpoint) return ChatEvent.Error(MISSING_NETWORK)
    return null
  }

  fun onDevice(modelPresent: Boolean): ChatEvent.Error? {
    if (!modelPresent) return ChatEvent.Error(MISSING_ON_DEVICE_MODEL)
    return null
  }
}
