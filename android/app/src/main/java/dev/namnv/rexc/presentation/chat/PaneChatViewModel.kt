package dev.namnv.rexc.presentation.chat

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.namnv.rexc.core.dispatcher.AppCoroutineDispatchers
import dev.namnv.rexc.core.dispatcher.WHILE_UI_SUBSCRIBED
import dev.namnv.rexc.data.EngineRepository
import dev.namnv.rexc.data.ImageEncoder
import dev.namnv.rexc.navigation.PaneChat
import dev.namnv.rexc.presentation.common.Agent
import dev.namnv.rexc.presentation.home.programStateOf
import java.util.UUID
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.rexc_ffi.PanePrompt as FfiPanePrompt
import uniffi.rexc_ffi.PanePromptKind
import uniffi.rexc_ffi.ProgramState
import uniffi.rexc_ffi.RexcException

/**
 * The pane as the desktop lists it: the app running in it and what that program is doing. This
 * is the pane's state, not the chat reader's phase — the reader is only a follower, and says
 * nothing about whether the agent is working.
 */
@Immutable
data class PaneStatus(val app: String?, val state: ProgramState?)

/**
 * Whether a turn is in flight. A blocked pane waits on the person, so it is never working,
 * however unfinished its transcript turn looks (a question's turn stays open until answered).
 * Otherwise the transcript's own end mark decides, and the host's status is only the fallback
 * for a transcript that carries none — finished background tasks can keep a pane "working".
 */
internal fun chatWorking(fromTranscript: Boolean?, status: ProgramState?, sent: Boolean): Boolean =
  status != ProgramState.BLOCKED && (sent || (fromTranscript ?: (status == ProgramState.WORKING)))

/** The top of a pane conversation: whether a page before it can be asked for, and if one is coming. */
@Immutable
data class OlderState(val loading: Boolean = false, val end: Boolean = false)

/** Another pane in the same tab (window): one entry of the pane switcher in the top bar. */
@Immutable
data class PaneSibling(
  val blockId: String,
  val name: String,
  val app: String?,
  val state: ProgramState?,
  val blockLabel: String,
  val windowId: String,
  val windowLabel: String,
  val sessionLabel: String,
)

/**
 * One desktop pane's conversation, over [PaneChatController]: the engine reads the pane's
 * transcript, this screen owns the draft and types what it sends into the pane. Approvals are
 * not offered here — the transcript has no reliable id to answer — the pane keeps them.
 */
