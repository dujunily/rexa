package dev.namnv.rexc.presentation.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import dev.namnv.rexc.core.ui.theme.Colors
import dev.namnv.rexc.core.ui.theme.MonoFamily
import dev.namnv.rexc.core.ui.theme.Motion
import dev.namnv.rexc.core.ui.theme.Radius
import dev.namnv.rexc.core.ui.theme.Space
import dev.namnv.rexc.presentation.common.LocalSettings
import dev.namnv.rexc.presentation.common.appear
import dev.namnv.rexc.presentation.common.pressScale
import dev.namnv.rexc.presentation.common.rememberScreenStart
import kotlinx.coroutines.delay

/** How long the dragged order stays on screen waiting for the engine to confirm it. */
private const val SETTLE_MS = 1_000L
private const val DRAG_Z = 1f
private const val ICON_PRESS = 0.85f

/** The header and the view switch are always the list's first two items. */
private const val LEAD_APPEAR_AFTER = 2

/** The home list: what needs you, then every host with its session → tab → pane groups. Stateless. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
  state: HomeUiState,
  snackbar: SnackbarHostState,
  onEvent: (HomeUiEvent) -> Unit,
  onOpenSettings: () -> Unit,
  modifier: Modifier = Modifier,
) {
  var dialog by remember { mutableStateOf<SessionDialog?>(null) }
  var filter by rememberSaveable { mutableStateOf("") }
  val listState = rememberLazyListState()
  val screenStart = rememberScreenStart()
  val haptics = LocalHapticFeedback.current
  val hapticsOn = LocalSettings.current.haptics
  val reorder = remember(listState) {
    HostReorderState(listState) { id, before ->
      if (hapticsOn) haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
      onEvent(HomeUiEvent.MoveHost(id, before))
    }
  }
  val hosts = arrange(state.hosts, reorder.order)
  val currentHosts by rememberUpdatedState(hosts)
  SettleReorder(reorder, state.hosts.map { it.id })
  // The sessions list always opens at its top: that is where "Needs you" sits, and jumping
  // down to a busy host hid exactly what the person opened the app to answer.
  val now = if (state.view == HomeView.AGENTS) rememberMinuteClock() else 0L
  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = Colors.bg,
    snackbarHost = { SnackbarHost(snackbar) },
    contentWindowInsets = WindowInsets(0),
  ) { padding ->
    val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    PullToRefreshBox(
      isRefreshing = state.refreshing,
      onRefresh = { onEvent(HomeUiEvent.Refresh) },
      modifier = Modifier.fillMaxSize().padding(padding),
    ) {
      LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = Space.l, end = Space.l, top = top + Space.s, bottom = bottom + Space.xl),
      ) {
        homeItems(
          state = state,
          hosts = hosts,
          reorder = reorder,
          currentIds = { currentHosts.map { it.id } },
          screenStart = screenStart,
          onEvent = onEvent,
          onOpenSettings = onOpenSettings,
          filter = filter,
          onFilter = { filter = it },
          now = now,
          onSessionDialog = { dialog = it },
        )
      }
    }
  }
  state.editor?.let { editor -> HostEditorSheet(editor, state.terminalThemes, onEvent) }
  SessionDialogs(dialog, onDismiss = { dialog = null }, onEvent = onEvent)
}

/** Lets the engine's order take over once it agrees with the drop, or after it has had its moment. */
@Composable
private fun SettleReorder(reorder: HostReorderState, engineIds: List<String>) {
  LaunchedEffect(reorder.order, engineIds, reorder.dragging) {
    if (reorder.dragging == null && reorder.order != null) {
      if (reorder.order != engineIds) delay(SETTLE_MS)
      reorder.settle()
    }
  }
}

/**
 * The list body: the header and the view switch, then either the agents or — in the panes view —
 * the battery hint, what needs you, what is running, and the hosts in [hosts] order. Each host is
 * a run of items — its header, then one per session, tab and pane — so a host with many panes
 * composes only the rows on screen. Items rise in one after another when the screen opens; later
 * changes slide rows into place.
 */
