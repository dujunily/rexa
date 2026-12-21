package dev.namnv.rexc.presentation.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.namnv.rexc.core.ui.theme.Colors
import dev.namnv.rexc.core.ui.theme.MonoFamily
import dev.namnv.rexc.core.ui.theme.Radius
import dev.namnv.rexc.core.ui.theme.Space
import dev.namnv.rexc.data.unreadKey
import dev.namnv.rexc.presentation.common.AgentBadge
import dev.namnv.rexc.presentation.common.appear
import dev.namnv.rexc.presentation.common.pressScale
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.delay
import uniffi.rexc_ffi.ProgramState

/**
 * The agents view: every pane grouped by what it is doing, as the desktop's own session list
 * reads — who waits on you, who is working, and what is done. The filter narrows the list by
 * title, session or app; it filters what is already here rather than asking the hosts again.
 */
internal fun LazyListScope.agentsItems(
  groups: ImmutableList<AgentGroupUi>,
  filter: String,
  onFilter: (String) -> Unit,
  opening: String?,
  unread: Set<String>,
  now: Long,
  screenStart: Long,
  onEvent: (HomeUiEvent) -> Unit,
) {
  item(key = KEY_FILTER) {
    Box(Modifier.padding(top = Space.m)) { AgentFilter(filter, onFilter) }
  }
  val shown = filterAgentGroups(groups, filter)
  if (shown.isEmpty()) {
    item(key = KEY_NO_AGENTS) {
      Text(
        if (filter.isBlank()) "No agents yet." else "No agents match.",
        modifier = Modifier.fillMaxWidth().padding(vertical = Space.xl),
        color = Colors.muted,
        fontSize = 13.sp,
        textAlign = TextAlign.Center,
      )
    }
    return
  }
  shown.forEachIndexed { groupIndex, group ->
    item(key = "g:${group.group}") {
      AgentGroupTitle(
        group,
        Modifier.padding(top = Space.l).appear(groupIndex + AGENT_APPEAR_AFTER, screenStart),
      )
    }
    group.panes.forEachIndexed { i, pane ->
      item(key = "a:${pane.hostId}:${pane.blockId}") {
        AgentRowItem(
          pane = pane,
          group = group.group,
          edge = edgeOf(i, group.panes.size),
          nowMs = now,
          opening = opening == pane.blockId,
          unread = unreadKey(pane.hostId, pane.blockId) in unread,
          onClick = { onEvent(HomeUiEvent.OpenPane(pane)) },
          modifier = Modifier.appear(groupIndex + AGENT_APPEAR_AFTER, screenStart),
        )
      }
    }
  }
}

/** The two lists the home screen shows, as one switch. */
@Composable
internal fun HomeViewSwitch(view: HomeView, onEvent: (HomeUiEvent) -> Unit, modifier: Modifier = Modifier) {
  Row(modifier.clip(RoundedCornerShape(Radius.chip)).background(Colors.key).padding(SEGMENT_PAD)) {
    Segment("Sessions", view == HomeView.PANES) { onEvent(HomeUiEvent.SetView(HomeView.PANES)) }
    Segment("Agents", view == HomeView.AGENTS) { onEvent(HomeUiEvent.SetView(HomeView.AGENTS)) }
  }
}

/** One choice of the switch: the chosen one sits on the page's own surface. */
@Composable
private fun Segment(label: String, selected: Boolean, onClick: () -> Unit) {
  Text(
    label,
    modifier = Modifier.clip(RoundedCornerShape(Radius.chip))
      .background(if (selected) Colors.surface else Colors.key)
      .clickable(onClick = onClick)
      .padding(horizontal = Space.m, vertical = Space.xs),
    color = if (selected) Colors.ink else Colors.muted,
    fontSize = 13.sp,
    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
  )
}

/** The clock behind the "how long ago" labels, moved on once a minute while the view is shown. */
@Composable
internal fun rememberMinuteClock(): Long {
  var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
  LaunchedEffect(Unit) {
    while (true) {
      delay(MINUTE_MS)
      now = System.currentTimeMillis()
    }
  }
  return now
}

/** The group's name, how many panes it holds, and the one line that says what the group means. */
@Composable
private fun AgentGroupTitle(group: AgentGroupUi, modifier: Modifier = Modifier) {
  Column(modifier) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      // Each group keeps one colour wherever it is drawn: red waits on you, blue works, green is
      // finished — the dot after the word is the same dot a row of the group carries.
      Box(Modifier.size(GROUP_DOT).clip(CircleShape).background(groupDot(group.group)))
      Spacer(Modifier.width(Space.xs))
      Text(group.group.title, color = Colors.muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
      Spacer(Modifier.weight(1f))
      Text("${group.panes.size}", color = Colors.muted, fontFamily = MonoFamily, fontSize = 11.sp)
    }
    group.group.hint?.let { Text(it, color = Colors.muted, fontSize = 11.sp) }
  }
}

