package dev.namnv.rexc.presentation.chat

import android.widget.Toast as AndroidToast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.namnv.rexc.core.ui.theme.Colors
import dev.namnv.rexc.core.ui.theme.MonoFamily
import dev.namnv.rexc.core.ui.theme.Radius
import dev.namnv.rexc.core.ui.theme.Space
import dev.namnv.rexc.navigation.PaneChat
import dev.namnv.rexc.presentation.common.AgentBadge
import dev.namnv.rexc.presentation.common.pressScale
import dev.namnv.rexc.presentation.home.stateLabel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import uniffi.rexc_ffi.ProgramState

/** The other panes of this tab and what picking one does: the switcher's first section. */
@Immutable
data class TabSwitch(
  val siblings: ImmutableList<PaneSibling> = persistentListOf(),
  val currentBlockId: String = "",
  val onPick: (PaneSibling) -> Unit = {},
)

/** One of the person's own messages, for the switcher's "my messages" section. */
@Immutable
data class MyMessage(val id: String, val text: String, val atMs: Long)

/** Another agent that is working or waiting right now, this pane excluded. */
@Immutable
data class AgentSwitch(
  val hostId: String,
  val sessionId: String,
  val blockId: String,
  val name: String,
  val sessionLabel: String,
  val windowLabel: String,
  val windowId: String,
  val app: String?,
  val state: ProgramState?,
  val detail: String?,
) {
  /** The page this row opens: the same key the home list builds for that pane. */
  fun toKey(): PaneChat = PaneChat(
    hostId = hostId,
    sessionId = sessionId,
    blockId = blockId,
    blockLabel = name,
    windowLabel = windowLabel,
    sessionLabel = sessionLabel,
    windowId = windowId,
  )
}

/**
 * One desktop pane's conversation, in the chat screen's visual language. Nothing here writes
 * to the pane's transcript: the page follows what the agent already said, and what you send is
 * typed into the pane's prompt, exactly as if you were at the desktop keyboard. So there is no
 * approval card — the pane's own dialog stays the place where tools are allowed or denied.
 * The top bar names the pane it follows and shows the pane's own state, which is the desktop's
 * answer to "is it working", not this reader's.
 */
@Suppress("LongParameterList", "LongMethod") // one composition, top bar to composer
@Composable
fun PaneChatScreen(
  model: ChatUiModel,
  title: String,
  /** The Rex session the pane lives in: what the notification named, shown so the page is known. */
  session: String = "",
  status: PaneStatus?,
  working: Boolean = status?.state == ProgramState.WORKING,
  older: OlderState = OlderState(),
  onLoadOlder: () -> Unit = {},
  images: ComposerImages = ComposerImages(),
  prompt: PanePromptHost = PanePromptHost(),
  tab: TabSwitch = TabSwitch(),
  /** The other agents working or waiting right now, for the switcher's second section. */
  agents: ImmutableList<AgentSwitch> = persistentListOf(),
  onOpenAgent: (AgentSwitch) -> Unit = {},
  /** The session's sub-agents, listed under the timeline; a tap opens one, read-only. */
  subagents: List<ChatAgent> = emptyList(),
  onOpenSubagent: (ChatAgent) -> Unit = {},
  /** A sub-agent's conversation is read-only: the composer and the prompt bar are not shown. */
  readOnly: Boolean = false,
  onSend: (String) -> Unit,
  onComposerChange: (String) -> Unit,
  onRetry: (ChatEcho) -> Unit = {},
  onInterrupt: (Boolean) -> Unit = {},
  onKeys: (List<String>) -> Unit = {},
  onReload: () -> Unit = {},
  onOpenTerminal: () -> Unit = {},
  onBack: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val settled = settleStatus(status, working)
  // Arriving from the terminal starts with the keyboard down: a keyboard left up from the grid
  // would cover half the page, and this page is for reading first.
  val keyboard = LocalSoftwareKeyboardController.current
  LaunchedEffect(Unit) { keyboard?.hide() }
  // The switcher: one sheet over the conversation with everything worth jumping to.
  var switcher by remember { mutableStateOf(false) }
  // The row the message list asked for; the timeline scrolls to it and clears it.
  var jumpTarget by remember { mutableStateOf<String?>(null) }
  val myMessages = remember(model.items) { myMessagesOf(model.items) }
  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = Colors.bg,
    contentWindowInsets = WindowInsets(0),
  ) { padding ->
    Column(
      Modifier.fillMaxSize().padding(padding).statusBarsPadding().imePadding().navigationBarsPadding(),
    ) {
      PaneChatTopBar(
        title = title,
        session = session,
        status = settled,
        model = model.model,
        effort = model.effort,
        cwd = model.cwd,
        working = working,
        onSwitch = { switcher = true },
        onBack = onBack,
        onOpenTerminal = onOpenTerminal,
        onReload = onReload,
        onInterrupt = onInterrupt,
      )
      HorizontalDivider(thickness = Dp.Hairline, color = Colors.line)
      // Until a real message is in, an older page has nothing to go above: the loading note
      // and the hidden history marker are not messages, and asking too early makes the reader
      // page from a window it has not settled yet.
      val hasMessages = model.items.any { it.kind != "note" && it.kind != "history" }
      ChatTimeline(
        items = model.items,
        modifier = Modifier.weight(1f),
        echoes = model.echoes,
        working = working,
        livePreview = model.livePreview,
        cwd = model.cwd,
        onRetry = onRetry,
        header = if (older.end || !hasMessages) {
          null
        } else {
          { OlderRow(loading = older.loading) }
        },
        onLoadOlder = onLoadOlder,
        jump = TimelineJump(jumpTarget) { jumpTarget = null },
      ) { EmptyPaneChat(opening = model.opening, pending = model.pending) }
      // The running sub-agents sit under the conversation: a tap follows one in place.
      if (subagents.isNotEmpty()) SubAgentStrip(subagents, onOpenSubagent)
      if (!readOnly) {
        // Nothing could be parsed as a dialog, but the pane is waiting on one: the generic keys
        // are still worth offering rather than a screen that looks idle.
        if (prompt.view == null && status?.state == ProgramState.BLOCKED) {
          PanePromptFallback(pending = prompt.pending, onKeys = onKeys)
        }
        PanePromptBar(prompt)
        // The bar already carries the notice while a prompt is up; one copy is enough.
        if (prompt.view == null) model.notice?.let { NoticeLine(it) }
        ChatComposer(
          text = model.composerText,
          placeholder = "Type into the pane…",
          onChange = onComposerChange,
          onSend = { onSend(model.composerText) },
          images = images,
        )
      } else {
        model.notice?.let { NoticeLine(it) }
      }
    }
  }
  PaneChatSwitcher(
    open = switcher,
    tab = tab,
    agents = agents,
    messages = myMessages,
    onClose = { switcher = false },
    onOpenAgent = onOpenAgent,
    onJump = { jumpTarget = it },
  )
}

