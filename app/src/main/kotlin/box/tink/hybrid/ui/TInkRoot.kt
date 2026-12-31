package box.tink.hybrid.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Alignment
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import box.tink.hybrid.HybridApplication
import box.tink.hybrid.backend.BackendId
import box.tink.hybrid.backend.ChatRole
import box.tink.hybrid.backend.LanHostPolicy
import box.tink.hybrid.backend.McpUrlResult
import box.tink.hybrid.data.ModelStore
import box.tink.hybrid.mcp.McpServerConfig
import box.tink.hybrid.mcp.ToolActivity
import box.tink.hybrid.mcp.ToolActivityStatus

private enum class Screen {
  CHAT,
  SETTINGS,
}

@Composable
fun TInkRoot(app: HybridApplication) {
  val viewModel: ChatViewModel = viewModel(factory = ChatViewModel.factory(app))
  val state by viewModel.state.collectAsStateWithLifecycle()
  var screen by remember { mutableStateOf(Screen.CHAT) }

  val picker =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      viewModel.importConsumed()
      if (uri != null) viewModel.importUri(uri)
    }

  LaunchedEffect(state.pendingImport) {
    if (state.pendingImport) {
      picker.launch(arrayOf("*/*"))
    }
  }

  when (screen) {
    Screen.CHAT ->
      ChatScreen(
        state = state,
        onDraftChange = viewModel::onDraftChange,
        onSend = viewModel::send,
        onCancel = viewModel::cancel,
        onClear = viewModel::clearHistory,
        onSelectBackend = viewModel::selectBackend,
        onSequentialRefine = viewModel::setSequentialRefineEnabled,
        onOpenSettings = { screen = Screen.SETTINGS },
      )
    Screen.SETTINGS ->
      SettingsScreen(
        state = state,
        onBack = { screen = Screen.CHAT },
        onUpdate = viewModel::updateSettings,
        onSelectBackend = viewModel::selectBackend,
        onSequentialRefine = viewModel::setSequentialRefineEnabled,
        onImport = viewModel::requestImport,
        onDownload = viewModel::requestDownload,
        onDeleteModels = viewModel::deleteModels,
        onCheckOllama = viewModel::checkOllama,
        onMcpToolsEnabled = viewModel::setMcpToolsEnabled,
        onAddMcpServer = viewModel::addMcpServer,
        onUpdateMcpServer = viewModel::updateMcpServer,
        onMcpHeaderDraft = viewModel::updateMcpHeaderDraft,
        onSaveMcpServer = viewModel::saveMcpServer,
        onRemoveMcpServer = viewModel::removeMcpServer,
        onCheckMcpServer = viewModel::requestMcpDiscover,
        onToggleMcpTool = viewModel::setMcpToolApproved,
      )
  }

  state.showSizeWarning?.let {
    AlertDialog(
      onDismissRequest = viewModel::dismissSizeWarning,
      title = { Text("Modellgröße") },
      text = { Text(ModelStore.SIZE_WARNING) },
      confirmButton = {
        TextButton(onClick = viewModel::confirmSizeWarning) { Text("Weiter") }
      },
      dismissButton = {
        TextButton(onClick = viewModel::dismissSizeWarning) { Text("Abbrechen") }
      },
    )
  }

  state.mcpConsentServerId?.let { serverId ->
    val server = state.mcp.servers.find { it.id == serverId }
    val resolved = server?.url?.let { LanHostPolicy.resolveMcp(it) }
    val endpoint = (resolved as? McpUrlResult.Ok)?.endpoint
    val target = endpoint?.url ?: server?.url.orEmpty()
    val cleartext = endpoint?.cleartextWarning == true
    AlertDialog(
      onDismissRequest = viewModel::dismissMcpConsent,
      title = { Text("MCP-Server verbinden") },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(
            "Die App sendet eine Anfrage an $target, um die Tool-Liste zu laden. Chat-Inhalte werden dabei nicht gesendet.",
          )
          if (cleartext) {
            Text(
              "Warnung: Diese LAN-Adresse verwendet unverschlüsseltes HTTP. Daten und Tokens können im lokalen Netz mitgelesen werden.",
              color = MaterialTheme.colorScheme.error,
            )
          }
        }
      },
      confirmButton = {
        TextButton(onClick = viewModel::confirmMcpConsent) { Text("Verbinden") }
      },
      dismissButton = {
        TextButton(onClick = viewModel::dismissMcpConsent) { Text("Abbrechen") }
      },
    )
  }

  state.pendingLlmPairingBackend?.let { backendName ->
    AlertDialog(
      onDismissRequest = viewModel::declineLlmPairing,
      title = { Text("MCP-Tools an Backend senden") },
      text = {
        Text(
          "Tool-Namen und Beschreibungen vom MCP-Server werden an $backendName gesendet. Tool-Ergebnisse gehen nach jedem Aufruf ebenfalls an dieses Backend. Es gibt keinen automatischen Wechsel zu einem anderen Backend.",
        )
      },
      confirmButton = {
        TextButton(onClick = viewModel::confirmLlmPairing) { Text("Zulassen") }
      },
      dismissButton = {
        TextButton(onClick = viewModel::declineLlmPairing) { Text("Ohne Tools fortfahren") }
      },
    )
  }

  state.pendingToolApproval?.let { pending ->
    AlertDialog(
      onDismissRequest = viewModel::declinePendingTool,
      title = { Text("Tool-Aufruf freigeben") },
      text = {
        Column(
          modifier = Modifier.verticalScroll(rememberScrollState()),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Text("Server: ${pending.serverName}")
          Text("Tool: ${pending.toolName}")
          Text("Backend für das Ergebnis: ${pending.backendName}")
          Text("Argumente:")
          Text(pending.argumentsJson, style = MaterialTheme.typography.bodySmall)
        }
      },
      confirmButton = {
        TextButton(onClick = viewModel::approvePendingTool) { Text("Ausführen") }
      },
      dismissButton = {
        TextButton(onClick = viewModel::declinePendingTool) { Text("Ablehnen") }
      },
    )
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatScreen(
  state: ChatUiState,
  onDraftChange: (String) -> Unit,
  onSend: () -> Unit,
  onCancel: () -> Unit,
  onClear: () -> Unit,
  onSelectBackend: (BackendId) -> Unit,
  onSequentialRefine: (Boolean) -> Unit,
  onOpenSettings: () -> Unit,
) {
  val listState = rememberLazyListState()
  val liveCount = if (state.liveAssistant != null) 1 else 0
  val activityCount = state.toolActivities.size
  val traceCount = if (state.sequentialTrace != null) 1 else 0
  LaunchedEffect(
    state.messages.size,
    state.messages.lastOrNull()?.content,
    state.liveAssistant?.content,
    activityCount,
    traceCount,
  ) {
    val total = state.messages.size + liveCount + activityCount + traceCount
    if (total > 0) {
      listState.animateScrollToItem(total - 1)
    }
  }
  Scaffold(
    topBar = {
      TopAppBar(
        title = { Text("T-ink") },
        actions = {
          TextButton(onClick = onClear) { Text("Leeren") }
          TextButton(onClick = onOpenSettings) { Text("Einstellungen") }
        },
      )
    },
  ) { padding ->
    Column(
      modifier =
        Modifier.fillMaxSize()
          .padding(padding)
          .imePadding()
          .padding(horizontal = 12.dp),
    ) {
      Text("Backend", style = MaterialTheme.typography.labelLarge)
      Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
      ) {
        BackendId.entries.forEach { id ->
          FilterChip(
            selected = state.settings.selectedBackend == id,
            onClick = { onSelectBackend(id) },
            label = { Text(id.displayName) },
          )
        }
      }
      Row(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
          Text("Gründlich / 3-Schritte-Modus", style = MaterialTheme.typography.labelLarge)
          Text(
            "Aus: eine Antwort. Ein: Entwurf, Kritik, Überarbeitung auf dem gewählten Backend.",
            style = MaterialTheme.typography.bodySmall,
          )
        }
        Switch(
          checked = state.settings.sequentialRefineEnabled,
          onCheckedChange = onSequentialRefine,
          enabled = !state.sending && !state.clearingHistory,
        )
      }
      state.notice?.let {
        Text(it, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp))
      }
      state.error?.let {
        Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
      }
      LazyColumn(
        state = listState,
        modifier = Modifier.weight(1f).fillMaxWidth(),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        items(state.messages, key = { it.id }) { message ->
          MessageBubble(message)
        }
        state.liveAssistant?.let { live ->
          if (state.messages.none { it.id == live.id }) {
            item(key = "live-${live.id}") {
              MessageBubble(live)
            }
          }
        }
        items(state.toolActivities, key = { it.id }) { activity ->
          ToolActivityCard(activity)
        }
        state.sequentialTrace?.let { trace ->
          item(key = "sequential-trace") {
            SequentialTraceCard(trace)
          }
        }
      }
      Row(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        OutlinedTextField(
          value = state.draft,
          onValueChange = onDraftChange,
          modifier = Modifier.weight(1f),
          label = { Text("Nachricht") },
          enabled = !state.sending && !state.clearingHistory,
        )
        Spacer(Modifier.width(8.dp))
        if (state.sending) {
          Button(onClick = onCancel) { Text("Abbrechen") }
        } else {
          Button(onClick = onSend, enabled = !state.clearingHistory) { Text("Senden") }
        }
      }
    }
  }
}

