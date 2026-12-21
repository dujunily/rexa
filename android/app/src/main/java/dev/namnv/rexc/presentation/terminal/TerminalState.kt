package dev.namnv.rexc.presentation.terminal

import android.net.Uri
import androidx.compose.runtime.Immutable
import dev.namnv.rexc.data.TerminalController
import dev.namnv.rexc.navigation.PaneChat
import dev.namnv.rexc.navigation.Terminal
import dev.namnv.rexc.presentation.common.Agent
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import uniffi.rexc_ffi.Block
import uniffi.rexc_ffi.HostStatus
import uniffi.rexc_ffi.ProgramState
import uniffi.rexc_ffi.Session
import uniffi.rexc_ffi.SizeMode
import uniffi.rexc_ffi.StreamState
import uniffi.rexc_ffi.TerminalInfo
import uniffi.rexc_ffi.Window

/** UI state owned by [TerminalViewModel] and rendered by [TerminalScreen]. */
@Immutable
data class TerminalUiState(
  val hostName: String = "",
  val hostStatus: HostStatus = HostStatus.OFFLINE,
  val sessionLabel: String = "",
  val tabs: ImmutableList<TabUi> = persistentListOf(),
  val currentTabId: String? = null,
  /** Panes of the current tab, in layout order. */
  val panes: ImmutableList<PaneUi> = persistentListOf(),
  val currentBlockId: String? = null,
  /** The open terminal for [currentBlockId], once the engine has it. */
  val terminal: TerminalController? = null,
  val info: TerminalInfoUi? = null,
  /** The session no longer exists on the server. */
  val gone: Boolean = false,
  /** Position of the current pane in reading order across tabs; drives the slide direction. */
  val paneOrdinal: Int = 0,
  val hostId: String = "",
  val sessionId: String = "",
  /** Where the shown pane's shell is; empty until its first state names it. The chat starts here. */
  val cwd: String = "",
  /** The find bar, while it is open. */
  val search: SearchUi? = null,
)

/** The find bar: what was typed, how many matches the scrollback has, and which one is current (0-based). */
@Immutable
data class SearchUi(val query: String = "", val count: Int = 0, val current: Int? = null)

@Immutable
data class TabUi(
  val id: String,
  val name: String,
  val busy: Boolean,
  val state: ProgramState?,
  /** The app of the tab's most urgent pane, for its glyph. */
  val app: String? = null,
)

@Immutable
data class PaneUi(
  val blockId: String,
  val name: String,
  val state: ProgramState?,
  val ownerLabel: String?,
  val ownedByMe: Boolean,
  /** Where the pane sits in its tab, as fractions of the tab (0..1), for the layout map. */
  val x: Float = 0f,
  val y: Float = 0f,
  val w: Float = 1f,
  val h: Float = 1f,
  val app: String? = null,
) {
  /** A Claude Code pane: the one kind whose conversation the pane chat can follow. */
  val agent: Boolean get() = Agent.of(app) == Agent.CLAUDE
}

enum class StreamUi { CONNECTING, LIVE, RECONNECTING, ENDED }

@Immutable
data class TerminalInfoUi(
  val stream: StreamUi,
  val endedReason: String? = null,
  val ownedByMe: Boolean,
  /** Another client owns the size; we show it at theirs. */
  val mirror: Boolean,
  val cols: Int,
  val rows: Int,
  val ownerLabel: String?,
  val exitCode: Int?,
)

sealed interface TerminalUiEvent {
  data class SelectTab(val tabId: String) : TerminalUiEvent
  data class SelectPane(val blockId: String) : TerminalUiEvent

  /** +1 next pane, -1 previous; wraps into the next/previous tab. */
  data class SwipePane(val delta: Int) : TerminalUiEvent

  /** Tab and session housekeeping, handled together. */
  sealed interface TabEvent : TerminalUiEvent
  data object NewTab : TabEvent
  data object CloseTab : TabEvent

  /** Drop the tab at [toIndex] among the tabs (optimistic; the server confirms). */
  data class MoveTab(val tabId: String, val toIndex: Int) : TabEvent
  data class RenameTab(val name: String) : TabEvent
  data class RenameSession(val name: String) : TabEvent
  data class Split(val vertical: Boolean) : TerminalUiEvent
  data object ClosePane : TerminalUiEvent
  data object TakeOver : TerminalUiEvent
  data object Release : TerminalUiEvent
  data object Clear : TerminalUiEvent
  data class OpenUrl(val url: String) : TerminalUiEvent

  /** Leave the grid for the shown pane's conversation, when the pane runs an agent. */
  data object OpenConversation : TerminalUiEvent

  /** Send this image to the pane's server and type its path at the prompt. */
  data class AttachImage(val uri: Uri) : TerminalUiEvent

  /** The palette, switcher and layout map act on panes other than the shown one. */
  sealed interface SheetEvent : TerminalUiEvent

  /** Show [terminal]: a pane of this session is selected, any other is opened by the host screen. */
  data class Open(val terminal: Terminal) : SheetEvent
  data class CloseBlock(val blockId: String) : SheetEvent
  data class FocusOnDesktop(val blockId: String) : SheetEvent

  /** A palette action the terminal cannot run itself (`find`, `settings`); forwarded as [TerminalEffect.Request]. */
  data class Request(val id: String) : SheetEvent

