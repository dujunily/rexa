package dev.namnv.rexc.presentation.home

import android.text.format.DateFormat
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.namnv.rexc.core.ui.theme.Colors
import dev.namnv.rexc.core.ui.theme.Motion
import dev.namnv.rexc.core.ui.theme.Space
import dev.namnv.rexc.presentation.common.AgentBadge
import dev.namnv.rexc.presentation.common.LiveDot
import dev.namnv.rexc.presentation.common.MenuEntry
import dev.namnv.rexc.presentation.common.pressScale
import uniffi.rexc_ffi.HostStatus
import uniffi.rexc_ffi.ProgramState

private const val COLLAPSED_CHEVRON_DEGREES = -90f
private val badgeSize = 28.dp
private val BUSY_SIZE = 16.dp

/** The "+" keeps the 48 dp touch target a button has, now that it is not an IconButton. */
private val NEW_TOUCH_TARGET = 48.dp

/**
 * One server's header: the name, how it is doing, the new-something entry and the menu. A tap
 * folds the card; a long press drags it. [dragHandle] carries that gesture, the list owns it.
 */
@Composable
internal fun HostHeader(
  host: HostUi,
  edge: CardEdge,
  busy: Boolean,
  onEvent: (HomeUiEvent) -> Unit,
  dragHandle: Modifier,
  modifier: Modifier = Modifier,
) {
  val chevron by animateFloatAsState(
    if (host.collapsed) COLLAPSED_CHEVRON_DEGREES else 0f,
    animationSpec = Motion.settle(),
    label = "chevron",
  )
  val dot by animateColorAsState(hostColor(host.status), Motion.move(), label = "hostDot")
  Row(
    modifier.fillMaxWidth().hostCard(edge).clickable { onEvent(HomeUiEvent.ToggleCollapsed(host.id)) }
      .then(dragHandle)
      .padding(start = Space.l, end = Space.xs, top = Space.s, bottom = Space.s),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
    Spacer(Modifier.width(Space.s))
    Column(Modifier.weight(1f)) {
      Text(host.name, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, color = Colors.ink, maxLines = 1)
      val failed = host.error != null && host.status != HostStatus.CONNECTED
      val is24Hour = DateFormat.is24HourFormat(LocalContext.current)
      val asOf = host.asOfMs?.takeIf { host.stale }?.let { asOfLabel(it, System.currentTimeMillis(), is24Hour) }
      val label = listOfNotNull(hostLabel(host.status, host.sessions.size), asOf).joinToString(" · ")
      Text(
        host.error.takeIf { failed } ?: label,
        fontSize = 12.sp,
        color = if (failed) Colors.danger else Colors.muted,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
    host.state?.takeIf { host.collapsed && it != ProgramState.IDLE }?.let { LiveDot(it, 10.dp) }
    if (host.status == HostStatus.CONNECTED) {
      Icon(
        Icons.Default.ExpandMore,
        contentDescription = if (host.collapsed) "Expand" else "Collapse",
        tint = Colors.muted,
        modifier = Modifier.padding(horizontal = Space.s).rotate(chevron),
      )
    } else {
      // The reconnect loop backs off up to half a minute between tries; this asks for one now
      // instead of waiting the current sleep out.
      IconButton(onClick = { onEvent(HomeUiEvent.Connect(host.id)) }) {
        Icon(Icons.Default.Refresh, contentDescription = "Reconnect", tint = Colors.accent)
      }
    }
    NewEntry(host, busy, onEvent)
    HostMenu(host, onEvent)
  }
}

/**
 * The card's own "new something" entry, where the header can always reach it. A tap starts what
 * a phone is almost always opened for: a Claude Code conversation in a window of its own. A bare
 * shell is the rare case, so it sits behind a long press, the way the card's other rare actions
 * do. Neither takes over an open pane.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NewEntry(host: HostUi, busy: Boolean, onEvent: (HomeUiEvent) -> Unit) {
  var menu by remember { mutableStateOf(false) }
  Box {
    Box(
      Modifier.size(NEW_TOUCH_TARGET).clip(CircleShape).combinedClickable(
        enabled = !busy,
        onClick = { onEvent(HomeUiEvent.NewChat(host.id)) },
        onLongClick = { menu = true },
      ),
      contentAlignment = Alignment.Center,
    ) {
      if (busy) {
        CircularProgressIndicator(Modifier.size(BUSY_SIZE), strokeWidth = 2.dp, color = Colors.accent)
      } else {
        Icon(Icons.Default.Add, contentDescription = "Start a Claude conversation", tint = Colors.accent)
      }
    }
    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
      NewEntryItem("New terminal", "A fresh shell on the desktop") {
        menu = false
        onEvent(HomeUiEvent.NewSession(host.id))
      }
    }
  }
}

/** One new-something entry: what it makes, and a line saying what that is. */
@Composable
private fun NewEntryItem(title: String, hint: String, onClick: () -> Unit) {
  DropdownMenuItem(
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(title, color = Colors.ink, fontSize = 15.sp)
        Text(hint, color = Colors.muted, fontSize = 12.sp)
      }
    },
    onClick = onClick,
  )
}