@Composable
private fun MessageBubble(message: UiMessage) {
  val title =
    when (message.role) {
      ChatRole.USER -> "Du"
      ChatRole.ASSISTANT -> message.backendName ?: "Assistent"
      ChatRole.SYSTEM -> "System"
      ChatRole.TOOL -> "Tool"
    }
  Column(modifier = Modifier.fillMaxWidth()) {
    Text(title, style = MaterialTheme.typography.labelMedium)
    Text(message.content.ifBlank { "…" }, style = MaterialTheme.typography.bodyLarge)
  }
}

@Composable
private fun SequentialTraceCard(trace: SequentialTrace) {
  var expanded by remember { mutableStateOf(false) }
  Card(modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded }) {
    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text("3-Schritte-Modus: Entwurf und Kritik", style = MaterialTheme.typography.labelLarge)
      Text(
        "Nur im Speicher. Nicht im Verlauf und nicht in späteren Anfragen.",
        style = MaterialTheme.typography.bodySmall,
      )
      if (expanded) {
        if (trace.draft.isNotBlank()) {
          Text("Entwurf:", style = MaterialTheme.typography.labelMedium)
          Text(trace.draft, style = MaterialTheme.typography.bodySmall)
        }
        if (trace.critique.isNotBlank()) {
          Text("Kritik:", style = MaterialTheme.typography.labelMedium)
          Text(trace.critique, style = MaterialTheme.typography.bodySmall)
        }
      } else {
        Text("Tippen zum Aufklappen", style = MaterialTheme.typography.bodySmall)
      }
    }
  }
}

