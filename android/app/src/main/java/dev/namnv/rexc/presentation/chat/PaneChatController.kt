package dev.namnv.rexc.presentation.chat

import androidx.compose.runtime.Stable
import dev.namnv.rexc.data.EngineRepository
import dev.namnv.rexc.navigation.PaneChat
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uniffi.rexc_ffi.ChatItem as FfiChatItem
import uniffi.rexc_ffi.ChatPhase as FfiChatPhase
import uniffi.rexc_ffi.Event
import uniffi.rexc_ffi.RexcException

/**
 * One desktop pane's conversation against the engine: opens the reader that follows the pane's
 * Claude Code transcript, turns its events into [ChatUiModel], and types what the person says
 * into the pane. The pane itself is never written to; the engine leaves it as the desktop shows
 * it. Engine calls block, so every one of them goes through the repository's IO dispatcher.
 */
@Stable
class PaneChatController(private val repo: EngineRepository, private val key: PaneChat) {
  private val _model = MutableStateFlow(ChatUiModel())
  val model: StateFlow<ChatUiModel> = _model.asStateFlow()

  /** The engine's id for this pane chat; null until [run] has it. */
  private var paneChatId: String? = null

  /**
   * Opens the pane chat and applies its events until the collector is cancelled. Opening
   * blocks until the server has the reader up, so it happens off the main thread. Reopening a
   * pane whose reader still runs returns the same chat, so a list tap that already checked the
   * pane costs nothing here.
   */
  suspend fun run() = coroutineScope {
    // Opening waits on round trips to the host, which on a relayed link is the longest part
    // of the wait: say so instead of showing a screen that looks like an empty pane.
    _model.update { it.copy(opening = true) }
    val id = open()
    _model.update { it.copy(opening = false) }
    if (id == null) return@coroutineScope
    paneChatId = id
    // Take the events while the history is read: the engine stores an item before it emits it,
    // so the history read after a subscription already holds what the stream sent until then.
    val arrived = Channel<Event.PaneChat>(Channel.UNLIMITED)
    launch { repo.paneChatEvents(id).collect { arrived.send(it) } }
    applyHistory(id)
    for (event in arrived) apply(event)
  }

  private suspend fun open(): String? = try {
    repo.call { openPaneChat(key.hostId, key.sessionId, key.blockId).paneChatId }
  } catch (e: RexcException) {
    fail(e.message ?: "Couldn't open the pane's conversation")
    null
  }

  /** The pane chat's own list, which is authoritative at this point: the stream only carries changes. */
  private suspend fun applyHistory(id: String) {
    val history = try {
      repo.call { paneChatItems(id) }
    } catch (e: RexcException) {
      fail(e.message ?: "Couldn't read the pane's conversation")
      return
    }
    // The stream carries state only when it changes, and the replay starts before the collector
    // above is attached; reading the current state once keeps the header from staying blank.
    val state = try {
      repo.call { paneChatState(id) }
    } catch (e: RexcException) {
      repo.log("read pane chat state $id", e)
      null
    }
    _model.update { model ->
      val phase = state?.phase?.toUi() ?: model.phase
      model.copy(
        // The transcript's own timestamps order the list; anything restored from the phone's
        // cache is the same conversation, so the engine's items merge into it by id instead
        // of replacing what the screen already shows.
        items = model.items.mergedChronologically(history.map(FfiChatItem::toUi), emptyList()),
        phase = phase,
        cwd = state?.cwd?.takeIf { it.isNotBlank() } ?: model.cwd,
        model = state?.model?.takeIf { it.isNotBlank() } ?: model.model,
        effort = state?.effort?.takeIf { it.isNotBlank() } ?: model.effort,
        busy = phase == ChatPhase.WORKING,
      )
    }
  }

  /**
   * The timeline this pane had last time it was read, shown at once while the reader opens:
   * opening waits on round trips, and an empty page for that long reads as "no messages".
   */
  fun restore(chat: RestoredChat) {
    _model.update { model ->
      if (model.items.isNotEmpty()) {
        model
      } else {
        model.copy(
          items = chat.items.sortedBy { it.atMs }.toPersistentList(),
          phase = chat.phase,
          cwd = chat.cwd.ifBlank { model.cwd },
          model = chat.model ?: model.model,
          effort = chat.effort ?: model.effort,
          busy = chat.phase == ChatPhase.WORKING,
        )
      }
    }
  }

  private fun apply(event: Event.PaneChat) {
    _model.update { model ->
      val state = event.state
      val phase = state?.phase?.toUi() ?: model.phase
      model.copy(
        items = model.items.mergedChronologically(event.upsert.map(FfiChatItem::toUi), event.remove),
        phase = phase,
        cwd = state?.cwd?.takeIf { it.isNotBlank() } ?: model.cwd,
        model = state?.model?.takeIf { it.isNotBlank() } ?: model.model,
        effort = state?.effort?.takeIf { it.isNotBlank() } ?: model.effort,
        busy = phase == ChatPhase.WORKING,
        // Events flowing again are the best proof the pane is still readable.
        notice = null,
      )
    }
  }

  /** Asks the reader for the page of messages just before the earliest one the list has.
   *  False when nothing was asked for: the first page has not landed yet, so there is no
   *  window to page back from. */
  suspend fun more(): Boolean {
    val id = paneChatId ?: return false
    return try {
      repo.loadOlderPage(id)
    } catch (e: RexcException) {
      fail(e.message ?: "Couldn't load earlier messages")
      false
    }
  }

  /** Types a message into the pane, Enter included. False when it could not go. */
  suspend fun say(text: String): Boolean {
    val id = paneChatId ?: return false
    return try {
      repo.call { paneChatSend(id, text) }
      _model.update { it.copy(notice = null) }
      true
    } catch (e: RexcException) {
      fail(e.message ?: "Couldn't type into the pane")
      false
    }
  }

  /** Stops the reader and ends its block; the pane itself keeps running on the desktop. */
  fun close() {
    val id = paneChatId ?: return
    repo.closePaneChatAsync(id)
  }

  /** Ends the reader and waits for it, so a reload's reopen starts a fresh one. */
  suspend fun closeNow() {
    val id = paneChatId ?: return
    paneChatId = null
    try {
      repo.call { closePaneChat(id) }
    } catch (e: RexcException) {
      // Nothing to end, or the host is gone: the reopen will say so if it cannot read.
      repo.log("close pane chat $id", e)
    }
  }

  private fun fail(message: String) = _model.update { it.copy(notice = message) }
}

private fun FfiChatPhase.toUi(): ChatPhase = when (this) {
  FfiChatPhase.IDLE -> ChatPhase.IDLE
  FfiChatPhase.WORKING -> ChatPhase.WORKING
  FfiChatPhase.EXITED -> ChatPhase.EXITED
}