/** What a server with nothing to list says: offline, still connecting, or simply no sessions yet. */
@Composable
internal fun EmptyHostRow(host: HostUi, edge: CardEdge, onConnect: () -> Unit, modifier: Modifier = Modifier) {
  Row(
    modifier.fillMaxWidth().hostCard(edge).padding(horizontal = Space.l, vertical = Space.s),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    when (host.status) {
      HostStatus.OFFLINE -> {
        Icon(Icons.Default.CloudOff, contentDescription = null, tint = Colors.muted, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(Space.m))
        Text("Not connected", color = Colors.muted, fontSize = 14.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = onConnect) { Text("Connect", color = Colors.accent) }
      }
      HostStatus.CONNECTING, HostStatus.RECONNECTING -> {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Colors.accent)
        Spacer(Modifier.width(Space.m))
        Text(hostLabel(host.status, 0), color = Colors.muted, fontSize = 14.sp)
      }
      HostStatus.CONNECTED -> Text("No sessions yet", color = Colors.muted, fontSize = 14.sp)
    }
  }
}

@Composable
private fun HostMenu(host: HostUi, onEvent: (HomeUiEvent) -> Unit) {
  var menu by remember { mutableStateOf(false) }
  val pick = { event: HomeUiEvent ->
    menu = false
    onEvent(event)
  }
  Box {
    IconButton(onClick = {
      menu = true
    }) { Icon(Icons.Default.MoreVert, contentDescription = "Server menu", tint = Colors.muted) }
    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
      if (host.status != HostStatus.CONNECTED) {
        MenuEntry("Connect") { pick(HomeUiEvent.Connect(host.id)) }
      }
      if (host.status != HostStatus.OFFLINE) {
        MenuEntry("Disconnect") { pick(HomeUiEvent.Disconnect(host.id)) }
      }
      MenuEntry("Edit") { pick(HomeUiEvent.EditHostClicked(host.id)) }
      MenuEntry("Remove", color = Colors.danger) { pick(HomeUiEvent.RemoveHost(host.id)) }
    }
  }
}

/** Swipe right to rename, left to close; both only ask, the row always snaps back. */
@Composable
internal fun SwipeableSessionRow(
  session: SessionUi,
  edge: CardEdge,
  stale: Boolean,
  onToggle: () -> Unit,
  onClose: () -> Unit,
  onRename: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val close by rememberUpdatedState(onClose)
  val rename by rememberUpdatedState(onRename)
  val swipe = rememberSwipeToDismissBoxState()
  // Only ask: once the swipe settles on a side, open the dialog and put the row back.
  LaunchedEffect(swipe.currentValue) {
    when (swipe.currentValue) {
      SwipeToDismissBoxValue.StartToEnd -> rename()
      SwipeToDismissBoxValue.EndToStart -> close()
      SwipeToDismissBoxValue.Settled -> return@LaunchedEffect
    }
    swipe.reset()
  }
  SwipeToDismissBox(
    state = swipe,
    modifier = modifier,
    backgroundContent = { SwipeBackground(swipe.dismissDirection) },
  ) {
    SessionRow(session, edge, stale, onToggle)
  }
}

@Composable
private fun SwipeBackground(direction: SwipeToDismissBoxValue) {
  val (color, icon, align) = when (direction) {
    SwipeToDismissBoxValue.StartToEnd -> Triple(Colors.accent, Icons.Default.Edit, Alignment.CenterStart)
    SwipeToDismissBoxValue.EndToStart -> Triple(Colors.danger, Icons.Default.Delete, Alignment.CenterEnd)
    SwipeToDismissBoxValue.Settled -> Triple(Colors.surface, null, Alignment.Center)
  }
  Box(Modifier.fillMaxSize().background(color).padding(horizontal = Space.xl), contentAlignment = align) {
    icon?.let { Icon(it, contentDescription = null, tint = Colors.onAccent) }
  }
}

/**
 * One session: who runs in it (badge with its state), the label, and what the program is doing
 * (or how many tabs it has). A tap folds the session's tabs away. A [stale] row fades its
 * content, not its background, which hides the swipe actions.
 */
@Composable
private fun SessionRow(session: SessionUi, edge: CardEdge, stale: Boolean, onToggle: () -> Unit) {
  val content = if (stale) Modifier.alpha(STALE_ALPHA) else Modifier
  val chevron by animateFloatAsState(
    if (session.collapsed) COLLAPSED_CHEVRON_DEGREES else 0f,
    animationSpec = Motion.settle(),
    label = "sessionChevron",
  )
  Row(
    Modifier.fillMaxWidth().hostCard(edge).pressScale().clickable(onClick = onToggle)
      .padding(horizontal = Space.l, vertical = Space.m),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    AgentBadge(session.app, session.state, badgeSize, content)
    Spacer(Modifier.width(Space.m))
    Column(Modifier.weight(1f).then(content), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(session.label, color = Colors.ink, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
      AnimatedContent(
        targetState = session.activity ?: "${session.tabCount} tab${if (session.tabCount == 1) "" else "s"}",
        transitionSpec = { tickerTape() },
        contentAlignment = Alignment.CenterStart,
        label = "activity",
      ) { line ->
        Text(line, color = Colors.muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
    }
    Spacer(Modifier.width(Space.s))
    Icon(
      Icons.Default.ExpandMore,
      contentDescription = if (session.collapsed) "Expand session" else "Collapse session",
      tint = Colors.line,
      modifier = Modifier.size(18.dp).rotate(chevron),
    )
  }
}

/** A line of text replaced like a ticker: the new one rises in as the old one drifts up and out. */
private fun tickerTape() =
  (slideInVertically(Motion.enter(Motion.STANDARD)) { it / 2 } + fadeIn(Motion.enter(Motion.STANDARD)))
    .togetherWith(slideOutVertically(Motion.leave()) { -it / 2 } + fadeOut(Motion.leave()))