@Composable
private fun ToolActivityCard(activity: ToolActivity) {
  var expanded by remember(activity.id) { mutableStateOf(false) }
  Card(modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded }) {
    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text("Tool: ${activity.toolName}", style = MaterialTheme.typography.labelLarge)
      Text("Server: ${activity.serverName}", style = MaterialTheme.typography.bodySmall)
      Text("Status: ${statusLabel(activity.status)}", style = MaterialTheme.typography.bodySmall)
      if (expanded) {
        Text("Argumente:", style = MaterialTheme.typography.labelMedium)
        Text(activity.argumentsJson, style = MaterialTheme.typography.bodySmall)
        activity.resultPreview?.takeIf { it.isNotBlank() }?.let { preview ->
          Text("Ergebnis:", style = MaterialTheme.typography.labelMedium)
          Text(preview, style = MaterialTheme.typography.bodySmall)
        }
      } else {
        Text("Tippen zum Aufklappen", style = MaterialTheme.typography.bodySmall)
      }
    }
  }
}

private fun statusLabel(status: ToolActivityStatus): String =
  when (status) {
    ToolActivityStatus.WAITING -> "wartet auf Freigabe"
    ToolActivityStatus.APPROVED -> "freigegeben"
    ToolActivityStatus.RUNNING -> "läuft"
    ToolActivityStatus.FAILED -> "fehlgeschlagen"
    ToolActivityStatus.CANCELLED -> "abgebrochen"
    ToolActivityStatus.DECLINED -> "abgelehnt"
    ToolActivityStatus.DONE -> "fertig"
  }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(
  state: ChatUiState,
  onBack: () -> Unit,
  onUpdate: ((box.tink.hybrid.data.AppSettings) -> box.tink.hybrid.data.AppSettings) -> Unit,
  onSelectBackend: (BackendId) -> Unit,
  onSequentialRefine: (Boolean) -> Unit,
  onImport: () -> Unit,
  onDownload: () -> Unit,
  onDeleteModels: () -> Unit,
  onCheckOllama: () -> Unit,
  onMcpToolsEnabled: (Boolean) -> Unit,
  onAddMcpServer: () -> Unit,
  onUpdateMcpServer: (String, (McpServerConfig) -> McpServerConfig) -> Unit,
  onMcpHeaderDraft: (String, String) -> Unit,
  onSaveMcpServer: (String) -> Boolean,
  onRemoveMcpServer: (String) -> Unit,
  onCheckMcpServer: (String) -> Unit,
  onToggleMcpTool: (String, String, Boolean) -> Unit,
) {
  Scaffold(
    topBar = {
      TopAppBar(
        title = { Text("Einstellungen") },
        navigationIcon = { TextButton(onClick = onBack) { Text("Zurück") } },
      )
    },
  ) { padding ->
    Column(
      modifier =
        Modifier.fillMaxSize()
          .padding(padding)
          .padding(16.dp)
          .verticalScroll(rememberScrollState()),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text("Backend", style = MaterialTheme.typography.titleMedium)
      BackendId.entries.forEach { id ->
        FilterChip(
          selected = state.settings.selectedBackend == id,
          onClick = { onSelectBackend(id) },
          label = { Text(id.displayName) },
        )
      }

      Text("Antwortqualität", style = MaterialTheme.typography.titleMedium)
      Text(
        "Standardmäßig aus. Der 3-Schritte-Modus erzeugt Entwurf, Kritik und eine Überarbeitung auf genau dem gewählten Backend. MCP-Tools und dieser Modus schließen sich für einen Durchlauf aus: bei beiden Schaltern gilt der 3-Schritte-Modus ohne Tool-Aufrufe.",
        style = MaterialTheme.typography.bodySmall,
      )
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text("Gründlich / 3-Schritte-Modus")
        Switch(
          checked = state.settings.sequentialRefineEnabled,
          onCheckedChange = onSequentialRefine,
          enabled = !state.sending && !state.clearingHistory,
        )
      }

      Text("On-Device (LiteRT-LM)", style = MaterialTheme.typography.titleMedium)
      Text(ModelStore.SIZE_WARNING, style = MaterialTheme.typography.bodySmall)
      if (state.models.isEmpty()) {
        Text("Kein Modell im App-Speicher.")
      } else {
        state.models.forEach { model ->
          Text("${model.file.name} (${formatSize(model.sizeBytes)})")
        }
      }
      OutlinedTextField(
        value = state.settings.downloadUrl,
        onValueChange = { value -> onUpdate { it.copy(downloadUrl = value) } },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("HTTPS-Download-URL") },
      )
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val modelActionsEnabled = !state.sending && !state.downloading
        Button(onClick = onImport, enabled = modelActionsEnabled) { Text("Importieren") }
        Button(onClick = onDownload, enabled = modelActionsEnabled) { Text("Herunterladen") }
        OutlinedButton(onClick = onDeleteModels, enabled = modelActionsEnabled && state.models.isNotEmpty()) {
          Text("Löschen")
        }
      }
      if (state.downloading) {
        val total = state.downloadTotal
        if (total != null && total > 0) {
          LinearProgressIndicator(
            progress = { ((state.downloadBytes ?: 0L).toFloat() / total.toFloat()).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
          )
        } else {
          LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Text("${formatSize(state.downloadBytes ?: 0L)} geladen")
      }

      Text("Ollama-LAN", style = MaterialTheme.typography.titleMedium)
      OutlinedTextField(
        value = state.settings.ollamaHost,
        onValueChange = { value -> onUpdate { it.copy(ollamaHost = value) } },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("Ollama-Host") },
        placeholder = { Text("192.168.1.10:11434") },
      )
      Button(onClick = onCheckOllama) { Text("Host prüfen") }
      state.ollamaStatus?.let { Text(it) }
      if (state.ollamaModels.isNotEmpty()) {
        var expanded by remember { mutableStateOf(false) }
        ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
          OutlinedTextField(
            value = state.settings.ollamaModel,
            onValueChange = {},
            readOnly = true,
            modifier = Modifier.menuAnchor().fillMaxWidth(),
            label = { Text("Ollama-Modell") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
          )
          ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            state.ollamaModels.forEach { name ->
              DropdownMenuItem(
                text = { Text(name) },
                onClick = {
                  onUpdate { it.copy(ollamaModel = name) }
                  expanded = false
                },
              )
            }
          }
        }
      } else {
        OutlinedTextField(
          value = state.settings.ollamaModel,
          onValueChange = { value -> onUpdate { it.copy(ollamaModel = value) } },
          modifier = Modifier.fillMaxWidth(),
          label = { Text("Ollama-Modell") },
        )
      }

      Text("Gemini", style = MaterialTheme.typography.titleMedium)
      OutlinedTextField(
        value = state.settings.geminiApiKey,
        onValueChange = { value -> onUpdate { it.copy(geminiApiKey = value) } },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("Gemini-API-Key") },
        visualTransformation = PasswordVisualTransformation(),
      )
      Text("Modell: gemini-3.8-flash", style = MaterialTheme.typography.bodySmall)

      Text("OpenAI-kompatibel", style = MaterialTheme.typography.titleMedium)
      OutlinedTextField(
        value = state.settings.openAiBaseUrl,
        onValueChange = { value -> onUpdate { it.copy(openAiBaseUrl = value) } },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("OpenAI-Base-URL") },
        placeholder = { Text("https://api.openai.com/v1") },
      )
      OutlinedTextField(
        value = state.settings.openAiApiKey,
        onValueChange = { value -> onUpdate { it.copy(openAiApiKey = value) } },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("OpenAI-API-Key") },
        visualTransformation = PasswordVisualTransformation(),
      )
      OutlinedTextField(
        value = state.settings.openAiModel,
        onValueChange = { value -> onUpdate { it.copy(openAiModel = value) } },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("OpenAI-Modell") },
      )

      McpSettingsSection(
        state = state,
        onMcpToolsEnabled = onMcpToolsEnabled,
        onAddMcpServer = onAddMcpServer,
        onUpdateMcpServer = onUpdateMcpServer,
        onMcpHeaderDraft = onMcpHeaderDraft,
        onSaveMcpServer = onSaveMcpServer,
        onRemoveMcpServer = onRemoveMcpServer,
        onCheckMcpServer = onCheckMcpServer,
        onToggleMcpTool = onToggleMcpTool,
      )

      Spacer(Modifier.height(24.dp))
      Text(
        "Schlüssel liegen nur verschlüsselt auf dem Gerät. Es gibt keinen automatischen Wechsel vom lokalen Backend in die Cloud.",
        style = MaterialTheme.typography.bodySmall,
      )
    }
  }
}