@Suppress("TooManyFunctions") // one entry point per thing the page can do
@HiltViewModel(assistedFactory = PaneChatViewModel.Factory::class)
class PaneChatViewModel @AssistedInject constructor(
  @Assisted private val key: PaneChat,
  private val repo: EngineRepository,
  private val dispatchers: AppCoroutineDispatchers,
  private val encoder: ImageEncoder,
  private val chatCache: ChatCache,
) : ViewModel() {
  @AssistedFactory
  interface Factory {
    fun create(key: PaneChat): PaneChatViewModel
  }

  private val controller = PaneChatController(repo, key)
  private val attachments = ChatAttachments(viewModelScope, repo, dispatchers, encoder, key.hostId, key.sessionId)

  /** Pictures picked for a typed prompt answer; they travel with that answer, not with messages. */
  private val promptAttachments =
    ChatAttachments(viewModelScope, repo, dispatchers, encoder, key.hostId, key.sessionId)

  /** The draft is the screen's alone; it survives recreation, the engine never sees it. */
  private val draft = MutableStateFlow("")

  /** Why the last send did not go out; it sits over the engine's own notice until the next try. */
  private val notice = MutableStateFlow<String?>(null)

  private val paneStatus = MutableStateFlow<PaneStatus?>(null)

  /** The panes sharing this pane's tab, in the tab's own order; the switcher in the top bar reads it. */
  private val _siblings = MutableStateFlow<ImmutableList<PaneSibling>>(persistentListOf())

  /** The prompt the pane is waiting on, while it waits; null once it has been answered or moved on. */
  private val currentPrompt = MutableStateFlow<PanePromptView?>(null)

  /** The option (or submit) whose reply is in flight; every choice is disabled until it lands. */
  private val _pending = MutableStateFlow<String?>(null)

  /** The answer the agent is writing right now, scraped from the pane's screen. */
  private val _preview = MutableStateFlow<String?>(null)

  /** Messages sent from here whose transcript lines have not landed yet. */
  private val _echoes = MutableStateFlow<ImmutableList<ChatEcho>>(persistentListOf())

  /** The item ids the timeline held when each echo was made: a later message with its text lands it. */
  private val echoKnown = mutableMapOf<String, Set<String>>()

  /** The chat's opener as a job, so a reload can stop it before opening a fresh reader. */
  private var chatJob: Job? = null

  /** When the timeline was last written to the phone's cache; reads/writes are throttled. */
  private var lastCacheSave = 0L

  /** What the pane is doing, re-read whenever the host reports a change. */
  val status: StateFlow<PaneStatus?> = paneStatus.asStateFlow()

  /**
   * Whether the agent is working on a turn, read from the conversation itself: a typed message
   * opens the turn and the transcript's `turn_end` closes it. The host's pane status is only
   * the fallback for a transcript that carries no turn marks, because the program-status records
   * of finished background tasks can keep a pane "working" long after the turn ended.
   */
  val working: StateFlow<Boolean> =
    combine(controller.model, paneStatus, _echoes) { model, st, echoes ->
      chatWorking(transcriptWorking(model.items), st?.state, echoes.any { !it.failed })
    }.stateIn(
      viewModelScope,
      SharingStarted.WhileSubscribed(WORKING_SUBSCRIBE_MS),
      paneStatus.value?.state == ProgramState.WORKING,
    )

  /** A page of earlier messages is on its way from the host. */
  private val _olderLoading = MutableStateFlow(false)

  /**
   * The top of the loaded conversation: whether an older page can still be asked for, and
   * whether one is loading. The reader marks the actual beginning with its own note, so the
   * end is a fact in the timeline, not a guess here.
   */
  val older: StateFlow<OlderState> = combine(controller.model, _olderLoading) { model, loading ->
    OlderState(loading = loading, end = model.items.any { it.id == HISTORY_START_ID || it.id == HISTORY_END_ID })
  }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(WORKING_SUBSCRIBE_MS), OlderState())

  /** Every pane of the same tab, this one included, so the top bar can offer a switch. */
  val siblings: StateFlow<ImmutableList<PaneSibling>> = _siblings.asStateFlow()

  /** The pane's dialog, when one is up: the same choices the desktop pane shows. */
  val prompt: StateFlow<PanePromptView?> = currentPrompt.asStateFlow()

  /** The choice being sent right now, if any: the prompt bar disables the rest and spins it. */
  val pending: StateFlow<String?> = _pending.asStateFlow()

  /** Reads of the prompt are serialized: a host event and the poll both ask, and one dialog results. */
  private val promptLock = Mutex()

  /** An answer is on its way to the host; a second tap while it travels would answer twice. */
  private var answering = false

  /** The pane is being asked for another of its questions. */
  private var switching = false

  /** The images picked for the next message. */
  val images: StateFlow<ImmutableList<Attachment>> = attachments.items

  /** The pictures picked for the prompt's typed answer. */
  val promptImages: StateFlow<ImmutableList<Attachment>> = promptAttachments.items

  val uiModel: StateFlow<ChatUiModel> =
    combine(controller.model, draft, notice, _preview, _echoes) { model, text, said, preview, echoes ->
      model.copy(composerText = text, notice = said ?: model.notice, livePreview = preview, echoes = echoes)
    }.stateIn(viewModelScope, WHILE_UI_SUBSCRIBED, ChatUiModel())

  init {
    // The conversation is on screen now: its row on the home list drops the unread mark.
    repo.markRead(key.hostId, key.blockId)
    // A host or pane stream may just have delivered the desktop's colors; ask for a re-read.
    repo.refreshDesktopTheme()
    // Opening waits on the server's reader, so it lives as long as the view model rather than
    // as long as the UI happens to be subscribed. The last timeline this pane showed goes up
    // first: opening is round trips on a relayed link, and an empty page for that long reads
    // as "this conversation has no messages".
    chatJob = viewModelScope.launch {
      chatCache.load(key)?.let(controller::restore)
      controller.run()
    }
    // The cache follows the timeline, throttled: a transcript streams in chunks, and a write
    // per chunk would wear on the phone for nothing.
    viewModelScope.launch {
      controller.model.collect { model ->
        val now = System.currentTimeMillis()
        if (now - lastCacheSave >= CACHE_SAVE_EVERY_MS) {
          lastCacheSave = now
          chatCache.save(key, model)
        }
      }
    }
    // A message this phone sent leaves the list when its transcript line lands.
    viewModelScope.launch { controller.model.collect { reconcileEchoes(it.items) } }
    // The switcher's second section: the other agents working or waiting, on every host. The
    // engine answers from the state it already holds, so this costs one read per host event.
    viewModelScope.launch { repo.hosts.collectLatest { refreshAgents() } }
    // An older page has landed when the timeline changes under a loading row.
    viewModelScope.launch {
      controller.model.map { it.items.size }.distinctUntilChanged().collect { _olderLoading.value = false }
    }
    // The pane's state rides the host's events: the same list the home screen reads, so the
    // page shows what the desktop shows without a stream of its own. The prompt has no events of
    // its own — it is parsed off the pane's screen — so every host event also re-reads it.
    viewModelScope.launch {
      repo.hosts.collectLatest {
        readStatus()
        // A backgrounded app shows no dialog: skip the round trip until it is looked at again.
        if (repo.inForeground) readPrompt()
      }
    }
  }

  /**
   * Keeps the pane's dialog current while the page is on screen: the prompt is parsed off the
   * pane's screen, so nothing pushes it and it has to be asked for. A working or waiting pane is
   * asked every [PROMPT_FAST_MS] — a question can appear the moment a turn reaches a tool — and
   * everything else every [PROMPT_SLOW_MS], which is enough to notice a pane going idle. The
   * caller cancels this when the page leaves; a backgrounded app asks nothing at all.
   */
  suspend fun pollPrompt() {
    while (true) {
      if (repo.inForeground) {
        readPrompt()
        readPreview()
      }
      delay(if (busy()) PROMPT_FAST_MS else PROMPT_SLOW_MS)
    }
  }

  /** The answer being written, when the pane works; nothing otherwise. */
  private suspend fun readPreview() {
    if (paneStatus.value?.state != ProgramState.WORKING) {
      _preview.value = null
      return
    }
    _preview.value = try {
      repo.call { paneChatPreview(key.hostId, key.sessionId, key.blockId) }
    } catch (e: RexcException) {
      // A failed read leaves the last preview alone, as a dropped connection is not an answer.
      repo.log("pane preview ${key.blockId}", e)
      _preview.value
    }
  }

  /** Stops the pane's turn: Escape, or Ctrl-C when [hard] (which can end the agent). */
  fun interrupt(hard: Boolean) {
    viewModelScope.launch {
      try {
        repo.call { paneChatInterrupt(key.hostId, key.sessionId, key.blockId, hard) }
      } catch (e: RexcException) {
        notice.value = e.message ?: "Couldn't stop the agent"
      }
    }
  }

  /**
   * Types named keys into the pane, for a dialog nothing could be parsed from: the fallback
   * row's Confirm / 1 / 2 / Esc. One at a time, like an answer.
   */
  fun sendKeys(keys: List<String>) {
    if (keys.isEmpty()) return
    if (answering || switching) {
      notice.value = IN_FLIGHT
      return
    }
    answering = true
    _pending.value = keys.joinToString(" ")
    viewModelScope.launch {
      try {
        repo.call { paneChatKeys(key.hostId, key.sessionId, key.blockId, keys) }
      } catch (e: RexcException) {
        notice.value = e.message ?: "Couldn't send the key"
      } finally {
        _pending.value = null
        answering = false
      }
    }
  }

  /** Re-reads this conversation from the pane's transcript, replacing the timeline. */
  fun reload() {
    chatJob?.cancel()
    chatJob = viewModelScope.launch {
      controller.closeNow()
      _echoes.value = persistentListOf()
      echoKnown.clear()
      controller.run()
    }
  }

  /** Answers the prompt in the pane; the bar follows the screen until the pane moves on. */
  fun answer(optionId: String) = answerWith("Couldn't send the answer", optionId) {
    repo.call { panePromptAnswer(key.hostId, key.sessionId, key.blockId, optionId) }
  }

  /**
   * Answers with text the person typed, and the pictures that reached the computer. Those only
   * ride a typed answer: a preset option has nowhere to carry them.
   */
  fun answerText(optionId: String, text: String) {
    promptAttachments.blocker()?.let {
      notice.value = it
      return
    }
    answerWith("Couldn't send the answer", optionId) {
      repo.call { panePromptAnswerText(key.hostId, key.sessionId, key.blockId, optionId, text) }
    }
  }

  /**
   * Commits a multi-part dialog's answers from its review step, or a multi-select dialog's ticks
   * from its Continue chip. Answering the last question does not send them, so the pane waits on
   * this until it comes.
   */
  fun submit() = answerWith("Couldn't submit the answers", SUBMIT_PENDING) {
    repo.call { panePromptSubmit(key.hostId, key.sessionId, key.blockId) }
  }

  /**
   * Sends one answer to the pane. One at a time — a second tap while the first is out says so
   * rather than doing nothing — and never for longer than [PROMPT_TIMEOUT_MS]: the pane answers by
   * redrawing its screen, and a round trip that hangs would otherwise leave every later tap dead.
   * On success the dialog's pictures are spent and the screen decides what comes next.
   */
  private fun answerWith(failure: String, pendingKey: String, block: suspend () -> Unit) {
    if (currentPrompt.value == null) return
    if (answering || switching) {
      notice.value = IN_FLIGHT
      return
    }
    answering = true
    _pending.value = pendingKey
    viewModelScope.launch {
      try {
        when (promptCall(failure, block)) {
          Outcome.DONE -> answered()
          Outcome.FAILED -> Unit
          Outcome.TIMED_OUT -> notice.value = NO_ANSWER
        }
      } finally {
        _pending.value = null
        answering = false
      }
    }
  }

  /**
   * One prompt call with the timeout every one of them needs; [failure] is what a refusal says
   * when the engine gives no words of its own.
   */
  private suspend fun promptCall(failure: String, block: suspend () -> Unit): Outcome =
    withTimeoutOrNull(PROMPT_TIMEOUT_MS) {
      try {
        block()
        Outcome.DONE
      } catch (e: RexcException) {
        notice.value = e.message ?: failure
        Outcome.FAILED
      }
    } ?: Outcome.TIMED_OUT

  /**
   * Moves the dialog to another of its questions — the phone's stand-in for the desktop's left
   * and right arrows. The pane redraws, the poll reads the screen it moved to, and the dialog
   * stays open: what closed a prompt is a person's own dismissal, not a question changing.
   */
  fun switchQuestion(target: Int) {
    val view = currentPrompt.value
    repo.log("prompt chip $target, current ${view?.currentTab}, answering $answering, switching $switching")
    // Every way a tap can come to nothing says so: a switch that silently does nothing is
    // indistinguishable from a dead button.
    when {
      view == null -> Unit
      answering || switching -> notice.value = IN_FLIGHT
      view.isSubmit || view.currentTab == target -> Unit
      else -> moveTo(target)
    }
  }

  /** Asks the pane for another question, and reads where it landed. */
  private fun moveTo(target: Int) {
    switching = true
    viewModelScope.launch {
      try {
        // A question the person was on a moment ago must not swallow the one they just moved to.
        if (switchTo(target)) {
          notice.value = null
          readPrompt()
        }
      } finally {
        switching = false
      }
    }
  }

  /**
   * Asks the pane to show question [target], counting from zero; false when it would not move.
   * The pane answers by redrawing its screen, which is a round trip that can hang; a switch that
   * never comes back must still tell the person, and must not leave every later tap refused.
   */
  private suspend fun switchTo(target: Int): Boolean {
    val outcome = promptCall("Couldn't switch questions") {
      repo.call { panePromptSwitch(key.hostId, key.sessionId, key.blockId, target.toUInt()) }
    }
    if (outcome == Outcome.TIMED_OUT) notice.value = NO_ANSWER
    repo.log("prompt switch to $target: $outcome")
    return outcome == Outcome.DONE
  }

  /**
   * The pane took an answer: the dialog's pictures are spent, and the screen decides what is next.
   * The prompt stays on screen until the read returns, so a ticked checkbox or the next question
   * replaces it without a blank frame, and the two looks after match what HerdrChat does: after
   * an answer the screen often redraws a moment later with the next part.
   */
  private suspend fun answered() {
    promptAttachments.clear()
    readPrompt()
    viewModelScope.launch {
      delay(ANSWER_LOOK_MS)
      if (repo.inForeground) readPrompt()
      delay(ANSWER_LOOK_SECOND_MS)
      if (repo.inForeground) readPrompt()
    }
  }

  /** The prompt bar's picture strip: a pick, a removal, or a retry. */
  fun onPromptImages(action: ImageAction) = promptAttachments.apply(action)

  /** Whether the pane is in a state where a prompt is likely, which decides how often to ask. */
  private fun busy(): Boolean = currentPrompt.value != null ||
    paneStatus.value?.state == ProgramState.BLOCKED ||
    paneStatus.value?.state == ProgramState.WORKING

  /**
   * Reads the pane's prompt and puts it up. A read that fails leaves whatever is on screen alone:
   * a dropped connection is not an answer.
   */
  private suspend fun readPrompt() = promptLock.withLock {
    val current = try {
      repo.call { panePrompt(key.hostId, key.sessionId, key.blockId) }
    } catch (e: RexcException) {
      repo.log("pane prompt ${key.blockId}", e)
      return@withLock
    }
    currentPrompt.value = current?.toView()
  }

  /**
   * Reads this pane and its tab off the host's pane list: the pane's own status, and the panes
   * sharing its tab for the switcher. A pane the host no longer lists has no status; a list that
   * could not be read leaves the last one alone.
   */
  private suspend fun readStatus() {
    val panes = try {
      repo.call { listPanes(key.hostId) }
    } catch (e: RexcException) {
      repo.log("pane status ${key.blockId}", e)
      return
    }
    val me = panes.firstOrNull { it.blockId == key.blockId }
    paneStatus.value = me?.let { PaneStatus(it.app, programStateOf(it.state)) }
    val tab = key.windowId.ifBlank { me?.windowId.orEmpty() }
    _siblings.value = panes
      .filter { it.sessionId == key.sessionId && it.windowId == tab }
      .map {
        PaneSibling(
          blockId = it.blockId,
          name = it.title?.takeIf(String::isNotBlank) ?: it.blockLabel,
          app = it.app,
          state = programStateOf(it.state),
          blockLabel = it.blockLabel,
          windowId = it.windowId,
          windowLabel = it.windowLabel,
          sessionLabel = it.sessionLabel,
        )
      }
      .toPersistentList()
  }

  /** Types the draft, with the images that reached the host, into the pane. */
  /**
   * Fetches the page of conversation just before the earliest message loaded. The items come
   * back on the chat's events and the timeline places them above what it has.
   */
  /** When a page last could not be asked for, so a scroll at the top does not retry at once. */
  private var olderFailedAt = 0L

  fun loadOlder() {
    if (_olderLoading.value) return
    // The reader asks on every scroll near the top; a refusal (the first page has not landed,
    // or the host failed) is retried after a pause, as herdr-chat does.
    if (System.currentTimeMillis() - olderFailedAt < OLDER_RETRY_MS) return
    viewModelScope.launch {
      if (!controller.more()) {
        olderFailedAt = System.currentTimeMillis()
        return@launch
      }
      _olderLoading.value = true
      // The page arrives as events; a reader that says nothing would leave the row spinning.
      delay(OLDER_TIMEOUT_MS)
      _olderLoading.value = false
    }
  }

  fun send(text: String) {
    attachments.blocker()?.let {
      notice.value = it
      return
    }
    val body = attachments.withImages(text)
    if (body.isEmpty()) return
    draft.value = ""
    notice.value = null
    val echo = beginEcho(body)
    viewModelScope.launch {
      if (controller.say(body)) {
        attachments.clear()
        awaitReceipt(echo.id)
      } else {
        failEcho(echo.id)
        if (draft.value.isEmpty()) {
          // A refused message goes back in the field; its images stay picked.
          draft.value = text.trim()
        }
      }
    }
  }

  /** Sends a failed echo's text again; the pictures are already on the host. */
  fun retry(echo: ChatEcho) {
    if (_echoes.value.none { it.id == echo.id }) return
    _echoes.update { list -> list.map { if (it.id == echo.id) it.copy(failed = false) else it }.toPersistentList() }
    echoKnown[echo.id] = controller.model.value.items.map { it.id }.toHashSet()
    viewModelScope.launch {
      if (controller.say(echo.text)) awaitReceipt(echo.id) else failEcho(echo.id)
    }
  }

  /** Puts a sent message in the timeline at once, so a send never looks like nothing happened. */
  private fun beginEcho(body: String): ChatEcho {
    val echo = ChatEcho(id = "local:${UUID.randomUUID()}", text = body)
    echoKnown[echo.id] = controller.model.value.items.map { it.id }.toHashSet()
    _echoes.update { (it + echo).toPersistentList() }
    return echo
  }

  /** A sent message whose transcript line never came: left in place, with a retry. */
  private suspend fun awaitReceipt(id: String) {
    var waited = 0L
    // The timeline is the receipt. While it holds no message at all — a reader's first page
    // is still on its way, which a relayed link can take a while — nothing could confirm the
    // send yet, so the countdown only starts once there is a timeline to look at.
    while (waited < ECHO_TIMEOUT_MS || controller.model.value.items.isEmpty()) {
      if (waited >= ECHO_LOADING_WAIT_MS) break
      delay(ECHO_POLL_MS)
      waited += ECHO_POLL_MS
      if (_echoes.value.none { it.id == id && !it.failed }) return
    }
    failEcho(id)
  }

  private fun failEcho(id: String) {
    _echoes.update { list -> list.map { if (it.id == id) it.copy(failed = true) else it }.toPersistentList() }
  }

  /**
   * Takes down an echo whose transcript line has landed: a user item that was not in the
   * timeline when the echo was made, with the same words. The transcript is the receipt.
   */
  private fun reconcileEchoes(items: List<ChatItem>) {
    val echoes = _echoes.value
    if (echoes.isEmpty()) return
    val landed = echoes.filter { echo ->
      val known = echoKnown[echo.id].orEmpty()
      items.any { it.kind == ChatKind.USER && it.id !in known && turnCarries(it.text, echo.text) }
    }
    if (landed.isEmpty()) return
    val gone = landed.map { it.id }.toSet()
    gone.forEach(echoKnown::remove)
    _echoes.update { list -> list.filterNot { it.id in gone }.toPersistentList() }
  }

  /** The composer's picture strip: a pick, a removal, or a retry. */
  fun onImages(action: ImageAction) = attachments.apply(action)

  /** Edits the draft; the composer reports every keystroke here so the text survives recreation. */
  fun setComposer(text: String) {
    draft.value = text
  }

  /** The other agents at work (or waiting) right now, for the switcher's second section. */
  private val _agents = MutableStateFlow<ImmutableList<AgentSwitch>>(persistentListOf())
  val agents: StateFlow<ImmutableList<AgentSwitch>> = _agents.asStateFlow()

  /**
   * Re-reads every host's panes and keeps the agents this page is not showing who are working or
   * waiting, across all sessions and hosts. Waiting on the person sorts first, then whoever
   * reported most recently; the engine answers from the state it already holds, so this is cheap.
   */
  private suspend fun refreshAgents() {
    val rows = repo.hosts.value.flatMap { host ->
      try {
        repo.call { listPanes(host.hostId) }
      } catch (_: RexcException) {
        emptyList()
      }
    }
    _agents.value = rows.asSequence()
      .filter { it.blockId != key.blockId && Agent.of(it.app) == Agent.CLAUDE }
      .filter { it.state == "blocked" || it.state == "working" }
      .sortedWith(compareBy({ if (it.state == "blocked") 0 else 1 }, { -(it.updatedAtMs ?: 0L) }))
      .map { p ->
        AgentSwitch(
          hostId = p.hostId,
          sessionId = p.sessionId,
          blockId = p.blockId,
          name = p.title?.takeIf { it.isNotBlank() } ?: p.blockLabel,
          sessionLabel = p.sessionLabel,
          windowLabel = p.windowLabel,
          windowId = p.windowId,
          app = p.app,
          state = programStateOf(p.state),
          detail = p.detail,
        )
      }
      .toPersistentList()
  }

  override fun onCleared() {
    // The last timeline stays on the phone so the next open is not another cold replay.
    chatCache.save(key, controller.model.value)
    // The reader is a block of its own on the server; leaving the screen gives it back.
    controller.close()
  }
}

