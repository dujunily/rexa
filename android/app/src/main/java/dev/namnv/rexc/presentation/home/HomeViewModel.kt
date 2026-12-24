package dev.namnv.rexc.presentation.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.namnv.rexc.base.EventChannel
import dev.namnv.rexc.base.HasEventFlow
import dev.namnv.rexc.core.dispatcher.WHILE_UI_SUBSCRIBED
import dev.namnv.rexc.data.EngineRepository
import dev.namnv.rexc.data.PaneChatReady
import dev.namnv.rexc.navigation.PaneChat
import dev.namnv.rexc.navigation.Terminal
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uniffi.rexc_ffi.Host
import uniffi.rexc_ffi.HostStatus
import uniffi.rexc_ffi.InboxItem
import uniffi.rexc_ffi.PaneInfo
import uniffi.rexc_ffi.ProgramState
import uniffi.rexc_ffi.Prompt
import uniffi.rexc_ffi.RexcException

private const val PREVIEW_LINES = 4u
private const val REFRESH_SPINNER_MS = 700L

/** What "New conversation" types into the fresh pane: the agent command, then Return. */
private val AGENT_KEYS = listOf("c", "c", "Enter")

/** The same on a Windows host, where the agent is the npm-installed `claude`, not the `cc` alias. */
private val WINDOWS_AGENT_KEYS = listOf("c", "l", "a", "u", "d", "e", "Enter")

/** Whether a host path is a Windows one (`C:\…`, `C:/…`, or anything with a backslash). */
private fun isWindowsPath(path: String): Boolean =
  path.contains('\\') || (path.length >= 2 && path[0].isLetter() && path[1] == ':')

/**
 * The directory a new window should open in. A session the server created itself — as a phone's
 * New conversation does when the host has no pane yet — runs in the Rex server's own state
 * directory (`…\AppData\Roaming\rex`, `~/Library/Application Support/rex`): an agent put there
 * would scatter its files among the server's. One level up is a person's real space.
 */
internal fun workDir(cwd: String): String {
  val trimmed = cwd.trim().trimEnd('/', '\\')
  val cut = trimmed.lastIndexOfAny(charArrayOf('/', '\\'))
  if (cut <= 0) return cwd
  val name = trimmed.substring(cut + 1)
  val underServer = trimmed.contains("AppData", ignoreCase = true) ||
    trimmed.contains("Application Support", ignoreCase = true)
  return if (name.equals("rex", ignoreCase = true) && underServer) trimmed.substring(0, cut) else cwd
}