/**
 * The session's sub-agents, under the conversation: what each was told to do, a dot while it
 * runs. A tap opens that sub-agent's own conversation; the strip scrolls sideways when the
 * session spawned many.
 */
@Composable
private fun SubAgentStrip(agents: List<ChatAgent>, onOpen: (ChatAgent) -> Unit) {
  // Running first: the finished ones stay for a while as a record of what ran.
  val ordered = remember(agents) { agents.sortedBy { it.finished } }
  LazyRow(
    modifier = Modifier.fillMaxWidth().padding(horizontal = Space.m, vertical = Space.xs),
    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(Space.xs),
  ) {
    items(ordered, key = { it.id }) { agent ->
      Row(
        Modifier
          .clip(RoundedCornerShape(Radius.chip))
          .background(Colors.surface)
          .border(Dp.Hairline, Colors.line, RoundedCornerShape(Radius.chip))
          .clickable { onOpen(agent) }
          .padding(horizontal = Space.s, vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(if (agent.finished) Colors.muted else Colors.accent))
        Column(Modifier.padding(start = Space.xs)) {
          Text(
            agent.description.ifBlank { agent.agentType.ifBlank { "Sub-agent" } },
            color = Colors.ink,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          if (agent.agentType.isNotBlank()) {
            Text(
              if (agent.finished) "${agent.agentType} · done" else "${agent.agentType} · running",
              color = Colors.muted,
              fontSize = 11.sp,
              fontFamily = MonoFamily,
              maxLines = 1,
            )
          }
        }
      }
    }
  }
}

/** The person's own messages in this conversation, newest first: the switcher's third section. */
private fun myMessagesOf(items: List<ChatItem>): List<MyMessage> = items
  .filter { it.kind == ChatKind.USER && it.text.isNotBlank() }
  .map { MyMessage(it.id, it.text.trim(), it.atMs) }
  .asReversed()

/** Shows the switcher while [open], handing each pick back to the conversation. */
@Composable
private fun PaneChatSwitcher(
  open: Boolean,
  tab: TabSwitch,
  agents: ImmutableList<AgentSwitch>,
  messages: List<MyMessage>,
  onClose: () -> Unit,
  onOpenAgent: (AgentSwitch) -> Unit,
  onJump: (String) -> Unit,
) {
  if (!open) return
  PaneSwitchSheet(
    tab = tab,
    agents = agents,
    messages = messages,
    onPick = { pane ->
      onClose()
      tab.onPick(pane)
    },
    onAgent = { agent ->
      onClose()
      onOpenAgent(agent)
    },
    onMessage = { id ->
      onClose()
      onJump(id)
    },
    onDismiss = onClose,
  )
}

/**
 * Back, which pane this is, what its agent runs at and what it is doing, the other panes in the
 * same tab, and the two controls that matter from a phone: its terminal, and stop or reload.
 */
@Suppress("LongParameterList") // the bar's surface: what it names, and the four controls on it
@Composable
private fun PaneChatTopBar(
  title: String,
  session: String,
  status: PaneStatus?,
  model: String?,
  effort: String?,
  cwd: String,
  working: Boolean,
  onSwitch: () -> Unit,
  onBack: () -> Unit,
  onOpenTerminal: () -> Unit,
  onReload: () -> Unit,
  onInterrupt: (Boolean) -> Unit,
) {
  Row(
    Modifier.fillMaxWidth().background(Colors.bg).padding(end = Space.l),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    IconButton(onClick = onBack, modifier = Modifier.pressScale(ICON_PRESS)) {
      Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Colors.control)
    }
    Column(Modifier.weight(1f), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(1.dp)) {
      Text(
        title,
        color = Colors.ink,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      // The session first, then what the agent is doing: a notification names the session, so
      // the page has to name it too — otherwise several similar panes cannot be told apart.
      val line = listOfNotNull(
        session.takeIf { it.isNotBlank() },
        statusWord(status?.state),
        modelName(model),
        effort?.takeIf { it.isNotBlank() }?.let { "$it effort" },
        cwdName(cwd),
      ).joinToString(" · ")
      if (line.isNotBlank()) {
        Text(line, color = Colors.muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
    }
    // One switcher for the three things a conversation is entered from: its tab's other panes,
    // the agents working elsewhere right now, and the person's own messages in this one.
    IconButton(onClick = onSwitch, modifier = Modifier.pressScale(ICON_PRESS)) {
      Icon(Icons.Default.SwapHoriz, contentDescription = "Switch pane, agent or message", tint = Colors.control)
    }
    IconButton(onClick = onOpenTerminal, modifier = Modifier.pressScale(ICON_PRESS)) {
      Text(">_", color = Colors.control, fontFamily = MonoFamily, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
    if (working) {
      StopControl(onInterrupt)
    } else {
      IconButton(onClick = onReload, modifier = Modifier.pressScale(ICON_PRESS)) {
        Text("↻", color = Colors.control, fontSize = 18.sp)
      }
    }
    PaneStatusBadge(status)
  }
}

/**
 * Stop: a tap sends Escape, which ends the turn and leaves the agent alive. A long press offers
 * Ctrl-C, which can end the agent process, so it asks first. Making them equal would invite the
 * destructive one by accident.
 */
@Composable
private fun StopControl(onInterrupt: (Boolean) -> Unit) {
  var confirm by remember { mutableStateOf(false) }
  Box(
    Modifier.size(40.dp).clip(CircleShape)
      .combinedClickable(onClick = { onInterrupt(false) }, onLongClick = { confirm = true }),
    contentAlignment = Alignment.Center,
  ) {
    Icon(Icons.Filled.Stop, contentDescription = "Stop, long press to force quit", tint = Colors.danger)
  }
  if (confirm) {
    AlertDialog(
      onDismissRequest = { confirm = false },
      title = { Text("Force quit the agent?") },
      text = {
        Text(
          "Ctrl-C can exit the agent process and end this session. The conversation stays on the " +
            "computer, but the agent stops running.\n\nA tap on Stop interrupts the current turn without this.",
        )
      },
      confirmButton = {
        TextButton(onClick = {
          confirm = false
          onInterrupt(true)
        }) { Text("Force quit") }
      },
      dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
    )
  }
}

/**
 * The keys worth offering when a pane waits on a dialog that could not be read as options:
 * Confirm, the first two numbered choices and Esc, sent exactly as the desktop keys would be.
 */
@Composable
private fun PanePromptFallback(pending: String?, onKeys: (List<String>) -> Unit) {
  Row(
    Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.xs)
      .clip(RoundedCornerShape(Radius.card)).background(Colors.surface)
      .border(Dp.Hairline, Colors.amber.copy(alpha = 0.45f), RoundedCornerShape(Radius.card))
      .padding(horizontal = Space.m, vertical = Space.s),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(Space.xs),
  ) {
    Text("!", color = Colors.amber, fontWeight = FontWeight.Bold, fontSize = 13.sp)
    Text(
      "Agent is waiting",
      modifier = Modifier.weight(1f),
      color = Colors.amber,
      fontSize = 12.sp,
      fontWeight = FontWeight.SemiBold,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
    FallbackChip("Confirm", listOf("Enter"), pending, onKeys)
    FallbackChip("1", listOf("1", "Enter"), pending, onKeys)
    FallbackChip("2", listOf("2", "Enter"), pending, onKeys)
    FallbackChip("Esc", listOf("Escape"), pending, onKeys)
  }
}

@Composable
private fun FallbackChip(label: String, keys: List<String>, pending: String?, onKeys: (List<String>) -> Unit) {
  val busy = pending != null
  val tapped = pending == keys.joinToString(" ")
  Text(
    label,
    modifier = Modifier.clip(RoundedCornerShape(Radius.chip))
      .clickable(enabled = !busy) { onKeys(keys) }
      .padding(horizontal = Space.s, vertical = 4.dp),
    color = if (busy && !tapped) Colors.muted else Colors.amber,
    fontSize = 12.sp,
    fontWeight = FontWeight.SemiBold,
  )
}

/**
 * The status the page shows, with the conversation's own working state settled over the
 * host's: the host's program status can keep saying "working" after a turn ended (finished
 * background tasks leave records open), so once the transcript says the turn is over the page
 * stops showing working. A pane waiting on a dialog stays "needs you" either way.
 */
internal fun settleStatus(status: PaneStatus?, working: Boolean): PaneStatus? {
  val state = status?.state
  return when {
    state == ProgramState.BLOCKED -> status
    working -> (status ?: PaneStatus(null, null)).copy(state = ProgramState.WORKING)
    state == ProgramState.WORKING -> status?.copy(state = ProgramState.DONE)
    else -> status
  }
}

/** The state as the person reads it, never the protocol's own word. */
private fun statusWord(state: ProgramState?): String? = when (state) {
  ProgramState.WORKING -> "working"
  ProgramState.BLOCKED -> "needs you"
  ProgramState.DONE -> "done"
  ProgramState.ERROR -> "failed"
  ProgramState.IDLE -> "online"
  else -> null
}

/** The last folder of the working directory, which is what a person recognizes. */
private fun cwdName(cwd: String): String? = cwd.trim().trimEnd('/').split('/').lastOrNull()?.takeIf { it.isNotBlank() }

/**
 * The switcher: the other panes of this tab, the agents working or waiting elsewhere right now,
 * and the person's own messages in this conversation. One sheet keeps the top bar to a single
 * icon; each section is left out when it has nothing to offer.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun PaneSwitchSheet(
  tab: TabSwitch,
  agents: ImmutableList<AgentSwitch>,
  messages: List<MyMessage>,
  onPick: (PaneSibling) -> Unit,
  onAgent: (AgentSwitch) -> Unit,
  onMessage: (String) -> Unit,
  onDismiss: () -> Unit,
) {
  ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Colors.surface) {
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = SWITCHER_MAX_HEIGHT)) {
      if (tab.siblings.isNotEmpty()) {
        item(key = "tab-title") { SheetTitle("This tab") }
        items(tab.siblings, key = { "tab:${it.blockId}" }) { pane ->
          SheetRow(
            badge = { AgentBadge(pane.app, pane.state, BADGE_SIZE) },
            title = pane.name,
            detail = pane.state?.let { stateLabel(it, null) },
            trailing = if (pane.blockId == tab.currentBlockId) "Current" else null,
            onClick = { if (pane.blockId != tab.currentBlockId) onPick(pane) },
          )
        }
      }
      if (agents.isNotEmpty()) {
        item(key = "agents-title") { SheetTitle("Working now") }
        items(agents, key = { "agent:${it.hostId}:${it.blockId}" }) { agent ->
          SheetRow(
            badge = { AgentBadge(agent.app, agent.state, BADGE_SIZE) },
            title = agent.name,
            detail = listOfNotNull(
              agent.sessionLabel.takeIf { it.isNotBlank() },
              agent.detail?.takeIf { it.isNotBlank() },
            ).joinToString(" · "),
            trailing = agent.state?.let { stateLabel(it, null) },
            onClick = { onAgent(agent) },
          )
        }
      }
      if (messages.isNotEmpty()) {
        item(key = "messages-title") { SheetTitle("My messages") }
        items(messages, key = { "message:${it.id}" }) { message ->
          SheetRow(
            badge = null,
            title = message.text.lineSequence().firstOrNull()?.trim().orEmpty(),
            detail = sheetTime(message.atMs),
            trailing = null,
            onClick = { onMessage(message.id) },
          )
        }
      }
    }
  }
}

@Composable
private fun SheetTitle(text: String) {
  Text(
    text,
    modifier = Modifier.padding(start = Space.l, end = Space.l, top = Space.m, bottom = Space.xs),
    color = Colors.muted,
    fontSize = 11.sp,
    fontWeight = FontWeight.SemiBold,
  )
}

/** One row of the switcher: a badge, a name, a muted second line, and an optional trailer. */
@Composable
private fun SheetRow(
  badge: (@Composable () -> Unit)?,
  title: String,
  detail: String?,
  trailing: String?,
  onClick: () -> Unit,
) {
  Row(
    Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = Space.l, vertical = Space.s),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(Space.s),
  ) {
    if (badge != null) badge()
    Column(Modifier.weight(1f)) {
      Text(title, color = Colors.ink, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
      if (!detail.isNullOrBlank()) {
        Text(detail, color = Colors.muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
    }
    if (trailing != null) Text(trailing, color = Colors.muted, fontSize = 11.sp)
  }
}

/** The clock time of a message, in the phone's own zone. */
private fun sheetTime(atMs: Long): String = if (atMs <= 0) {
  ""
} else {
  SHEET_TIME.format(Instant.ofEpochMilli(atMs).atZone(ZoneId.systemDefault()))
}

private val SHEET_TIME = DateTimeFormatter.ofPattern("HH:mm")

/** The sheet stops short of the screen top so the conversation stays in sight. */
private val SWITCHER_MAX_HEIGHT = 560.dp

/**
 * What runs in the pane, as its badge alone: the mark, and the program's state as the dot on its
 * corner — amber and pinging while it waits, blue and breathing while it works, green when done,
 * none while idle. Words like "waiting for you" would take the room the pane's name needs, so a
 * tap (or a long press) says the program and its state instead.
 */
@Composable
private fun PaneStatusBadge(status: PaneStatus?) {
  val app = status?.app?.takeIf { it.isNotBlank() }
  val state = status?.state
  if (app == null && state == null) return
  val context = LocalContext.current
  val stateWord = state?.let { stateWord(it).ifBlank { IDLE_WORD } }
  val say = {
    val name = listOfNotNull(app ?: NO_PROGRAM, stateWord).joinToString(" · ")
    AndroidToast.makeText(context, name, AndroidToast.LENGTH_SHORT).show()
  }
  AgentBadge(
    app = app,
    state = state,
    size = BADGE_SIZE,
    modifier = Modifier.combinedClickable(onClick = say, onLongClick = say),
  )
}

/**
 * The state as the person reads it — waiting for you, working, done, failed, idle — never the
 * protocol's own word: a blocked pane says it is waiting, not that it is "blocked".
 */
private fun stateWord(state: ProgramState): String = stateLabel(state, kind = null).ifBlank { "idle" }

/**
 * The top row while a page of earlier messages is on its way. The list asks for the page when
 * the person scrolls this row into view; a conversation that was loaded whole never gets it,
 * and once the beginning is reached the engine's marker removes it.
 */
@Composable
private fun OlderRow(loading: Boolean) {
  Box(Modifier.fillMaxWidth().padding(vertical = Space.xs), contentAlignment = Alignment.Center) {
    if (loading) {
      Text("Loading earlier messages…", color = Colors.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
  }
}

/** Before the reader has anything: opening it on the host, a fresh agent awaiting its first
 *  message, or waiting for its first messages to arrive. */
@Composable
private fun EmptyPaneChat(opening: Boolean, pending: Boolean) {
  Column(
    modifier = Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.xl),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    if (opening) {
      CircularProgressIndicator(
        modifier = Modifier.size(14.dp).padding(bottom = Space.s),
        strokeWidth = 1.5.dp,
        color = Colors.muted,
      )
    }
    val text = when {
      opening -> "Opening the pane's conversation…"
      // The agent is running but has taken no message yet; the transcript starts with the
      // first one, and the message typed here goes straight into the pane.
      pending -> "A fresh agent, waiting for its first message. Say something below."
      else -> "Following the pane. Its conversation shows up here as it happens."
    }
    Text(
      text,
      color = Colors.muted,
      fontSize = 13.sp,
      textAlign = TextAlign.Center,
    )
  }
}

private const val ICON_PRESS = 0.85f
private const val IDLE_WORD = "idle"
private const val NO_PROGRAM = "No program"
private val BADGE_SIZE = 26.dp