private fun LazyListScope.homeItems(
  state: HomeUiState,
  hosts: List<HostUi>,
  reorder: HostReorderState,
  currentIds: () -> List<String>,
  screenStart: Long,
  onEvent: (HomeUiEvent) -> Unit,
  onOpenSettings: () -> Unit,
  filter: String,
  onFilter: (String) -> Unit,
  now: Long,
  onSessionDialog: (SessionDialog) -> Unit,
) {
  item(key = KEY_HEADER) {
    Header(onAdd = { onEvent(HomeUiEvent.AddHostClicked) }, onOpenSettings, Modifier.appear(0, screenStart))
  }
  item(key = KEY_SWITCH) {
    Box(Modifier.padding(top = Space.m)) {
      HomeViewSwitch(state.view, onEvent, Modifier.appear(1, screenStart))
    }
  }
  if (state.view == HomeView.AGENTS) {
    agentsBody(state, filter, onFilter, now, screenStart, onEvent, onOpenSettings)
    return
  }
  val lead = leadKeys(state)
  lead.forEachIndexed { index, key ->
    when (key) {
      KEY_BATTERY -> item(key = key) {
        Box(Modifier.padding(top = Space.m)) {
          BatteryHint(
            visible = true,
            onAllow = { onEvent(HomeUiEvent.AllowBattery) },
            onDismiss = { onEvent(HomeUiEvent.DismissBatteryHint) },
          )
        }
      }
      KEY_NEEDS_YOU -> item(key = key) {
        Box(Modifier.padding(top = Space.m)) {
          NeedsYou(state.inbox, state.openingBlockId, onEvent, Modifier.appear(index + LEAD_APPEAR_AFTER, screenStart))
        }
      }
      KEY_WORKING -> item(key = key) {
        Box(Modifier.padding(top = Space.m)) {
          WorkingNow(
            state.working,
            state.openingBlockId,
            onEvent,
            Modifier.appear(index + LEAD_APPEAR_AFTER, screenStart),
          )
        }
      }
      KEY_EMPTY -> item(key = key) {
        Box(Modifier.padding(top = Space.m)) {
          EmptyState(
            onAdd = { onEvent(HomeUiEvent.AddHostClicked) },
            onOpenSettings = onOpenSettings,
            modifier = Modifier.appear(index + LEAD_APPEAR_AFTER, screenStart),
          )
        }
      }
    }
  }
  val firstHost = lead.size + LEAD_APPEAR_AFTER
  hosts.forEachIndexed { i, host ->
    hostItems(host, state, reorder, currentIds, firstHost + i, screenStart, onEvent, onSessionDialog)
  }
}

/** The agents page: every pane grouped by what it is doing, or the first step when there is no server. */
@Suppress("LongParameterList") // one list body, as many inputs as the list has
private fun LazyListScope.agentsBody(
  state: HomeUiState,
  filter: String,
  onFilter: (String) -> Unit,
  now: Long,
  screenStart: Long,
  onEvent: (HomeUiEvent) -> Unit,
  onOpenSettings: () -> Unit,
) {
  // A first run has no agents to list: the same first step as the panes view, not an empty page.
  if (state.hosts.isEmpty()) {
    firstRun(onEvent, onOpenSettings, screenStart)
    return
  }
  agentsItems(state.agents, filter, onFilter, state.openingBlockId, state.unread, now, screenStart, onEvent)
}

/** A first run's one card: add a server, or turn on the built-in node that reaches one. */
private fun LazyListScope.firstRun(onEvent: (HomeUiEvent) -> Unit, onOpenSettings: () -> Unit, screenStart: Long) {
  item(key = KEY_EMPTY) {
    Box(Modifier.padding(top = Space.m)) {
      EmptyState(
        onAdd = { onEvent(HomeUiEvent.AddHostClicked) },
        onOpenSettings = onOpenSettings,
        modifier = Modifier.appear(LEAD_APPEAR_AFTER, screenStart),
      )
    }
  }
}

/** One host card, as the items it is drawn from: its header, then its rows. */
private fun LazyListScope.hostItems(
  host: HostUi,
  state: HomeUiState,
  reorder: HostReorderState,
  currentIds: () -> List<String>,
  appearIndex: Int,
  screenStart: Long,
  onEvent: (HomeUiEvent) -> Unit,
  onSessionDialog: (SessionDialog) -> Unit,
) {
  val rows = hostRows(host)
  val handle = Modifier.pointerInput(host.id) {
    detectDragGesturesAfterLongPress(
      onDragStart = { reorder.start(host.id, currentIds()) },
      onDrag = { change, delta ->
        change.consume()
        reorder.drag(delta.y)
      },
      onDragEnd = reorder::end,
      onDragCancel = reorder::end,
    )
  }
  item(key = host.id) {
    HostHeader(
      host = host,
      edge = if (host.collapsed || rows.isEmpty()) CardEdge.SINGLE else CardEdge.TOP,
      busy = state.busyHostId == host.id || state.busyChatHostId == host.id,
      onEvent = onEvent,
      dragHandle = handle,
      modifier = Modifier.padding(top = Space.m).appear(appearIndex, screenStart).then(dragLift(host.id, reorder)),
    )
  }
  rows.forEachIndexed { i, row ->
    item(key = row.key(host.id)) {
      val edge = if (i == rows.lastIndex) CardEdge.BOTTOM else CardEdge.MIDDLE
      val placed = Modifier.appear(appearIndex, screenStart).then(dragLift(host.id, reorder))
        .then(if (reorder.dragging == host.id) Modifier else settleInPlace())
      HostRowItem(row, host, state, edge, placed, onEvent, onSessionDialog)
    }
  }
}