/** Owns the home list: hosts with their session → tab → pane groups, the inbox, and the host sheet. */
@HiltViewModel
class HomeViewModel @Inject constructor(private val repo: EngineRepository) :
  ViewModel(),
  HasEventFlow<HomeEffect> {
  private data class Local(
    val editor: HostEditor? = null,
    val busyHostId: String? = null,
    val busyChatHostId: String? = null,
    val refreshing: Boolean = false,
    /** Which list the home screen shows: the hosts' panes, or the agents grouped by activity. */
    val view: HomeView = HomeView.AGENTS,
    /** Host cards the user folded. */
    val collapsed: Set<String> = emptySet(),
    /** Session groups folded to their header, keyed by [sessionKey]. */
    val collapsedSessions: Set<String> = emptySet(),
    /** Tab groups opened by hand, keyed by [tabKey]. Tabs start folded, so this holds openings. */
    val expandedTabs: Set<String> = emptySet(),
    /** Block ids with a quick reply in flight. */
    val sending: Set<String> = emptySet(),
    /** A pane whose conversation is being opened; the row shows a spinner meanwhile. */
    val opening: String? = null,
    /** The battery hint was waved away this session. */
    val batteryHintDismissed: Boolean = false,
  )

  private data class Preview(val stamp: String, val text: String?)

  private data class Lists(
    val hosts: ImmutableList<HostUi>,
    val inbox: ImmutableList<InboxUi>,
    val working: ImmutableList<PaneUi>,
    val agents: ImmutableList<AgentGroupUi>,
  )

  private val local = MutableStateFlow(Local())

  /** Every host's open panes, as last read from the engine; re-read when a host's state moves. */
  private val panes = MutableStateFlow<Map<String, List<PaneUi>>>(emptyMap())

  /** Screen previews by block id, each tied to the status it was fetched for. */
  private val previews = MutableStateFlow<Map<String, Preview>>(emptyMap())
  private val effects = EventChannel<HomeEffect>("HomeEffect")
  override val eventFlow: Flow<HomeEffect> = effects.eventFlow

  private val lists = combine(repo.hosts, repo.inbox, panes, local, previews) { hosts, inbox, p, l, pv ->
    // Only live hosts: panes read off a cache are not running, they are what was left behind.
    val live = hosts.filter { it.status == HostStatus.CONNECTED && !it.stale }
    val livePanes = live.flatMap { host -> p[host.hostId].orEmpty() }
    Lists(
      hosts = hosts.map { host ->
        host.toUi(
          collapsed = host.hostId in l.collapsed,
          inbox = inbox,
          panes = p[host.hostId].orEmpty(),
          collapsedSessions = l.collapsedSessions,
          expandedTabs = l.expandedTabs,
        )
      }.toImmutableList(),
      inbox = inbox.filter { it.state.needsYou() }.map {
        it.toUi().copy(preview = pv[it.blockId]?.text, sending = it.blockId in l.sending)
      }.toImmutableList(),
      working = livePanes.filter { it.state == ProgramState.WORKING }.toImmutableList(),
      agents = agentGroups(livePanes),
    )
  }

  val uiState: StateFlow<HomeUiState> = combine(lists, repo.needsBatteryExemption, local, repo.unreadBlocks) {
      l,
      battery,
      state,
      unread,
    ->
    HomeUiState(
      hosts = l.hosts,
      inbox = l.inbox,
      working = l.working,
      agents = l.agents,
      view = state.view,
      editor = state.editor,
      busyHostId = state.busyHostId,
      busyChatHostId = state.busyChatHostId,
      openingBlockId = state.opening,
      refreshing = state.refreshing,
      batteryHint = battery && !state.batteryHintDismissed,
      terminalThemes = repo.terminalThemes,
      unread = unread,
    )
  }.stateIn(viewModelScope, WHILE_UI_SUBSCRIBED, HomeUiState())

  init {
    viewModelScope.launch { repo.inbox.collect { items -> refreshPreviews(items) } }
    // The host list changes on every status the server reports; the panes are read off the
    // same state, so they are re-read together, newest list winning.
    viewModelScope.launch { repo.hosts.collectLatest { hosts -> refreshPanes(hosts) } }
  }

  /** Reads every host's panes. Cheap: the engine answers from the state it already holds. */
  private suspend fun refreshPanes(hosts: List<Host>) {
    panes.value = hosts.associate { host -> host.hostId to host.panes() }
  }

  private suspend fun Host.panes(): List<PaneUi> = try {
    repo.call { listPanes(hostId) }.map(PaneInfo::toUi)
  } catch (e: RexcException) {
    repo.log("panes $hostId", e)
    emptyList()
  }

  /** Fetches a preview for every blocked program whose status moved on; drops the ones that left. */
  private fun refreshPreviews(all: List<InboxItem>) {
    val items = all.filter { it.state == ProgramState.BLOCKED }
    val wanted = items.associateBy { it.blockId }
    previews.update { old -> old.filterKeys { it in wanted } }
    for (item in items) {
      val stamp = item.previewStamp()
      if (previews.value[item.blockId]?.stamp == stamp) continue
      previews.update { it + (item.blockId to Preview(stamp, it[item.blockId]?.text)) }
      viewModelScope.launch {
        val text = try {
          repo.call { blockPreview(item.hostId, item.sessionId, item.blockId, PREVIEW_LINES) }
        } catch (e: RexcException) {
          repo.log("preview ${item.blockId}", e)
          null
        }
        previews.update { p ->
          if (p[item.blockId]?.stamp ==
            stamp
          ) {
            p + (item.blockId to Preview(stamp, text ?: p[item.blockId]?.text))
          } else {
            p
          }
        }
      }
    }
  }

  fun onEvent(event: HomeUiEvent) {
    when (event) {
      HomeUiEvent.AddHostClicked, is HomeUiEvent.EditHostClicked, is HomeUiEvent.EditorChanged,
      is HomeUiEvent.EditorThemeChanged, is HomeUiEvent.SetView,
      HomeUiEvent.SaveHost, HomeUiEvent.DismissEditor, HomeUiEvent.AllowBattery, HomeUiEvent.DismissBatteryHint,
      -> onSecondaryEvent(event)
      is HomeUiEvent.OpenPane, is HomeUiEvent.NewChat, is HomeUiEvent.OpenInbox, is HomeUiEvent.QuickReply,
      is HomeUiEvent.ToggleCollapsed, is HomeUiEvent.ToggleSession, is HomeUiEvent.ToggleTab,
      -> onOpenEvent(event)
      else -> onHostEvent(event)
    }
  }

  /** The list's own gestures: opening a pane or a chat, and folding a group. */
  private fun onOpenEvent(event: HomeUiEvent) {
    when (event) {
      is HomeUiEvent.OpenPane -> openPane(event.pane)
      is HomeUiEvent.NewChat -> newChat(event.hostId)
      is HomeUiEvent.OpenInbox -> openInbox(event.item)
      is HomeUiEvent.QuickReply -> quickReply(event.item, event.text)
      is HomeUiEvent.ToggleCollapsed -> toggleCollapsed(event.hostId)
      is HomeUiEvent.ToggleSession -> toggleSession(event.hostId, event.sessionId)
      is HomeUiEvent.ToggleTab -> toggleTab(event.hostId, event.sessionId, event.windowId)
      else -> Unit
    }
  }

  /** The host's own calls: connecting, sessions, and the host's place in the list. */
  private fun onHostEvent(event: HomeUiEvent) {
    when (event) {
      is HomeUiEvent.RemoveHost -> run { repo.call { removeHost(event.hostId) } }
      is HomeUiEvent.Connect -> run { repo.call { connect(event.hostId) } }
      is HomeUiEvent.Disconnect -> run { repo.call { disconnect(event.hostId) } }
      is HomeUiEvent.NewSession -> newSession(event.hostId)
      is HomeUiEvent.MoveHost -> run { repo.call { moveHost(event.hostId, event.beforeHostId) } }
      HomeUiEvent.Refresh -> refresh()
      is HomeUiEvent.CloseSession -> run { repo.call { destroySession(event.hostId, event.sessionId) } }
      is HomeUiEvent.RenameSession -> renameSession(event)
      else -> Unit
    }
  }

  /**
   * Opens one pane. A Claude Code pane opens as its conversation — the engine reads the pane's
   * transcript without touching it — and one it turns out not to know falls back to its
   * terminal. A plain shell goes straight to its terminal, as it always did.
   */
  private fun openPane(pane: PaneUi) {
    if (!pane.agent) {
      effects.trySend(HomeEffect.OpenTerminal(pane.terminal))
      return
    }
    if (local.value.opening != null) return
    local.update { it.copy(opening = pane.blockId) }
    viewModelScope.launch {
      try {
        repo.call { openPaneChat(pane.hostId, pane.sessionId, pane.blockId) }
        effects.trySend(HomeEffect.OpenPaneChat(pane.paneChat))
      } catch (_: RexcException.NotAnAgent) {
        // The pane stopped running Claude Code, or never was: its terminal is what is left.
        effects.trySend(HomeEffect.OpenTerminal(pane.terminal))
      } catch (e: RexcException) {
        effects.trySend(HomeEffect.Message(e.message ?: "Could not open the pane"))
      } finally {
        local.update { it.copy(opening = null) }
      }
    }
  }

  /**
   * Opens what needs you where it can be answered. A program that runs Claude Code opens as its
   * conversation — the same page its row on the host card opens — and everything else goes to
   * the terminal, whose screen can answer any prompt. The pane is looked up in the last pane
   * list; one the host has not listed is rebuilt from the inbox item and opened by the same rule.
   */
  private fun openInbox(item: InboxUi) {
    val pane = panes.value[item.hostId].orEmpty().firstOrNull { it.blockId == item.blockId } ?: item.toPane()
    openPane(pane)
  }

  /**
   * Starts a new conversation on the host: a terminal window of its own with the agent command
   * typed into it, then the pane's conversation page. The agent runs exactly as a person would
   * start it on the desktop — the pane's login shell holds the profile and the `cc` alias — and
   * it stays visible there, so either side can watch or steer the same conversation.
   */
  private fun newChat(hostId: String) {
    if (local.value.busyChatHostId != null) return
    local.update { it.copy(busyChatHostId = hostId) }
    viewModelScope.launch {
      try {
        // The window opens in one of the host's sessions; with none open it needs one first. Its
        // directory is the first pane's, which is where a person last worked.
        val known = panes.value[hostId].orEmpty()
        val sessionId = known.firstOrNull()?.sessionId ?: repo.call { newSession(hostId, null) }
        val cwd = workDir(known.firstOrNull { it.sessionId == sessionId }?.cwd.orEmpty())
        val blockId = if (known.any { it.sessionId == sessionId }) {
          repo.call { newWindow(hostId, sessionId, cwd.ifBlank { null }) }
        } else {
          // A fresh session already holds one shell window; start the agent in it.
          repo.call { listPanes(hostId) }.firstOrNull { it.sessionId == sessionId }?.blockId
            ?: repo.call { newWindow(hostId, sessionId, cwd.ifBlank { null }) }
        }
        // The agent's own command: this phone's owner has `cc` as a shell alias on macOS hosts,
        // but a Windows host has only the npm-installed `claude` on PATH, so the pane's own
        // directory decides which is typed.
        val paneCwd = repo.call { listPanes(hostId) }.firstOrNull { it.blockId == blockId }?.cwd.orEmpty()
        val keys = if (isWindowsPath(paneCwd)) WINDOWS_AGENT_KEYS else AGENT_KEYS
        repo.call { paneChatKeys(hostId, sessionId, blockId, keys) }
        // The keys land in the shell at once, but the agent behind them takes a moment to come
        // up. A fresh agent has no transcript until its first message, which the page handles
        // itself; a pane the conversation cannot follow opens as its terminal instead.
        if (repo.openPaneChatWhenReady(hostId, sessionId, blockId) == PaneChatReady.NOT_AGENT) {
          effects.trySend(HomeEffect.OpenTerminal(Terminal(hostId, sessionId, blockId)))
          return@launch
        }
        effects.trySend(HomeEffect.OpenPaneChat(PaneChat(hostId, sessionId, blockId)))
      } catch (e: RexcException) {
        effects.trySend(HomeEffect.Message(e.message ?: "Could not start a conversation"))
      } finally {
        local.update { it.copy(busyChatHostId = null) }
      }
    }
  }

  /** The host editor sheet and the battery hint: small flows off the main list. */
  private fun onSecondaryEvent(event: HomeUiEvent) {
    when (event) {
      HomeUiEvent.AllowBattery -> effects.trySend(HomeEffect.RequestBatteryExemption)
      HomeUiEvent.DismissBatteryHint -> local.update { it.copy(batteryHintDismissed = true) }
      HomeUiEvent.AddHostClicked -> local.update { it.copy(editor = HostEditor(null, "", "")) }
      is HomeUiEvent.EditHostClicked -> viewModelScope.launch {
        val record = repo.call { hosts().firstOrNull { it.hostId == event.hostId } } ?: return@launch
        local.update {
          it.copy(
            editor = HostEditor(record.hostId, record.name, record.address, record.backgroundAlerts, record.theme),
          )
        }
      }
      is HomeUiEvent.EditorChanged -> local.update {
        it.copy(
          editor = it.editor?.copy(
            name = event.name,
            address = event.address,
            backgroundAlerts = event.backgroundAlerts,
            error = null,
          ),
        )
      }
      is HomeUiEvent.EditorThemeChanged -> local.update { it.copy(editor = it.editor?.copy(theme = event.theme)) }
      is HomeUiEvent.SetView -> local.update { it.copy(view = event.view) }
      HomeUiEvent.SaveHost -> saveHost()
      HomeUiEvent.DismissEditor -> local.update { it.copy(editor = null) }
      else -> Unit
    }
  }

  private fun toggleCollapsed(hostId: String) = local.update {
    it.copy(collapsed = if (hostId in it.collapsed) it.collapsed - hostId else it.collapsed + hostId)
  }

  private fun toggleSession(hostId: String, sessionId: String) = local.update {
    val key = sessionKey(hostId, sessionId)
    it.copy(
      collapsedSessions = if (key in it.collapsedSessions) it.collapsedSessions - key else it.collapsedSessions + key,
    )
  }

  /** A tab starts folded; a tap opens it, and another folds it back. */
  private fun toggleTab(hostId: String, sessionId: String, windowId: String) = local.update {
    val key = tabKey(hostId, sessionId, windowId)
    it.copy(expandedTabs = if (key in it.expandedTabs) it.expandedTabs - key else it.expandedTabs + key)
  }

  private fun renameSession(event: HomeUiEvent.RenameSession) {
    val label = event.label.trim().ifEmpty { return }
    run { repo.call { renameSession(event.hostId, event.sessionId, label) } }
  }

  /** Pull-to-refresh: ask every host to (re)connect; the spinner just confirms the request went out. */
  private fun refresh() {
    if (local.value.refreshing) return
    local.update { it.copy(refreshing = true) }
    viewModelScope.launch {
      repo.call { connectAll() }
      delay(REFRESH_SPINNER_MS)
      local.update { it.copy(refreshing = false) }
    }
  }

  private fun quickReply(item: InboxUi, text: String) {
    if (item.blockId in local.value.sending) return
    local.update { it.copy(sending = it.sending + item.blockId) }
    viewModelScope.launch {
      try {
        // A reply to a waiting program answers its prompt: the engine refuses it once that is gone.
        val prompt = if (item.state == ProgramState.BLOCKED) Prompt(item.kind, item.message) else null
        repo.call { quickReply(item.hostId, item.sessionId, item.blockId, text, prompt) }
      } catch (e: RexcException) {
        effects.trySend(HomeEffect.Message(e.message ?: "Could not send"))
      } finally {
        local.update { it.copy(sending = it.sending - item.blockId) }
      }
    }
  }

  private fun saveHost() {
    val editor = local.value.editor ?: return
    val name = editor.name.trim().ifEmpty {
      editor.address.trim().substringAfter("://").substringBefore('/').substringBefore(':')
    }
    if (editor.address.isBlank()) {
      local.update { it.copy(editor = editor.copy(error = "Enter the server address")) }
      return
    }
    local.update { it.copy(editor = editor.copy(saving = true, error = null)) }
    viewModelScope.launch {
      try {
        val id = repo.call {
          val address = editor.address.trim()
          // add_host starts a host without background alerts; the update carries the switch for new hosts too.
          val id = editor.hostId ?: addHost(name, address)
          updateHost(id, name, address, editor.backgroundAlerts)
          setHostTheme(id, editor.theme)
          id
        }
        repo.call { connect(id) }
        local.update { it.copy(editor = null) }
      } catch (e: RexcException) {
        local.update { it.copy(editor = editor.copy(saving = false, error = e.message ?: "Could not save")) }
      }
    }
  }

  private fun newSession(hostId: String) {
    if (local.value.busyHostId != null) return
    local.update { it.copy(busyHostId = hostId) }
    viewModelScope.launch {
      try {
        val sessionId = repo.call { newSession(hostId, null) }
        effects.trySend(HomeEffect.OpenTerminal(Terminal(hostId, sessionId)))
      } catch (e: RexcException) {
        effects.trySend(HomeEffect.Message(e.message ?: "Could not create a session"))
      } finally {
        local.update { it.copy(busyHostId = null) }
      }
    }
  }

  private fun run(block: suspend () -> Unit) {
    viewModelScope.launch {
      try {
        block()
      } catch (e: RexcException) {
        effects.trySend(HomeEffect.Message(e.message ?: "Something went wrong"))
      }
    }
  }
}
