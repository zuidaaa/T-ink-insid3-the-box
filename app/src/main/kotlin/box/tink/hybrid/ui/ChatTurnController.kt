package box.tink.hybrid.ui

import box.tink.hybrid.backend.BackendId
import box.tink.hybrid.backend.BackendRouter
import box.tink.hybrid.backend.ChatEvent
import box.tink.hybrid.backend.ChatMessage
import box.tink.hybrid.backend.ChatRole
import box.tink.hybrid.backend.SequentialRefineCallbacks
import box.tink.hybrid.backend.SequentialRefineRunner
import box.tink.hybrid.backend.SequentialStage
import box.tink.hybrid.data.MessageEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect

data class SequentialTrace(
  val draft: String,
  val critique: String,
)

interface ChatTurnCallbacks {
  fun isCurrent(generation: Int): Boolean

  suspend fun onNotice(text: String)

  suspend fun onError(text: String)

  suspend fun onLiveAssistant(id: String, content: String, backendName: String)

  suspend fun onClearLiveAssistant()

  suspend fun onSequentialTrace(trace: SequentialTrace?)
}

/**
 * Shared send path for plain chat and the 3-step sequential mode.
 * Sequential turns persist only the final revised assistant answer.
 */
class ChatTurnController(
  private val store: ChatMessageStore,
  private val sequentialTimeoutMs: Long = SequentialRefineRunner.OVERALL_TIMEOUT_MS,
  private val onStopBackend: () -> Unit = {},
) {
  suspend fun runPlainTurn(
    router: BackendRouter,
    backendId: BackendId,
    assistantId: String,
    now: Long,
    generation: Int,
    callbacks: ChatTurnCallbacks,
  ) {
    store.insert(
      MessageEntity(
        assistantId,
        ChatRole.ASSISTANT.name,
        "",
        backendId.displayName,
        now + 1,
      ),
    )
    val history =
      ChatHistory.forRequest(
        store.getAll()
          .filter { it.id != assistantId }
          .map { ChatMessage(ChatRole.valueOf(it.role), it.content) },
      )
    val assembled = StringBuilder()
    try {
      router.streamChat(backendId, history).collect { event ->
        if (!callbacks.isCurrent(generation)) return@collect
        when (event) {
          is ChatEvent.Token -> {
            assembled.append(event.text)
            store.updateContent(assistantId, assembled.toString())
          }
          is ChatEvent.Notice -> callbacks.onNotice(event.text)
          is ChatEvent.Completed -> Unit
          is ChatEvent.ToolCalls ->
            callbacks.onError("Backend ${backendId.displayName} hat unerwartete Tool-Aufrufe geliefert.")
          is ChatEvent.Error -> {
            callbacks.onError(event.message)
            if (assembled.isEmpty()) {
              store.deleteById(assistantId)
            }
          }
        }
      }
      if (assembled.isEmpty()) {
        store.deleteById(assistantId)
      }
    } catch (e: CancellationException) {
      if (assembled.isEmpty()) {
        store.deleteById(assistantId)
      }
      throw e
    } catch (e: Exception) {
      callbacks.onError(e.message ?: "Unbekannter Fehler")
      if (assembled.isEmpty()) {
        store.deleteById(assistantId)
      }
    }
  }

  suspend fun runSequentialTurn(
    router: BackendRouter,
    backendId: BackendId,
    userPrompt: String,
    assistantId: String,
    now: Long,
    generation: Int,
    mcpPausedNotice: String?,
    callbacks: ChatTurnCallbacks,
  ) {
    val history =
      ChatHistory.forRequest(
        store.getAll().map { ChatMessage(ChatRole.valueOf(it.role), it.content) },
      )
    val assembled = StringBuilder()
    var draft = ""
    var critique = ""
    callbacks.onSequentialTrace(null)
    if (mcpPausedNotice != null && callbacks.isCurrent(generation)) {
      callbacks.onNotice(mcpPausedNotice)
    }
    val runner =
      SequentialRefineRunner(router, backendId, sequentialTimeoutMs) {
        if (callbacks.isCurrent(generation)) {
          onStopBackend()
        }
      }
    try {
      val result =
        runner.run(
          history = history,
          userPrompt = userPrompt,
          callbacks =
            object : SequentialRefineCallbacks {
              override suspend fun onStage(stage: SequentialStage) {
                if (!callbacks.isCurrent(generation)) return
                val notice =
                  if (stage == SequentialStage.DRAFT && mcpPausedNotice != null) {
                    "$mcpPausedNotice ${stage.notice()}"
                  } else {
                    stage.notice()
                  }
                callbacks.onNotice(notice)
              }

              override suspend fun onBackendNotice(text: String) {
                if (!callbacks.isCurrent(generation)) return
                callbacks.onNotice(text)
              }

              override suspend fun onDraftReady(draftText: String) {
                draft = draftText
                if (!callbacks.isCurrent(generation)) return
                callbacks.onSequentialTrace(SequentialTrace(draft, critique))
              }

              override suspend fun onCritiqueReady(critiqueText: String) {
                critique = critiqueText
                if (!callbacks.isCurrent(generation)) return
                callbacks.onSequentialTrace(SequentialTrace(draft, critique))
              }

              override suspend fun onRevisionToken(text: String) {
                if (!callbacks.isCurrent(generation)) return
                assembled.append(text)
                callbacks.onLiveAssistant(assistantId, assembled.toString(), backendId.displayName)
              }
            },
        )
      if (!callbacks.isCurrent(generation)) return
      callbacks.onClearLiveAssistant()
      if (result.draft.isNotBlank() || result.critique.isNotBlank()) {
        callbacks.onSequentialTrace(SequentialTrace(result.draft, result.critique))
      }
      if (result.error != null) {
        callbacks.onError(result.error)
        return
      }
      val finalText = result.finalText.trim()
      if (finalText.isNotEmpty()) {
        if (!callbacks.isCurrent(generation)) return
        store.insert(
          MessageEntity(
            assistantId,
            ChatRole.ASSISTANT.name,
            finalText,
            backendId.displayName,
            now + 1,
          ),
        )
        if (!callbacks.isCurrent(generation)) {
          store.deleteById(assistantId)
        }
      }
    } catch (e: CancellationException) {
      if (callbacks.isCurrent(generation)) {
        callbacks.onClearLiveAssistant()
      }
      throw e
    }
  }
}