@Composable
private fun McpSettingsSection(
  state: ChatUiState,
  onMcpToolsEnabled: (Boolean) -> Unit,
  onAddMcpServer: () -> Unit,
  onUpdateMcpServer: (String, (McpServerConfig) -> McpServerConfig) -> Unit,
  onMcpHeaderDraft: (String, String) -> Unit,
  onSaveMcpServer: (String) -> Boolean,
  onRemoveMcpServer: (String) -> Unit,
  onCheckMcpServer: (String) -> Unit,
  onToggleMcpTool: (String, String, Boolean) -> Unit,
) {
  Text("MCP-Tools", style = MaterialTheme.typography.titleMedium)
  Text(
    "Standardmäßig aus. Freigegebene Nur-lesen-Tools können OpenAI-kompatibel, Gemini und Ollama-LAN im Chat vorschlagen. Jeder Aufruf braucht eine eigene Bestätigung. On-Device bleibt ohne Tool-Aufrufe.",
    style = MaterialTheme.typography.bodySmall,
  )
  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Text("MCP-Tools verwenden")
    Switch(checked = state.mcp.toolsEnabled, onCheckedChange = onMcpToolsEnabled)
  }
  if (state.mcp.servers.isEmpty()) {
    Text("Kein MCP-Server konfiguriert.")
  }
  state.mcp.servers.forEach { server ->
    McpServerEditor(
      server = server,
      headerDraft = state.mcpHeaderDrafts[server.id] ?: "",
      tools = state.mcpTools[server.id].orEmpty(),
      invalidated = state.mcpInvalidated[server.id].orEmpty(),
      discovering = state.mcpDiscovering,
      onUpdate = { transform -> onUpdateMcpServer(server.id, transform) },
      onHeaderDraft = { value -> onMcpHeaderDraft(server.id, value) },
      onSave = { onSaveMcpServer(server.id) },
      onRemove = { onRemoveMcpServer(server.id) },
      onCheck = { onCheckMcpServer(server.id) },
      onToggleTool = { name, approved -> onToggleMcpTool(server.id, name, approved) },
    )
  }
  OutlinedButton(onClick = onAddMcpServer) { Text("MCP-Server hinzufügen") }
  state.mcpStatus?.let { Text(it) }
}

