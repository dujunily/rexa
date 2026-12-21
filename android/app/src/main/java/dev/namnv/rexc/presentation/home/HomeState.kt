package dev.namnv.rexc.presentation.home

import androidx.compose.runtime.Immutable
import dev.namnv.rexc.navigation.Chat
import dev.namnv.rexc.navigation.PaneChat
import dev.namnv.rexc.navigation.Terminal
import dev.namnv.rexc.presentation.common.Agent
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import uniffi.rexc_ffi.Host
import uniffi.rexc_ffi.HostStatus
import uniffi.rexc_ffi.InboxItem
import uniffi.rexc_ffi.PaneInfo
import uniffi.rexc_ffi.ProgramState
import uniffi.rexc_ffi.Session
import uniffi.rexc_ffi.TerminalTheme

/** The two ways the home screen lists what the hosts run. */
enum class HomeView {
  /** By host: sessions, their tabs, and the panes in them. */
  PANES,

  /** By what the panes are doing, newest first, as the desktop's own session list reads. */
  AGENTS,
}

/** UI state owned by [HomeViewModel] and rendered by [HomeScreen]. */
@Immutable
data class HomeUiState(
  val hosts: ImmutableList<HostUi> = persistentListOf(),
  /** Programs that need you or failed: blocked first. Working and done ones show on their session row. */
  val inbox: ImmutableList<InboxUi> = persistentListOf(),
  /** Every pane an agent is working in right now, across the live hosts, in list order. */
  val working: ImmutableList<PaneUi> = persistentListOf(),
  /** Every pane of the live hosts, grouped by what it is doing, for [HomeView.AGENTS]. */
  val agents: ImmutableList<AgentGroupUi> = persistentListOf(),
  val view: HomeView = HomeView.AGENTS,
  val editor: HostEditor? = null,
  /** A host whose "new session" call is in flight. */
  val busyHostId: String? = null,
  /** A host whose "new conversation" call is in flight. */
  val busyChatHostId: String? = null,
  /** A pane whose conversation is being opened; its row shows a spinner meanwhile. */
  val openingBlockId: String? = null,
  /** Pull-to-refresh is reconnecting every host. */
  val refreshing: Boolean = false,
  /** Background alerts are on but Android may still freeze the app: offer the battery exemption. */
  val batteryHint: Boolean = false,
  /** The built-in terminal themes, for the host editor's picker. */
  val terminalThemes: ImmutableList<TerminalTheme> = persistentListOf(),
  /** Panes whose conversation spoke since it was last opened, keyed `host/block`. */
  val unread: Set<String> = emptySet(),
)

@Immutable
data class HostUi(
  val id: String,
  val name: String,
  val address: String,
  val status: HostStatus,
  val error: String?,
  val sessions: ImmutableList<SessionUi>,
  val collapsed: Boolean = false,
  /** The most urgent program state across all sessions, shown when the card is folded. */
  val state: ProgramState? = null,
  /** [sessions] are not live: cached from an earlier run or kept from before the connection went. */
  val stale: Boolean = false,
  /** When stale [sessions] were last known live (unix ms). */
  val asOfMs: Long? = null,
)

/**
 * One session's group of tabs, each with its panes. A session whose host reports tabs but no
 * panes (only non-terminal blocks) keeps its tab count and lists nothing to open.
 */
@Immutable
data class SessionUi(
  val id: String,
  val label: String,
  val tabCount: Int,
  val tabs: ImmutableList<TabUi> = persistentListOf(),
  /** The most urgent program state across the session's panes. */
  val state: ProgramState?,
  /** What the most urgent program in the session is doing ("claude-code · adding hosts"), if any. */
  val activity: String? = null,
  /** The program's app name, for its badge; null is a plain shell. */
  val app: String? = null,
  val collapsed: Boolean = false,
)

/** One tab (the desktop's window) of a session, holding the panes it splits into. */
@Immutable
data class TabUi(val id: String, val label: String, val panes: ImmutableList<PaneUi>, val collapsed: Boolean = false)

