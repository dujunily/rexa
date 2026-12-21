package dev.namnv.rexc.presentation.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.namnv.rexc.core.ui.theme.Colors
import dev.namnv.rexc.core.ui.theme.MonoFamily
import dev.namnv.rexc.core.ui.theme.Radius
import dev.namnv.rexc.core.ui.theme.Space
import dev.namnv.rexc.presentation.common.AgentBadge
import dev.namnv.rexc.presentation.common.pressScale
import dev.namnv.rexc.presentation.common.sharedBoundsFor

/** Which corners of a host card a row draws: one card is spread over several list items. */
internal enum class CardEdge { TOP, MIDDLE, BOTTOM, SINGLE }

/** The card's surface under one row, rounded only where the card itself ends. */
internal fun Modifier.hostCard(edge: CardEdge): Modifier {
  val top = if (edge == CardEdge.TOP || edge == CardEdge.SINGLE) Radius.card else CORNER_NONE
  val bottom = if (edge == CardEdge.BOTTOM || edge == CardEdge.SINGLE) Radius.card else CORNER_NONE
  return fillMaxWidth()
    .clip(RoundedCornerShape(topStart = top, topEnd = top, bottomEnd = bottom, bottomStart = bottom))
    .background(Colors.surface)
}

/** One row of a host card, below its header. The list shows exactly these, in this order. */
internal sealed interface HostRow {
  /** Nothing to list: offline, still connecting, or no sessions yet. */
  data object Empty : HostRow

  data class Session(val session: SessionUi) : HostRow

  data class Tab(val session: SessionUi, val tab: TabUi) : HostRow

  data class Pane(val session: SessionUi, val tab: TabUi, val pane: PaneUi) : HostRow
}

/**
 * The rows a host card shows: sessions, each with its tabs, each with its panes. A folded card
 * is its header and nothing else — no rows are built, so folding costs no layout and the list
 * cannot keep drawing what the person put away. A folded group keeps its header and drops what
 * is under it, the same way.
 */
internal fun hostRows(host: HostUi): List<HostRow> {
  if (host.collapsed) return emptyList()
  return buildList {
    if (host.sessions.isEmpty()) {
      add(HostRow.Empty)
    } else {
      for (session in host.sessions) {
        add(HostRow.Session(session))
        if (session.collapsed) continue
        for (tab in session.tabs) {
          add(HostRow.Tab(session, tab))
          if (tab.collapsed) continue
          for (pane in tab.panes) add(HostRow.Pane(session, tab, pane))
        }
      }
    }
  }
}

/** The list key of a row: unique across hosts, and the host is recoverable from it. */
internal fun HostRow.key(hostId: String): String = when (this) {
  HostRow.Empty -> "$EMPTY_PREFIX$hostId"
  is HostRow.Session -> "$SESSION_PREFIX$hostId:${session.id}"
  is HostRow.Tab -> "$TAB_PREFIX$hostId:${session.id}:${tab.id}"
  is HostRow.Pane -> "$PANE_PREFIX$hostId:${pane.blockId}"
}

/** The host a list key belongs to; the host header's own key is the bare host id. */
internal fun hostOfKey(key: Any?): String? {
  val k = key as? String ?: return null
  return when {
    k.startsWith(EMPTY_PREFIX) -> k.removePrefix(EMPTY_PREFIX)
    k.startsWith(SESSION_PREFIX) || k.startsWith(TAB_PREFIX) || k.startsWith(PANE_PREFIX) ->
      k.substringAfter(':').substringBefore(':')
    else -> k
  }
}

/** The items between the view switch and the hosts, in the order they are laid out. */
internal fun leadKeys(state: HomeUiState): List<String> = buildList {
  if (state.batteryHint) add(KEY_BATTERY)
  if (state.inbox.isNotEmpty()) add(KEY_NEEDS_YOU)
  if (state.working.isNotEmpty()) add(KEY_WORKING)
  if (state.hosts.isEmpty()) add(KEY_EMPTY)
}

/**
 * The key of every item of the panes view, in the order the list lays them out: the header, the
 * view switch, the lead items, then each host's header with its rows. [hosts] is the list as
 * shown, so a host dragged elsewhere is counted where it now sits.
 */
internal fun homeKeys(state: HomeUiState, hosts: List<HostUi>): List<String> = buildList {
  add(KEY_HEADER)
  add(KEY_SWITCH)
  addAll(leadKeys(state))
  for (host in hosts) {
    add(host.id)
    for (row in hostRows(host)) add(row.key(host.id))
  }
}

/**
 * One tab under its session: its name and how many panes it holds. A tap folds it away.
 */