/** The engine's prompt as the dialog draws it; the kind is a word, not the protocol's enum. */
private fun FfiPanePrompt.toView(): PanePromptView = PanePromptView(
  kind = when (kind) {
    PanePromptKind.PERMISSION -> "Permission"
    PanePromptKind.QUESTION -> "Question"
  },
  title = title,
  options = options.map { PanePromptOptionView(it.id, it.label, it.isDanger, it.isCustom, it.description, it.checked) },
  hint = hint,
  header = header,
  index = index?.toInt(),
  total = total?.toInt(),
  allowsCustom = allowsCustom,
  isSubmit = isSubmit,
  headers = headers,
  answered = answered,
  multiSelect = multiSelect,
  details = details?.let { PanePromptDetailsView(it.title, it.summary, it.body, it.notes, it.deadline) },
  detailsOffScreen = detailsOffScreen,
)

/**
 * What makes a prompt a different decision: its question, place in the dialog, multi-select ticks
 * and the command/diff it asks about. Notes and the auto-deny deadline are left out — the deadline
 * ticks every second on the pane and must not read as a new prompt.
 */
internal fun PanePromptView.signature(): String = buildString {
  append(
    kind,
  ).append(
    '|',
  ).append(header.orEmpty()).append('|').append(index ?: 0).append('|').append(isSubmit).append('|').append(title)
  details?.let { d ->
    append(
      '|',
    ).append(d.title.orEmpty()).append('\n').append(d.summary.orEmpty()).append('\n').append(d.body.joinToString("\n"))
  }
  options.forEach { option ->
    append('|').append(option.id).append('.')
    if (multiSelect) append(if (option.checked) "[x]" else "[ ]")
    append(cleanOptionLabel(option.label))
  }
}