/** One open pane: what a person opens, as a chat when it runs Claude Code, else as a terminal. */
@Immutable
data class PaneUi(
  val hostId: String,
  val sessionId: String,
  val sessionLabel: String,
  val windowId: String,
  val windowLabel: String,
  val blockId: String,
  val label: String,
  val app: String?,
  val state: ProgramState?,
  val cwd: String?,
  /** The pane's own title — a conversation's subject — when the host names one. */
  val title: String? = null,
  /** What the pane is doing, in the desktop's words. */
  val detail: String? = null,
  /** When the pane last moved (unix ms), when the host says. */
  val updatedAtMs: Long? = null,
) {
  /** A Claude Code pane: the one kind whose conversation the pane chat can follow. */
  val agent: Boolean get() = Agent.of(app) == Agent.CLAUDE

  /**
   * The name to show for this pane: its title when it has one, else its label. A plain shell
   * is titled just "shell" on the desktop, which says nothing in a list of several — it shows
   * the directory it is working in instead.
   */
  val name: String
    get() {
      val named = title?.takeIf { it.isNotBlank() } ?: label
      val generic = named.isBlank() || named.equals("shell", ignoreCase = true)
      val dir = cwd?.trim()?.trimEnd('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
      return if (generic && dir != null) dir else named
    }

  /** What opening this pane leads to when the engine agrees it has a conversation to follow. */
  val paneChat: PaneChat get() = PaneChat(hostId, sessionId, blockId, label, windowLabel, sessionLabel, windowId)

  /** What opening this pane leads to when it is a plain shell. */
  val terminal: Terminal get() = Terminal(hostId, sessionId, blockId)
}

@Immutable
data class InboxUi(
  val hostId: String,
  val sessionId: String,
  val sessionLabel: String,
  val windowId: String,
  val windowLabel: String,
  val blockId: String,
  val app: String,
  val state: ProgramState,
  val kind: String?,
  val title: String?,
  val message: String?,
  val where: String,
  /** The pane's last screen lines, fetched lazily; null until known. */
  val preview: String? = null,
  /** A quick reply to this pane is in flight. */
  val sending: Boolean = false,
  /** Built from a stale host state; a reply still goes out, the engine re-checks first. */
  val stale: Boolean = false,
)

/** The add/edit host sheet. [hostId] is null for a new host. */
@Immutable
data class HostEditor(
  val hostId: String?,
  val name: String,
  val address: String,
  val backgroundAlerts: Boolean = false,
  /** The host's terminal theme; null follows the app's. */
  val theme: String? = null,
  val error: String? = null,
  val saving: Boolean = false,
)

sealed interface HomeUiEvent {
  data object AddHostClicked : HomeUiEvent
  data class EditHostClicked(val hostId: String) : HomeUiEvent
  data class EditorChanged(val name: String, val address: String, val backgroundAlerts: Boolean) : HomeUiEvent

  /** A built-in theme name, or null to follow the app's. */
  data class EditorThemeChanged(val theme: String?) : HomeUiEvent

  /** Switches the list between the host groups and the agents view. */
  data class SetView(val view: HomeView) : HomeUiEvent
  data object SaveHost : HomeUiEvent
  data object DismissEditor : HomeUiEvent
  data class RemoveHost(val hostId: String) : HomeUiEvent
  data class Connect(val hostId: String) : HomeUiEvent
  data class Disconnect(val hostId: String) : HomeUiEvent

  /** Opens one pane: its conversation when it runs Claude Code, else its terminal. */
  data class OpenPane(val pane: PaneUi) : HomeUiEvent

  /** Starts a chat with a new agent on [hostId]; the desktop gets a window for it. */
  data class NewChat(val hostId: String) : HomeUiEvent
  data class OpenInbox(val item: InboxUi) : HomeUiEvent

  /** Types [text] and Enter into the item's pane without opening it. */
  data class QuickReply(val item: InboxUi, val text: String) : HomeUiEvent
  data class NewSession(val hostId: String) : HomeUiEvent
  data class ToggleCollapsed(val hostId: String) : HomeUiEvent

  /** Folds a session's tabs away, or brings them back. */
  data class ToggleSession(val hostId: String, val sessionId: String) : HomeUiEvent

  /** Folds one tab's panes away, or brings them back. */
  data class ToggleTab(val hostId: String, val sessionId: String, val windowId: String) : HomeUiEvent

  /** Drops [hostId] just before [beforeHostId], or last when null. */
  data class MoveHost(val hostId: String, val beforeHostId: String?) : HomeUiEvent
  data object Refresh : HomeUiEvent
  data class CloseSession(val hostId: String, val sessionId: String) : HomeUiEvent
  data class RenameSession(val hostId: String, val sessionId: String, val label: String) : HomeUiEvent

  /** Open the system's battery-optimisation prompt for the app. */
  data object AllowBattery : HomeUiEvent
  data object DismissBatteryHint : HomeUiEvent
}

sealed interface HomeEffect {
  data class OpenTerminal(val target: Terminal) : HomeEffect
  data class OpenChat(val target: Chat) : HomeEffect
  data class OpenPaneChat(val target: PaneChat) : HomeEffect
  data class Message(val text: String) : HomeEffect
  data object RequestBatteryExemption : HomeEffect
}

private val urgency =
  listOf(ProgramState.BLOCKED, ProgramState.ERROR, ProgramState.WORKING, ProgramState.DONE, ProgramState.IDLE)

/** Lower is more urgent; no state at all comes last. */
private fun rank(state: ProgramState?): Int = urgency.indexOf(state).let { if (it < 0) urgency.size else it }

private fun Iterable<ProgramState?>.mostUrgent(): ProgramState? = filterNotNull().minByOrNull(::rank)

/** States the home list surfaces in its own section; the rest only colour a session row. */
fun ProgramState.needsYou(): Boolean = this == ProgramState.BLOCKED || this == ProgramState.ERROR

/** The engine names a pane's state in the protocol's words; unknown names simply carry no colour. */
fun programStateOf(name: String?): ProgramState? = when (name) {
  "idle" -> ProgramState.IDLE
  "working" -> ProgramState.WORKING
  "blocked" -> ProgramState.BLOCKED
  "done" -> ProgramState.DONE
  "error" -> ProgramState.ERROR
  else -> null
}

fun PaneInfo.toUi(): PaneUi = PaneUi(
  hostId = hostId,
  sessionId = sessionId,
  sessionLabel = sessionLabel,
  windowId = windowId,
  windowLabel = windowLabel,
  blockId = blockId,
  label = blockLabel.ifBlank { app ?: "Pane" },
  app = app,
  state = programStateOf(state),
  cwd = cwd,
  // The conversation's own name when the program reports one; the pane's label otherwise.
  title = title?.takeIf { it.isNotBlank() } ?: blockLabel.takeIf { it.isNotBlank() },
  detail = detail?.takeIf { it.isNotBlank() },
  updatedAtMs = updatedAtMs,
)

/** The session keys a folded group is remembered by: one person's phone, one list. */
fun sessionKey(hostId: String, sessionId: String): String = "$hostId/$sessionId"

fun tabKey(hostId: String, sessionId: String, windowId: String): String = "$hostId/$sessionId/$windowId"

/** What the most urgent program in a session is doing, for the line under its label. */
fun InboxItem.activityLine(): String {
  val detail = message?.takeIf { it.isNotBlank() } ?: title?.takeIf { it.isNotBlank() }
  return listOfNotNull(app, detail).joinToString(" · ")
}

/**
 * The panes as the desktop shows them: one group per session, one per tab inside it, then the
 * panes. The host lists them in tree order, so first sight of an id fixes its place. Sessions
 * start open — a folded session hides its whole day of work — while tabs start folded: with the
 * agents view there for "what is running", the panes view is a map of sessions, and a tab opens
 * when it is asked for. [expandedTabs] is therefore a set of openings, not of closings.
 */
fun List<PaneUi>.toSessions(collapsedSessions: Set<String>, expandedTabs: Set<String>): List<SessionUi> {
  val bySession = LinkedHashMap<String, MutableList<PaneUi>>()
  for (pane in this) bySession.getOrPut(pane.sessionId) { mutableListOf() } += pane
  return bySession.map { (sessionId, panes) -> panes.toSession(sessionId, collapsedSessions, expandedTabs) }
}

private fun List<PaneUi>.toSession(
  sessionId: String,
  collapsedSessions: Set<String>,
  expandedTabs: Set<String>,
): SessionUi {
  val byTab = LinkedHashMap<String, MutableList<PaneUi>>()
  for (pane in this) byTab.getOrPut(pane.windowId) { mutableListOf() } += pane
  val hostId = first().hostId
  val tabs = byTab.map { (windowId, panes) ->
    TabUi(
      id = windowId,
      label = panes.first().windowLabel.ifBlank { "Tab" },
      panes = panes.toImmutableList(),
      collapsed = tabKey(hostId, sessionId, windowId) !in expandedTabs,
    )
  }
  return SessionUi(
    id = sessionId,
    label = first().sessionLabel.ifBlank { "Session" },
    tabCount = tabs.size,
    tabs = tabs.toImmutableList(),
    state = map { it.state }.mostUrgent(),
    app = firstNotNullOfOrNull { it.app },
    collapsed = sessionKey(hostId, sessionId) in collapsedSessions,
  )
}

/** [inbox] lends each session the line of its most urgent program. */
fun Host.toUi(
  collapsed: Boolean = false,
  inbox: List<InboxItem> = emptyList(),
  panes: List<PaneUi> = emptyList(),
  collapsedSessions: Set<String> = emptySet(),
  expandedTabs: Set<String> = emptySet(),
): HostUi {
  val ui = if (panes.isEmpty()) {
    sessions.map { s -> s.toUi(inbox.filter { it.sessionId == s.sessionId }.minByOrNull { rank(it.state) }) }
  } else {
    panes.toSessions(collapsedSessions, expandedTabs).map { s ->
      val program = inbox.filter { it.sessionId == s.id }.minByOrNull { rank(it.state) }
      s.copy(activity = program?.activityLine(), app = program?.app ?: s.app)
    }
  }
  return HostUi(
    id = hostId,
    name = name,
    address = address,
    status = status,
    error = error,
    sessions = ui.toImmutableList(),
    collapsed = collapsed,
    state = ui.map { it.state }.mostUrgent(),
    stale = stale,
    asOfMs = asOfMs,
  )
}

fun Session.toUi(program: InboxItem? = null): SessionUi = SessionUi(
  id = sessionId,
  label = label,
  tabCount = windows.size,
  state = windows.flatMap { w -> w.blocks.map { it.state } }.mostUrgent(),
  app = program?.app ?: windows.flatMap { it.blocks }.firstNotNullOfOrNull { it.app },
  activity = program?.activityLine(),
)

/** What a preview was fetched for; a new status or message means the screen moved on. */
fun InboxItem.previewStamp(): String = "$state/$updatedAt/${message.orEmpty()}"

fun InboxItem.toUi(): InboxUi = InboxUi(
  hostId = hostId,
  sessionId = sessionId,
  sessionLabel = sessionLabel,
  windowId = windowId,
  windowLabel = windowLabel,
  blockId = blockId,
  app = app,
  state = state,
  kind = kind,
  title = title,
  message = message,
  where = listOf(hostName, sessionLabel, windowLabel).filter { it.isNotBlank() }.joinToString(" › "),
  stale = stale,
)

/**
 * The pane an inbox item stands for, for a host whose pane list has not listed it (a stale
 * cache, or a list read before the program appeared). It opens by the same rules: a Claude Code
 * app goes to its conversation, anything else to its terminal.
 */
fun InboxUi.toPane(): PaneUi = PaneUi(
  hostId = hostId,
  sessionId = sessionId,
  sessionLabel = sessionLabel,
  windowId = windowId,
  windowLabel = windowLabel,
  blockId = blockId,
  label = app,
  app = app,
  state = state,
  cwd = null,
)
