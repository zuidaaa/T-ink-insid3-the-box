package box.tink.hybrid.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import box.tink.hybrid.data.ModelStore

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
        onOpenSettings = { screen = Screen.SETTINGS },
      )
    Screen.SETTINGS ->
      SettingsScreen(
        state = state,
        onBack = { screen = Screen.CHAT },
        onUpdate = viewModel::updateSettings,
        onSelectBackend = viewModel::selectBackend,
        onImport = viewModel::requestImport,
        onDownload = viewModel::requestDownload,
        onDeleteModels = viewModel::deleteModels,
        onCheckOllama = viewModel::checkOllama,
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
  onOpenSettings: () -> Unit,
) {
  val listState = rememberLazyListState()
  LaunchedEffect(state.messages.size, state.messages.lastOrNull()?.content) {
    if (state.messages.isNotEmpty()) {
      listState.animateScrollToItem(state.messages.lastIndex)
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
      }
      Row(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        OutlinedTextField(
          value = state.draft,
          onValueChange = onDraftChange,
          modifier = Modifier.weight(1f),
          label = { Text("Nachricht") },
          enabled = !state.sending,
        )
        Spacer(Modifier.width(8.dp))
        if (state.sending) {
          Button(onClick = onCancel) { Text("Abbrechen") }
        } else {
          Button(onClick = onSend) { Text("Senden") }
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
    }
  Column(modifier = Modifier.fillMaxWidth()) {
    Text(title, style = MaterialTheme.typography.labelMedium)
    Text(message.content.ifBlank { "…" }, style = MaterialTheme.typography.bodyLarge)
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(
  state: ChatUiState,
  onBack: () -> Unit,
  onUpdate: ((box.tink.hybrid.data.AppSettings) -> box.tink.hybrid.data.AppSettings) -> Unit,
  onSelectBackend: (BackendId) -> Unit,
  onImport: () -> Unit,
  onDownload: () -> Unit,
  onDeleteModels: () -> Unit,
  onCheckOllama: () -> Unit,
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
        val modelActionsEnabled = !state.sending && state.downloadBytes == null
        Button(onClick = onImport, enabled = modelActionsEnabled) { Text("Importieren") }
        Button(onClick = onDownload, enabled = modelActionsEnabled) { Text("Herunterladen") }
        OutlinedButton(onClick = onDeleteModels, enabled = modelActionsEnabled && state.models.isNotEmpty()) {
          Text("Löschen")
        }
      }
      if (state.downloadBytes != null) {
        val total = state.downloadTotal
        if (total != null && total > 0) {
          LinearProgressIndicator(
            progress = { (state.downloadBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
          )
        } else {
          LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Text("${formatSize(state.downloadBytes)} geladen")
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
      Spacer(Modifier.height(24.dp))
      Text(
        "Schlüssel liegen nur verschlüsselt auf dem Gerät. Es gibt keinen automatischen Wechsel vom lokalen Backend in die Cloud.",
        style = MaterialTheme.typography.bodySmall,
      )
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
