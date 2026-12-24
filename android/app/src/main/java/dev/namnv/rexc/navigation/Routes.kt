package dev.namnv.rexc.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

// `data object`/`data class` keys give Navigation 3 a stable `contentKey` (their `toString()`).

@Serializable
data object Home : NavKey

/** One session's terminal; [blockId] picks the pane to open, else the focused one. */
@Serializable
data class Terminal(val hostId: String, val sessionId: String, val blockId: String? = null) : NavKey {
  /** Matches the card that opens this terminal with the terminal itself in the shared-element transition. */
  val sharedKey: String get() = "terminal/$hostId/$sessionId/${blockId.orEmpty()}"
}

@Serializable
data object Settings : NavKey

/** Settings > About > Open-source licenses. */
@Serializable
data object Licenses : NavKey

/** A conversation with an agent in [cwd], read as a timeline instead of a terminal screen. */
@Serializable
data class Chat(val hostId: String, val sessionId: String, val cwd: String) : NavKey

/**
 * One open pane's Claude Code conversation, read off the desktop pane. Typing here types into
 * the pane itself; the pane keeps running on the desktop exactly as it was. The labels are the
 * ones the row that opened it showed, so the page can name the pane without asking the host.
 */
@Serializable
data class PaneChat(
  val hostId: String,
  val sessionId: String,
  val blockId: String,
  val blockLabel: String = "",
  val windowLabel: String = "",
  val sessionLabel: String = "",
  /** The tab (window) the pane sits in; the switcher offers the other panes of the same tab. */
  val windowId: String = "",
  /**
   * When set, the page follows one sub-agent the pane's session spawned instead of the pane:
   * its conversation, read-only. The pane's own fields still name the anchor.
   */
  val agentId: String = "",
  /** What that sub-agent was told to do, for the top bar. */
  val agentTitle: String = "",
) : NavKey