/** One row of a host card, drawn as what it is: a session, a tab, or a pane. */
@Composable
private fun HostRowItem(
  row: HostRow,
  host: HostUi,
  state: HomeUiState,
  edge: CardEdge,
  modifier: Modifier,
  onEvent: (HomeUiEvent) -> Unit,
  onSessionDialog: (SessionDialog) -> Unit,
) {
  when (row) {
    HostRow.Empty -> EmptyHostRow(
      host,
      edge,
      onConnect = { onEvent(HomeUiEvent.Connect(host.id)) },
      modifier = modifier,
    )
    is HostRow.Session -> SwipeableSessionRow(
      session = row.session,
      edge = edge,
      stale = host.stale,
      onToggle = { onEvent(HomeUiEvent.ToggleSession(host.id, row.session.id)) },
      onClose = { onSessionDialog(SessionDialog.Close(host.id, row.session)) },
      onRename = { onSessionDialog(SessionDialog.Rename(host.id, row.session)) },
      modifier = modifier,
    )
    is HostRow.Tab -> TabRow(
      tab = row.tab,
      stale = host.stale,
      edge = edge,
      onToggle = { onEvent(HomeUiEvent.ToggleTab(host.id, row.session.id, row.tab.id)) },
      modifier = modifier,
    )
    is HostRow.Pane -> PaneRow(
      pane = row.pane,
      opening = state.openingBlockId == row.pane.blockId,
      stale = host.stale,
      edge = edge,
      onClick = { onEvent(HomeUiEvent.OpenPane(row.pane)) },
      modifier = modifier,
    )
  }
}

/**
 * The one gesture that moves a host card: every row of the dragged card carries the same
 * translation, so the card moves as one while the list reorders around it.
 */
private fun dragLift(hostId: String, reorder: HostReorderState): Modifier = if (reorder.dragging == hostId) {
  Modifier.zIndex(DRAG_Z).graphicsLayer { translationY = reorder.offsetOf(hostId) }
} else {
  Modifier
}

/** A list item that fades in, fades out, and springs to its new place when the list around it changes. */
private fun LazyItemScope.settleInPlace(): Modifier = Modifier.animateItem(
  fadeInSpec = Motion.enter(),
  fadeOutSpec = Motion.leave(),
  placementSpec = Motion.settle(),
)

@Composable
private fun Header(onAdd: () -> Unit, onOpenSettings: () -> Unit, modifier: Modifier = Modifier) {
  Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier.fillMaxWidth()) {
    Text("Rexa", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Colors.ink)
    Spacer(Modifier.weight(1f))
    IconButton(onClick = onOpenSettings, modifier = Modifier.pressScale(ICON_PRESS)) {
      Icon(Icons.Default.Settings, contentDescription = "Settings", tint = Colors.muted)
    }
    IconButton(onClick = onAdd, modifier = Modifier.pressScale(ICON_PRESS)) {
      Icon(Icons.Default.Add, contentDescription = "Add server", tint = Colors.accent)
    }
  }
}

/** The programs waiting on you, grouped in one card above the hosts. */
@Composable
private fun NeedsYou(
  items: List<InboxUi>,
  opening: String?,
  onEvent: (HomeUiEvent) -> Unit,
  modifier: Modifier = Modifier,
) {
  Column(modifier) {
    SectionTitle("Needs you")
    Spacer(Modifier.height(Space.s))
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.card)).background(Colors.surface)) {
      items.forEachIndexed { i, item ->
        if (i > 0) HorizontalDivider(color = Colors.line, modifier = Modifier.padding(horizontal = Space.l))
        InboxCard(item, opening = opening == item.blockId, onEvent)
      }
    }
  }
}

@Composable
internal fun SectionTitle(text: String) {
  Text(
    text,
    fontSize = 13.sp,
    fontWeight = FontWeight.SemiBold,
    color = Colors.muted,
    modifier = Modifier.padding(top = Space.s),
  )
}

/** First run: a terminal prompt badge, what to type, the one button that matters, and the
 *  optional step that reaches a Mac on mobile data without the Tailscale app. */
@Composable
private fun EmptyState(onAdd: () -> Unit, onOpenSettings: () -> Unit, modifier: Modifier = Modifier) {
  Column(
    modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.card)).background(Colors.surface)
      .padding(Space.xl),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Box(
      Modifier.size(56.dp).clip(RoundedCornerShape(Radius.chip)).background(Colors.badge),
      contentAlignment = Alignment.Center,
    ) {
      Text(">_", fontFamily = MonoFamily, fontWeight = FontWeight.Bold, color = Colors.badgeInk, fontSize = 22.sp)
    }
    Spacer(Modifier.height(Space.l))
    Text("No servers yet", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Colors.ink)
    Spacer(Modifier.height(Space.s))
    Text(
      "Add your Rex server by its tailnet name (name.tailxxxx.ts.net), " +
        "a 100.x address with a port, or a full https:// URL.",
      fontSize = 14.sp,
      color = Colors.muted,
      lineHeight = 20.sp,
      textAlign = TextAlign.Center,
    )
    Spacer(Modifier.height(Space.l))
    Button(onClick = onAdd) { Text("Add server") }
    Spacer(Modifier.height(Space.s))
    Text(
      "On mobile data, or without the Tailscale app? Turn on the built-in Tailscale node first.",
      modifier = Modifier.clickable(onClick = onOpenSettings),
      color = Colors.accent,
      fontSize = 12.sp,
      textAlign = TextAlign.Center,
    )
  }
}
