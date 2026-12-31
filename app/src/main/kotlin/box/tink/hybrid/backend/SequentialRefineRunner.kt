package box.tink.hybrid.backend

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withTimeout

enum class SequentialStage(val index: Int, val label: String) {
  DRAFT(1, "Entwurf"),
  CRITIQUE(2, "Kritik"),
  REVISE(3, "Überarbeitung"),
  ;

  fun notice(): String = "Schritt $index/3: $label …"
}

object SequentialPrompts {
  const val DRAFT =
    "Du bist ein hilfreicher Assistent. Beantworte die Nutzerfrage klar und vollständig. Das ist der Entwurf."

  const val CRITIQUE =
    "Du prüfst einen Entwurf. Finde konkrete Lücken, sachliche Fehler, fehlende Schritte und unklare Stellen. Schreibe eine knappe Kritik in Stichpunkten. Wiederhole den Entwurf nicht und schreibe keine neue Endantwort."

  const val REVISE =
    "Du überarbeitest einen Entwurf anhand der Kritik. Schreibe die verbesserte endgültige Antwort an den Nutzer. Erwähne weder den Entwurf noch die Kritik."

  const val CRITIQUE_REQUEST =
    "Prüfe den Entwurf. Nenne konkrete Lücken, Fehler und Verbesserungen. Antworte nur mit der Kritik."

  fun reviseRequest(critique: String): String =
    "Kritik:\n$critique\n\nSchreibe die überarbeitete endgültige Antwort. Nur die Antwort, ohne Meta-Kommentar."
}

object SequentialContext {
  const val MAX_HISTORY_MESSAGES = 8
  const val MAX_MESSAGE_CHARS = 1_500
  const val MAX_PROMPT_CHARS = 2_000
  const val MAX_DRAFT_CHARS = 4_000
  const val MAX_CRITIQUE_CHARS = 2_000

  fun clip(text: String, maxChars: Int): String {
    val trimmed = text.trim()
    if (trimmed.length <= maxChars) return trimmed
    return trimmed.take(maxChars).trimEnd() + " …"
  }

  fun includeInRequest(role: ChatRole, content: String): Boolean {
    if (role == ChatRole.TOOL) return false
    if (role != ChatRole.ASSISTANT) return content.isNotBlank()
    val trimmed = content.trim()
    if (trimmed.isEmpty()) return false
    if (trimmed == "(abgebrochen)") return false
    return true
  }

  /**
   * Same alternation rules as the chat request builder, then a hard cap so
   * on-device RAM stays predictable.
   */
  fun boundDraftHistory(messages: List<ChatMessage>): List<ChatMessage> {
    val kept = messages.filter { includeInRequest(it.role, it.content) }
    val alternating = mutableListOf<ChatMessage>()
    var pendingUser: ChatMessage? = null
    for (message in kept) {
      when (message.role) {
        ChatRole.USER -> pendingUser = message
        ChatRole.ASSISTANT -> {
          val user = pendingUser
          if (user != null) {
            alternating += user
            alternating += message
            pendingUser = null
          }
        }
        ChatRole.SYSTEM -> alternating += message
        ChatRole.TOOL -> Unit
      }
    }
    pendingUser?.let { alternating += it }
    var sliced =
      if (alternating.size <= MAX_HISTORY_MESSAGES) alternating else alternating.takeLast(MAX_HISTORY_MESSAGES)
    while (sliced.isNotEmpty() && sliced.first().role == ChatRole.ASSISTANT) {
      sliced = sliced.drop(1)
    }
    return sliced.mapIndexed { index, message ->
      val limit =
        if (index == sliced.lastIndex && message.role == ChatRole.USER) {
          MAX_PROMPT_CHARS
        } else {
          MAX_MESSAGE_CHARS
        }
      message.copy(content = clip(message.content, limit), toolCalls = emptyList())
    }
  }

  fun draftMessages(history: List<ChatMessage>): List<ChatMessage> =
    listOf(ChatMessage(ChatRole.SYSTEM, SequentialPrompts.DRAFT)) + boundDraftHistory(history)

  fun critiqueMessages(userPrompt: String, draft: String): List<ChatMessage> =
    listOf(
      ChatMessage(ChatRole.SYSTEM, SequentialPrompts.CRITIQUE),
      ChatMessage(ChatRole.USER, clip(userPrompt, MAX_PROMPT_CHARS)),
      ChatMessage(ChatRole.ASSISTANT, clip(draft, MAX_DRAFT_CHARS)),
      ChatMessage(ChatRole.USER, SequentialPrompts.CRITIQUE_REQUEST),
    )

  fun reviseMessages(userPrompt: String, draft: String, critique: String): List<ChatMessage> =
    listOf(
      ChatMessage(ChatRole.SYSTEM, SequentialPrompts.REVISE),
      ChatMessage(ChatRole.USER, clip(userPrompt, MAX_PROMPT_CHARS)),
      ChatMessage(ChatRole.ASSISTANT, clip(draft, MAX_DRAFT_CHARS)),
      ChatMessage(ChatRole.USER, SequentialPrompts.reviseRequest(clip(critique, MAX_CRITIQUE_CHARS))),
    )
}

