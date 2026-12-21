package dev.namnv.rexc.presentation.chat

import androidx.compose.runtime.Stable
import dev.namnv.rexc.data.EngineRepository
import dev.namnv.rexc.navigation.Chat
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uniffi.rexc_ffi.ChatAsk as FfiChatAsk
import uniffi.rexc_ffi.ChatItem as FfiChatItem
import uniffi.rexc_ffi.ChatPhase as FfiChatPhase
import uniffi.rexc_ffi.Event
import uniffi.rexc_ffi.Rexc
import uniffi.rexc_ffi.RexcException

/**
 * One chat against the engine: opens (or reattaches to) the session's chat, turns its events
 * into [ChatUiModel], and sends the person's actions back. Engine calls block, so every one of
 * them goes through the repository's IO dispatcher; events are applied where they are collected.
 */
@Stable
class ChatController(private val repo: EngineRepository, private val key: Chat) {
  private val _model = MutableStateFlow(ChatUiModel(cwd = key.cwd))
  val model: StateFlow<ChatUiModel> = _model.asStateFlow()

  /** The engine's id for this chat; null until [run] has it. */
  private var chatId: String? = null

  /**
   * Opens the chat and applies its events until the collector is cancelled. A chat an earlier
   * run left running comes back with its history; the engine replaces one whose host exited.
   * Leaving the screen does not close it: `close_chat` also ends its block on the server, which
   * is a deliberate act (`close`), not something a back press does.
   */
  suspend fun run() = coroutineScope {
    val id = open() ?: return@coroutineScope
    chatId = id
    // Take the events while the history is read. The engine stores an item before it emits it,
    // so the history read after a subscription already holds everything the stream sent until
    // then; what arrives meanwhile waits in the channel and lands after the history, in order.
    val arrived = Channel<Event.Chat>(Channel.UNLIMITED)
    launch { repo.chatEvents(id).collect { arrived.send(it) } }
    applyHistory(id)
    for (event in arrived) apply(event)
  }

  private suspend fun open(): String? = try {
    repo.call { openChat(key.hostId, key.sessionId, key.cwd).chatId }
  } catch (e: RexcException) {
    fail(e.message ?: "Couldn't open the chat")
    null
  }

  /** The chat's own list, which is authoritative at this point: the stream only carries changes. */
  private suspend fun applyHistory(id: String) {
    val history = try {
      repo.call { chatHistory(id) }
    } catch (e: RexcException) {
      fail(e.message ?: "Couldn't read the chat's history")
      return
    }
    _model.update { it.copy(items = history.map(FfiChatItem::toUi).toPersistentList()) }
  }

  private fun apply(event: Event.Chat) {
    _model.update { model ->
      val state = event.state
      val phase = state?.phase?.toUi() ?: model.phase
      model.copy(
        items = model.items.merged(event.upsert.map(FfiChatItem::toUi), event.remove),
        phase = phase,
        // A state arrives whole, so a state without a pending is the card clearing.
        pendingAsk = if (state == null) model.pendingAsk else state.pending?.toUi(),
        cwd = state?.cwd?.takeIf { it.isNotBlank() } ?: model.cwd,
        busy = phase == ChatPhase.WORKING,
        // Events flowing again are the best proof the chat works.
        notice = null,
      )
    }
  }

  /** Sends a message; the host echoes it back into the timeline. False when it could not go. */
  suspend fun say(text: String): Boolean = withChat("Couldn't send the message") { chatSay(it, text) }

  /** Answers the waiting tool; the engine drops the card and confirms with its next state. */
  suspend fun answer(allow: Boolean): Boolean {
    val ask = _model.value.pendingAsk ?: return false
    val sent = withChat("Couldn't send the answer") { chatAnswer(it, ask.id, allow, null) }
    if (sent) _model.update { it.copy(pendingAsk = null) }
    return sent
  }

  /** Stops the running turn; the host reports the phase that follows. */
  suspend fun interrupt(): Boolean = withChat("Couldn't stop the turn") { chatInterrupt(it) }

  /** Ends the chat for good: its block closes on the server and the next open starts fresh. */
  suspend fun close(): Boolean = withChat("Couldn't close the chat") { closeChat(it) }

  /** Hides the card without answering; the chat still waits, and its next state brings it back. */
  fun dismissAsk() = _model.update { it.copy(pendingAsk = null) }

  private suspend fun withChat(failure: String, block: Rexc.(String) -> Unit): Boolean {
    val id = chatId ?: return false
    return try {
      repo.call { block(id) }
      _model.update { it.copy(notice = null) }
      true
    } catch (e: RexcException) {
      fail(e.message ?: failure)
      false
    }
  }

  private fun fail(message: String) = _model.update { it.copy(notice = message) }
}

/**
 * The timeline after one event: items are replaced by id or appended in arrival order, then
 * [remove] drops what the engine trimmed. Ids are stable across snapshots, so a batch that
 * re-sends what the model already has only overwrites it.
 */
internal fun PersistentList<ChatItem>.merged(upsert: List<ChatItem>, remove: List<String>): PersistentList<ChatItem> {
  if (upsert.isEmpty() && remove.isEmpty()) return this
  val byId = LinkedHashMap<String, ChatItem>(size)
  forEach { byId[it.id] = it }
  for (item in upsert) byId[item.id] = item
  for (id in remove) byId.remove(id)
  return byId.values.toPersistentList()
}

/**
 * The timeline with a batch merged in and the whole list put in the transcript's own order:
 * items are replaced by id, new ones placed by their timestamp, and [remove] drops what the
 * engine dropped. A page of earlier messages therefore lands above what the list already has,
 * where arrival order would have put it below.
 */
internal fun PersistentList<ChatItem>.mergedChronologically(
  upsert: List<ChatItem>,
  remove: List<String>,
): PersistentList<ChatItem> {
  if (upsert.isEmpty() && remove.isEmpty()) return this
  val byId = LinkedHashMap<String, ChatItem>(size)
  forEach { byId[it.id] = it }
  for (item in upsert) byId[item.id] = item
  for (id in remove) byId.remove(id)
  // sortedBy is stable: items of one record share a timestamp and keep their order.
  return byId.values.sortedBy { it.atMs }.toPersistentList()
}

internal fun FfiChatItem.toUi() = ChatItem(
  id = id,
  kind = kind,
  text = text,
  tool = tool,
  inputJson = inputJson,
  isError = isError,
  atMs = atMs,
  toolUseId = toolUseId,
  images = images.map { ChatImage(it.mediaType, it.data) },
  stderr = stderr,
)

private fun FfiChatAsk.toUi() = ChatAsk(id = id, tool = tool, inputJson = inputJson, description = description)

private fun FfiChatPhase.toUi(): ChatPhase = when (this) {
  FfiChatPhase.IDLE -> ChatPhase.IDLE
  FfiChatPhase.WORKING -> ChatPhase.WORKING
  FfiChatPhase.EXITED -> ChatPhase.EXITED
}