/** The draft's key: the same question keeps what was typed while its checkboxes toggle. */
internal fun PanePromptView.draftKey(): String =
  "$kind|${header.orEmpty()}|${index ?: 0}|$isSubmit|$title|${options.joinToString { it.id }}"

private const val PROMPT_FAST_MS = 1_500L

/** How long after an answer the pane is looked at again, to catch the next question. */
private const val ANSWER_LOOK_MS = 400L
private const val ANSWER_LOOK_SECOND_MS = 800L

/** A prompt call is a screen round trip; past this the pane is not answering and the tap failed. */
private const val PROMPT_TIMEOUT_MS = 8_000L

/** What a prompt call came to: the pane took it, refused it, or never answered. */
private enum class Outcome { DONE, FAILED, TIMED_OUT }

/** Said whether a prompt call failed: the pane's own words, or these. */
private const val NO_ANSWER = "The reply may not have landed, check the agent."
private const val IN_FLIGHT = "An answer is already on its way"
private const val PROMPT_SLOW_MS = 5_000L

/** How long a sent message waits for its transcript line before the bubble says it may not have landed. */
private const val ECHO_TIMEOUT_MS = 15_000L

/** How long an echo may wait while the timeline has no message at all to carry it. */
private const val ECHO_LOADING_WAIT_MS = 90_000L
private const val ECHO_POLL_MS = 1_000L