data class SequentialRefineResult(
  val finalText: String,
  val draft: String,
  val critique: String,
  val error: String? = null,
  val timedOut: Boolean = false,
  val failedStage: SequentialStage? = null,
)

interface SequentialRefineCallbacks {
  suspend fun onStage(stage: SequentialStage)

  suspend fun onBackendNotice(text: String)

  suspend fun onDraftReady(draft: String)

  suspend fun onCritiqueReady(critique: String)

  suspend fun onRevisionToken(text: String)
}

/**
 * Fixed Draft → Critique → Revise pipeline. Every stage uses [router] with the
 * backend captured at send time. Failures stop immediately; there is no fallback.
 */
class SequentialRefineRunner(
  private val router: BackendRouter,
  private val backendId: BackendId,
  private val timeoutMs: Long = OVERALL_TIMEOUT_MS,
  private val onStopBackend: () -> Unit = {},
) {
  suspend fun run(
    history: List<ChatMessage>,
    userPrompt: String,
    callbacks: SequentialRefineCallbacks,
  ): SequentialRefineResult {
    var draft = ""
    var critique = ""
    return try {
      withTimeout(timeoutMs) {
        draft = collectStage(SequentialStage.DRAFT, SequentialContext.draftMessages(history), streamTokens = false, callbacks)
        callbacks.onDraftReady(draft)
        currentCoroutineContext().ensureActive()
        critique =
          collectStage(
            SequentialStage.CRITIQUE,
            SequentialContext.critiqueMessages(userPrompt, draft),
            streamTokens = false,
            callbacks,
          )
        callbacks.onCritiqueReady(critique)
        currentCoroutineContext().ensureActive()
        val revised =
          collectStage(
            SequentialStage.REVISE,
            SequentialContext.reviseMessages(userPrompt, draft, critique),
            streamTokens = true,
            callbacks,
          )
        SequentialRefineResult(finalText = revised, draft = draft, critique = critique)
      }
    } catch (e: TimeoutCancellationException) {
      onStopBackend()
      SequentialRefineResult(
        finalText = "",
        draft = draft,
        critique = critique,
        error = TIMEOUT_MESSAGE,
        timedOut = true,
      )
    } catch (e: SequentialStageException) {
      SequentialRefineResult(
        finalText = "",
        draft = draft,
        critique = critique,
        error = e.message,
        failedStage = e.stage,
      )
    } catch (e: CancellationException) {
      onStopBackend()
      throw e
    } catch (e: Exception) {
      SequentialRefineResult(
        finalText = "",
        draft = draft,
        critique = critique,
        error = e.message ?: "Unbekannter Fehler im 3-Schritte-Modus.",
      )
    }
  }

  private suspend fun collectStage(
    stage: SequentialStage,
    messages: List<ChatMessage>,
    streamTokens: Boolean,
    callbacks: SequentialRefineCallbacks,
  ): String {
    callbacks.onStage(stage)
    val assembled = StringBuilder()
    var streamError: String? = null
    var unexpectedTools = false
    router.streamChat(backendId, messages).collect { event ->
      currentCoroutineContext().ensureActive()
      when (event) {
        is ChatEvent.Token -> {
          assembled.append(event.text)
          if (streamTokens) callbacks.onRevisionToken(event.text)
        }
        is ChatEvent.Notice -> callbacks.onBackendNotice(event.text)
        is ChatEvent.Completed -> Unit
        is ChatEvent.Error -> streamError = event.message
        is ChatEvent.ToolCalls -> unexpectedTools = true
      }
    }
    if (unexpectedTools) {
      throw SequentialStageException(
        stage,
        "3-Schritte-Modus: Schritt ${stage.index}/3 (${stage.label}) fehlgeschlagen. Backend ${backendId.displayName} hat unerwartete Tool-Aufrufe geliefert.",
      )
    }
    if (streamError != null) {
      throw SequentialStageException(
        stage,
        "3-Schritte-Modus: Schritt ${stage.index}/3 (${stage.label}) fehlgeschlagen. $streamError",
      )
    }
    val text = assembled.toString().trim()
    if (text.isEmpty()) {
      throw SequentialStageException(
        stage,
        "3-Schritte-Modus: Schritt ${stage.index}/3 (${stage.label}) lieferte keine Antwort.",
      )
    }
    return text
  }

  private class SequentialStageException(
    val stage: SequentialStage,
    override val message: String,
  ) : Exception(message)

  companion object {
    const val OVERALL_TIMEOUT_MS = 180_000L
    const val TIMEOUT_MESSAGE = "Zeitüberschreitung im 3-Schritte-Modus."
  }
}