  /** The find bar's actions, handled together. */
  sealed interface SearchEvent : TerminalUiEvent
  data object OpenSearch : SearchEvent
  data class SearchQuery(val query: String) : SearchEvent

  /** Move the current match: -1 toward older output, +1 toward newer, wrapping. */
  data class SearchNext(val delta: Int) : SearchEvent
  data object CloseSearch : SearchEvent
}

sealed interface TerminalEffect {
  data class Message(val text: String) : TerminalEffect
  data class OpenUrl(val url: String) : TerminalEffect

  /** Navigate to a pane of another session. */
  data class OpenTerminal(val terminal: Terminal) : TerminalEffect

  /** Open this session's chat in [cwd], the shown pane's directory. */
  data class OpenChat(val cwd: String) : TerminalEffect

  /** Show the shown pane's conversation: the same pane, read as its agent's timeline. */
  data class OpenPaneChat(val paneChat: PaneChat) : TerminalEffect
  data class Request(val id: String) : TerminalEffect
}

/** What the user picked; resolved against the live session by [resolveSelection]. */
data class Selection(val tabId: String? = null, val blockId: String? = null)

data class Resolved(val tab: Window?, val block: Block?)

/**
 * The tab and pane to show: the picked ones when they still exist, else the tab
 * holding the picked pane, else the server's active tab and its focused pane.
 */
fun resolveSelection(session: Session, selection: Selection): Resolved {
  val windows = session.windows
  val tab = windows.firstOrNull { it.windowId == selection.tabId }
    ?: windows.firstOrNull { w -> w.blocks.any { it.blockId == selection.blockId } }
    ?: windows.firstOrNull { it.windowId == session.activeWindowId }
    ?: windows.firstOrNull()
  val block = tab?.blocks?.firstOrNull { it.blockId == selection.blockId }
    ?: tab?.blocks?.firstOrNull { it.blockId == tab.focusedBlockId }
    ?: tab?.blocks?.firstOrNull()
  return Resolved(tab, block)
}

/** The pane [delta] steps away in reading order across all tabs, wrapping around. */
fun neighbourPane(session: Session, blockId: String?, delta: Int): Block? {
  val all = session.windows.flatMap { it.blocks }
  if (all.isEmpty()) return null
  val index = all.indexOfFirst { it.blockId == blockId }.coerceAtLeast(0)
  return all[Math.floorMod(index + delta, all.size)]
}

fun Window.toTab(): TabUi {
  val urgent = blocks.mapNotNull { b -> b.state?.let { it to b } }.minByOrNull { urgencyOf(it.first) }
  return TabUi(
    id = windowId,
    name = displayName,
    busy = busy,
    state = urgent?.first,
    app = urgent?.second?.app ?: blocks.firstNotNullOfOrNull { it.app },
  )
}

/** What a pane is called on screen. */
fun Block.paneName(): String = displayTitle ?: app ?: process ?: pwdShort ?: "shell"

fun Block.toPane(): PaneUi = PaneUi(
  blockId = blockId,
  name = paneName(),
  state = state,
  ownerLabel = ownerLabel,
  ownedByMe = ownedByMe,
  x = x.toFloat(),
  y = y.toFloat(),
  w = w.toFloat(),
  h = h.toFloat(),
  app = app,
)

fun TerminalInfo.toUi(ownerLabel: String?): TerminalInfoUi = TerminalInfoUi(
  stream = when (stream) {
    StreamState.Connecting -> StreamUi.CONNECTING
    StreamState.Live -> StreamUi.LIVE
    StreamState.Reconnecting -> StreamUi.RECONNECTING
    is StreamState.Ended -> StreamUi.ENDED
  },
  endedReason = (stream as? StreamState.Ended)?.reason,
  ownedByMe = ownedByMe,
  mirror = mode == SizeMode.MIRROR,
  cols = cols.toInt(),
  rows = rows.toInt(),
  ownerLabel = ownerLabel,
  exitCode = exitCode,
)

/** Most urgent first: what needs the user outranks what is merely running or finished. */
private val urgencyOrder =
  listOf(ProgramState.BLOCKED, ProgramState.ERROR, ProgramState.WORKING, ProgramState.DONE, ProgramState.IDLE)

private fun urgencyOf(state: ProgramState): Int = urgencyOrder.indexOf(state)

fun List<Window>.toTabs(): ImmutableList<TabUi> = map { it.toTab() }.toImmutableList()

/** The windows in [order] when it names exactly these windows, else as the server has them. */
fun List<Window>.inOrder(order: List<String>?): List<Window> {
  if (order == null || order.size != size || !order.containsAll(map { it.windowId })) return this
  return sortedBy { order.indexOf(it.windowId) }
}

/** The window order after moving [tabId] to [toIndex]. */
fun List<String>.moved(tabId: String, toIndex: Int): List<String> {
  val from = indexOf(tabId)
  if (from < 0) return this
  return toMutableList().apply {
    removeAt(from)
    add(toIndex.coerceIn(0, size), tabId)
  }
}

/** The pane's position in reading order across all tabs, for the slide direction between panes. */
fun Session.paneOrdinal(blockId: String?): Int = windows.flatMap { it.blocks }.indexOfFirst { it.blockId == blockId }