/** The group's colour: the one it paints everywhere. */
private fun groupDot(group: AgentGroup): androidx.compose.ui.graphics.Color = when (group) {
  AgentGroup.BLOCKED -> Colors.danger
  AgentGroup.WORKING -> Colors.accent
  AgentGroup.RECENT -> Colors.ok
  AgentGroup.DONE -> Colors.ok
}

/**
 * One agent as a row: what it is called and when it moved, then where it lives and what it is
 * doing. A done row fades back; a failed one keeps its word in the error colour.
 */
@Composable
private fun AgentRowItem(
  pane: PaneUi,
  group: AgentGroup,
  edge: CardEdge,
  nowMs: Long,
  opening: Boolean,
  unread: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  // A pane that spoke since it was last opened keeps full strength: the mark is the point.
  val faded = if (group == AgentGroup.DONE && !unread) Modifier.alpha(DONE_ALPHA) else Modifier
  Row(
    modifier.hostCard(edge).pressScale().clickable(onClick = onClick)
      .padding(horizontal = Space.l, vertical = Space.m),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    AgentBadge(pane.app, pane.state, BADGE_SIZE, faded)
    Spacer(Modifier.width(Space.m))
    Column(Modifier.weight(1f).then(faded), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        // The row's own state dot, in the group's colour: red when it waits on you, green when
        // it finished, breathing blue while it works.
        Box(
          Modifier.size(ROW_DOT).clip(CircleShape)
            .background(pane.state?.let { stateColor(it) } ?: groupDot(group)),
        )
        Spacer(Modifier.width(Space.xs))
        Text(
          pane.name,
          modifier = Modifier.weight(1f),
          color = Colors.ink,
          fontSize = 15.sp,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        pane.updatedAtMs?.let {
          Text(
            agoLabel(it, nowMs),
            modifier = Modifier.padding(start = Space.s),
            color = Colors.muted,
            fontFamily = MonoFamily,
            fontSize = 11.sp,
          )
        }
        // This conversation spoke since it was last opened: a mark that survives restarts, so
        // the app opened from the icon still says which sessions have something new. Red is the
        // theme's loudest colour and reads at a glance on the dark background.
        if (unread) {
          Box(
            Modifier.padding(start = Space.s).size(UNREAD_DOT).clip(CircleShape)
              .background(Colors.danger),
          )
        }
      }
      Text(
        agentDetail(pane),
        color = if (pane.state == ProgramState.ERROR) Colors.danger else Colors.muted,
        fontSize = 12.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
    if (opening) {
      Spacer(Modifier.width(Space.s))
      CircularProgressIndicator(Modifier.size(ICON_SIZE), strokeWidth = 2.dp, color = Colors.accent)
    }
  }
}

/** Where the pane lives, what it is doing, and its failure word when it has one. */
private fun agentDetail(pane: PaneUi): String {
  val failure = pane.state?.takeIf { it == ProgramState.ERROR }?.let { stateLabel(it, kind = null) }
  val place = pane.sessionLabel.takeIf { it.isNotBlank() }
  return listOfNotNull(place, pane.detail, failure).joinToString(" · ")
}

/** A card is one item per row, rounded only where the group starts and ends. */
private fun edgeOf(index: Int, count: Int): CardEdge = when {
  count == 1 -> CardEdge.SINGLE
  index == 0 -> CardEdge.TOP
  index == count - 1 -> CardEdge.BOTTOM
  else -> CardEdge.MIDDLE
}

/** A typed filter over what is already listed: title, session or app, case left alone. */
@Composable
private fun AgentFilter(query: String, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
  BasicTextField(
    value = query,
    onValueChange = onChange,
    modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.chip)).background(Colors.surface)
      .padding(horizontal = Space.m, vertical = Space.s),
    singleLine = true,
    textStyle = TextStyle(color = Colors.ink, fontSize = 14.sp),
    cursorBrush = SolidColor(Colors.accent),
    decorationBox = { field ->
      Box {
        if (query.isEmpty()) Text("Filter agents…", color = Colors.muted, fontSize = 14.sp)
        field()
      }
    },
  )
}

private const val KEY_FILTER = "filter"
private const val KEY_NO_AGENTS = "no-agents"
private const val AGENT_APPEAR_AFTER = 2
private const val MINUTE_MS = 60_000L
private const val DONE_ALPHA = 0.6f
private val SEGMENT_PAD = 2.dp
private val GROUP_DOT = 7.dp
private val ROW_DOT = 6.dp
private val UNREAD_DOT = 7.dp
private val BADGE_SIZE = 26.dp
private val ICON_SIZE = 16.dp