/** How long a page of earlier messages may take before the row stops saying it is loading. */
internal const val OLDER_TIMEOUT_MS = 12_000L

/** The engine's note that the reader walked to the beginning of the transcript. */
internal const val HISTORY_START_ID = "rexc-history-start:0"

/** The hidden marker the engine sets when the whole transcript was loaded from the start. */
internal const val HISTORY_END_ID = "rexc-history-end:0"

/** How long the working state stays cached after the screen leaves, so a return is instant. */
private const val WORKING_SUBSCRIBE_MS = 5_000L

/** How often the timeline is written to the phone's cache while the screen is open. */
private const val CACHE_SAVE_EVERY_MS = 5_000L

/** How long a refused page waits before a scroll at the top may ask again. */
private const val OLDER_RETRY_MS = 2_000L

/**
 * Whether a transcript turn is the message this phone sent. Usually it is the message verbatim.
 * When the pane's input line still held an unsubmitted draft (an interrupted turn restores it),
 * the send's Enter submits both texts as one turn and the record arrives with the draft in
 * front — the sent words are still the tail of it.
 */
internal fun turnCarries(turn: String, sent: String): Boolean {
  val record = turn.trim()
  val message = sent.trim()
  return record == message || (message.isNotEmpty() && record.length > message.length && record.endsWith(message))
}