@Composable
private fun McpServerEditor(
  server: McpServerConfig,
  headerDraft: String,
  tools: List<box.tink.hybrid.mcp.DiscoveredMcpTool>,
  invalidated: List<String>,
  discovering: Boolean,
  onUpdate: ((McpServerConfig) -> McpServerConfig) -> Unit,
  onHeaderDraft: (String) -> Unit,
  onSave: () -> Unit,
  onRemove: () -> Unit,
  onCheck: () -> Unit,
  onToggleTool: (String, Boolean) -> Unit,
) {
  val resolved = if (server.url.isBlank()) null else LanHostPolicy.resolveMcp(server.url)
  val endpoint = (resolved as? McpUrlResult.Ok)?.endpoint
  Text(server.displayName.ifBlank { "MCP-Server" }, style = MaterialTheme.typography.titleSmall)
  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Text("Server aktiv")
    Switch(
      checked = server.enabled,
      onCheckedChange = { enabled -> onUpdate { it.copy(enabled = enabled) } },
      enabled = !discovering,
    )
  }
  OutlinedTextField(
    value = server.displayName,
    onValueChange = { value -> onUpdate { it.copy(displayName = value) } },
    modifier = Modifier.fillMaxWidth(),
    label = { Text("Anzeigename") },
    enabled = !discovering,
  )
  OutlinedTextField(
    value = server.url,
    onValueChange = { value -> onUpdate { it.copy(url = value) } },
    modifier = Modifier.fillMaxWidth(),
    label = { Text("MCP-Server-URL") },
    placeholder = { Text("https://mcp.example.com/mcp") },
    enabled = !discovering,
  )
  if (endpoint?.cleartextWarning == true) {
    Text(
      "Warnung: Cleartext-HTTP ist nur im LAN erlaubt. Die Verbindung ist unverschlüsselt.",
      color = MaterialTheme.colorScheme.error,
      style = MaterialTheme.typography.bodySmall,
    )
  }
  if (resolved is McpUrlResult.Rejected && server.url.isNotBlank()) {
    Text(resolved.reason, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
  }
  OutlinedTextField(
    value = server.bearerToken,
    onValueChange = { value -> onUpdate { it.copy(bearerToken = value) } },
    modifier = Modifier.fillMaxWidth(),
    label = { Text("Bearer-Token (optional)") },
    visualTransformation = PasswordVisualTransformation(),
    enabled = !discovering,
  )
  OutlinedTextField(
    value = headerDraft,
    onValueChange = onHeaderDraft,
    modifier = Modifier.fillMaxWidth(),
    label = { Text("Zusätzliche Header") },
    placeholder = { Text("X-Api-Key: …") },
    visualTransformation = PasswordVisualTransformation(),
    enabled = !discovering,
  )
  Text(
    "Speichern baut keine Verbindung auf. Token und Header bleiben verschlüsselt und werden nicht angezeigt.",
    style = MaterialTheme.typography.bodySmall,
  )
  Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    Button(onClick = onSave, enabled = !discovering) { Text("Speichern") }
    Button(onClick = onCheck, enabled = !discovering && server.url.isNotBlank()) {
      Text("Server prüfen / Tools laden")
    }
    OutlinedButton(onClick = onRemove, enabled = !discovering) { Text("Entfernen") }
  }
  if (invalidated.isNotEmpty()) {
    Text(
      "Zuvor freigegebene Tools wurden deaktiviert, weil sich die Tool-Definition geändert hat: ${invalidated.joinToString()}. Bitte erneut prüfen und freigeben.",
      color = MaterialTheme.colorScheme.error,
      style = MaterialTheme.typography.bodySmall,
    )
  }
  if (tools.isNotEmpty()) {
    Text("Gefundene Tools", style = MaterialTheme.typography.titleSmall)
    Text(
      "Nur Tools mit readOnlyHint und ohne destructiveHint können freigegeben werden. Alle Tools sind zunächst deaktiviert.",
      style = MaterialTheme.typography.bodySmall,
    )
    tools.forEach { discovered ->
      val enabled = discovered.eligible
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Checkbox(
          checked = discovered.approved,
          onCheckedChange = { checked -> onToggleTool(discovered.tool.name, checked) },
          enabled = enabled && !discovering,
        )
        Column(modifier = Modifier.weight(1f)) {
          Text(discovered.tool.name)
          discovered.tool.description?.takeIf { it.isNotBlank() }?.let {
            Text(it, style = MaterialTheme.typography.bodySmall)
          }
          Text(
            when {
              discovered.invalidated -> "Deaktiviert: Tool-Definition hat sich geändert."
              discovered.eligible -> "Nur-lesen, Freigabe möglich."
              discovered.tool.annotations.destructiveHint == true -> "Nicht zulässig: destructiveHint."
              else -> "Nicht zulässig: kein readOnlyHint."
            },
            style = MaterialTheme.typography.bodySmall,
            color =
              if (discovered.eligible) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
          )
        }
      }
    }
  }
}

private fun formatSize(bytes: Long): String {
  if (bytes < 1024) return "$bytes B"
  val kb = bytes / 1024.0
  if (kb < 1024) return "%.1f KB".format(kb)
  val mb = kb / 1024.0
  if (mb < 1024) return "%.1f MB".format(mb)
  return "%.2f GB".format(mb / 1024.0)
}