@Composable
internal fun TabRow(tab: TabUi, stale: Boolean, edge: CardEdge, onToggle: () -> Unit, modifier: Modifier = Modifier) {
  val content = if (stale) Modifier.alpha(STALE_ALPHA) else Modifier
  Row(
    modifier.fillMaxWidth().hostCard(edge)
      .clickable(onClick = onToggle)
      .padding(start = INDENT_TAB, end = Space.l, top = Space.xs, bottom = Space.xs),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(
      Icons.Default.ExpandMore,
      contentDescription = if (tab.collapsed) "Expand tab" else "Collapse tab",
      tint = Colors.muted,
      modifier = Modifier.size(CHEVRON_SIZE).rotate(if (tab.collapsed) COLLAPSED_DEGREES else 0f),
    )
    Spacer(Modifier.width(Space.xs))
    Text(
      tab.label,
      modifier = content,
      color = Colors.muted,
      fontSize = 13.sp,
      fontWeight = FontWeight.Medium,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
    Spacer(Modifier.weight(1f))
    Text(
      "${tab.panes.size}",
      modifier = content,
      color = Colors.muted,
      fontFamily = MonoFamily,
      fontSize = 11.sp,
    )
  }
}

/**
 * One pane: who runs in it, what it is doing and where. A tap opens its conversation when it
 * runs Claude Code, else its terminal — the trailing icon says which, before the tap.
 */
@Composable
internal fun PaneRow(
  pane: PaneUi,
  opening: Boolean,
  stale: Boolean,
  edge: CardEdge,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val content = if (stale) Modifier.alpha(STALE_ALPHA) else Modifier
  // A shell pane opens its terminal, and morphs into it; a conversation has no terminal to land in.
  val shared = if (pane.agent) Modifier else Modifier.sharedBoundsFor(pane.terminal.sharedKey)
  Row(
    modifier.then(shared).fillMaxWidth().hostCard(edge).pressScale().clickable(onClick = onClick)
      .padding(start = INDENT_PANE, end = Space.l, top = Space.s, bottom = Space.s),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    AgentBadge(pane.app, pane.state, PANE_BADGE, content)
    Spacer(Modifier.width(Space.m))
    Column(Modifier.weight(1f).then(content), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(pane.label, color = Colors.ink, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
      val detail = listOfNotNull(pane.app, stateWord(pane), shortPath(pane.cwd)).filter { it.isNotBlank() }
      if (detail.isNotEmpty()) {
        Text(
          detail.joinToString(" · "),
          color = Colors.muted,
          fontSize = 12.sp,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
    Spacer(Modifier.width(Space.s))
    if (opening) {
      CircularProgressIndicator(Modifier.size(SPINNER_SIZE), strokeWidth = 2.dp, color = Colors.accent)
    } else {
      Icon(
        if (pane.agent) Icons.AutoMirrored.Filled.Chat else Icons.Default.Terminal,
        contentDescription = if (pane.agent) "Open conversation" else "Open terminal",
        tint = if (pane.agent) Colors.accent else Colors.line,
        modifier = Modifier.size(ICON_SIZE),
      )
    }
  }
}

/** The state as a word, when it has one worth saying; idle panes just show their name. */
private fun stateWord(pane: PaneUi): String? =
  pane.state?.let { stateLabel(it, kind = null) }?.takeIf { it.isNotBlank() }

/**
 * A directory that fits a row. The path is the desktop's, not the phone's, so nothing is
 * guessed about it: a long one keeps its last components, which are what identify it.
 */
internal fun shortPath(path: String?, max: Int = PATH_MAX): String? =
  path?.trim()?.takeIf { it.isNotBlank() }?.let { full -> if (full.length <= max) full else elide(full, max) }

/** The last components of [full] that fit [max], with a leading ellipsis; never empty. */
private fun elide(full: String, max: Int): String {
  val parts = full.trimEnd('/').split('/').filter { it.isNotEmpty() }
  val tail = mutableListOf<String>()
  for (part in parts.asReversed()) {
    if ((tail + part).joinToString("/").length > max - ELLIPSIS.length) break
    tail.add(0, part)
  }
  return if (tail.isEmpty()) full.takeLast(max) else ELLIPSIS + tail.joinToString("/")
}

private val CORNER_NONE = 0.dp
private const val COLLAPSED_DEGREES = -90f
private const val PATH_MAX = 34
private const val ELLIPSIS = "…/"
private val INDENT_TAB = Space.l + Space.l
private val INDENT_PANE = Space.l + Space.l
private val CHEVRON_SIZE = 16.dp
private val ICON_SIZE = 16.dp
private val SPINNER_SIZE = 16.dp
private val PANE_BADGE = 26.dp
private const val EMPTY_PREFIX = "empty:"
private const val SESSION_PREFIX = "s:"
private const val TAB_PREFIX = "t:"
private const val PANE_PREFIX = "p:"

// The list items above the hosts. Their order is [leadKeys]'; the keys are the list's own.
internal const val KEY_HEADER = "header"
internal const val KEY_SWITCH = "switch"
internal const val KEY_BATTERY = "battery"
internal const val KEY_NEEDS_YOU = "needs-you"
internal const val KEY_WORKING = "working"
internal const val KEY_EMPTY = "empty"
