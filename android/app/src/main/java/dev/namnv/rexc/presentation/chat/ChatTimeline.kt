@file:Suppress("TooManyFunctions") // one composable per row kind

package dev.namnv.rexc.presentation.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.widget.Toast
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.namnv.rexc.core.ui.theme.Colors
import dev.namnv.rexc.core.ui.theme.MonoFamily
import dev.namnv.rexc.core.ui.theme.Radius
import dev.namnv.rexc.core.ui.theme.Space
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * A conversation read top to bottom: a bubble of yours and the agent's prose. The chat screen
 * and the pane chat screen both read a timeline this way; only their chrome and their composer
 * differ. Long-press selects text (the platform's own handles and Copy), and while a selection
 * is up the list does not scroll under the finger.
 */
@Suppress("LongParameterList") // the timeline's surface: both chat screens hand it what they have
@Composable
fun ChatTimeline(
  items: ImmutableList<ChatItem>,
  modifier: Modifier = Modifier,
  listState: LazyListState = rememberLazyListState(),
  echoes: List<ChatEcho> = emptyList(),
  working: Boolean = false,
  livePreview: String? = null,
  /** The conversation's directory, so tool paths read relative to it as on the desktop. */
  cwd: String = "",
  onRetry: (ChatEcho) -> Unit = {},
  /** Drawn above the oldest entry: the way back into earlier history, or that there is none. */
  header: (@Composable () -> Unit)? = null,
  /**
   * Asks for a page of earlier messages. The list calls it while the person scrolls at the very
   * top — not when a page lands, which herdr-chat also refuses: chaining on arrival kept loading
   * pages nobody had asked to read, and on a slow link that reads as the list never settling.
   */
  onLoadOlder: (() -> Unit)? = null,
  /** A row the person picked from the message list; the list scrolls to it once. */
  jump: TimelineJump = TimelineJump(),
  empty: @Composable () -> Unit,
) {
  // The list is filtered and folded once, before anything is drawn: tool activity becomes a
  // summary line, a subagent a card, and a notice settles the card it belongs to.
  val messages = remember(items, echoes) {
    buildList {
      addAll(timelineRows(items))
      echoes.forEach { add(TimelineRow.Echo(it)) }
    }
  }
  // The working row changes with the preview on every poll; the conversation's rows do not.
  val rows = remember(messages, working, livePreview) {
    if (working) messages + TimelineRow.Activity(livePreview) else messages
  }
  // The rows are laid out from the bottom up (newest first), so the first frame already shows the
  // newest entry and a message that arrives needs no scroll to be seen. Opening a conversation
  // therefore never scrolls — there is nowhere to scroll from.
  val reversed = remember(rows) { rows.asReversed() }
  // The list opens pinned to the newest entry and stays pinned while entries arrive, the way
  // herdr-chat sticks its timeline to the bottom; scrolling up releases it.
  val follow = followNewest(reversed.firstOrNull()?.key, listState, holdOn = jump.target)
  // A jump asked for from the message list: that row goes on screen, and the request is handed
  // back so the same row can be asked for again later.
  jumpOnRequest(jump, reversed, listState)
  // Paging up is the reader's move: a scroll that brings the top row into view asks for the
  // next page. A short conversation has no top row, and nothing is asked for one that fits.
  LaunchedEffect(listState, onLoadOlder, header) {
    if (onLoadOlder == null || header == null) return@LaunchedEffect
    snapshotFlow {
      val atTopRow = listState.layoutInfo.visibleItemsInfo.any { it.key == "older" }
      atTopRow to listState.isScrollInProgress
    }
      .distinctUntilChanged()
      .collect { (atTopRow, scrolling) ->
        if (atTopRow && scrolling) onLoadOlder()
      }
  }
  // One selection container for the whole list: a long press picks words, drags the handles, and
  // the system toolbar copies. The list keeps scrolling while a selection is up: a long press
  // during a scroll left the selection behind, and the list then refused to move at all.
  val selection = remember { SelectionState() }
  // Which tool runs are open lives here, not in the row: a live run's row is re-created as each
  // call lands (its list key names the last call), and an open run must stay open through that.
  var openRuns by rememberSaveable { mutableStateOf(setOf<String>()) }
  val toggleRun: (String) -> Unit = { runKey ->
    openRuns = if (runKey in openRuns) openRuns - runKey else openRuns + runKey
  }
  WithCopyReporting {
    Box(modifier.fillMaxWidth()) {
      SelectionContainer(state = selection, modifier = Modifier.fillMaxSize()) {
        LazyColumn(
          state = listState,
          modifier = Modifier.fillMaxSize(),
          reverseLayout = true,
          contentPadding = PaddingValues(horizontal = Space.l, vertical = Space.m),
          verticalArrangement = Arrangement.spacedBy(Space.s),
        ) {
          if (reversed.isEmpty()) item(key = "empty") { empty() }
          items(reversed, key = { it.key }) { row ->
            ChatRow(row, cwd, onRetry, openRuns, toggleRun)
          }
          // The list is reversed, so the last entry is the one drawn at the top.
          if (header != null) item(key = "older") { header() }
        }
      }
      NewestPill(follow, listState, Modifier.align(Alignment.BottomCenter).padding(bottom = Space.xl))
    }
  }
}

/** The way back to the newest entry: shown once the list is scrolled away or new ones arrived. */
@Composable
private fun NewestPill(follow: NewestFollow, listState: LazyListState, modifier: Modifier = Modifier) {
  if (follow.following && follow.unseen == 0) return
  val scope = rememberCoroutineScope()
  NewEntriesPill(
    count = follow.unseen,
    onClick = {
      // Jump straight to the newest entry: an animated scroll through a long conversation
      // would read as the list itself racing through every message in between.
      scope.launch { listState.scrollToItem(0) }
      follow.followAgain()
    },
    modifier = modifier,
  )
}

/**
 * Runs [content] under the system's floating text toolbar, made to say when a copy happened:
 * the selection vanishes and the text is on the clipboard, with nothing saying the tap landed.
 */
@Composable
private fun WithCopyReporting(content: @Composable () -> Unit) {
  val context = LocalContext.current
  val system = LocalTextToolbar.current
  val toolbar = remember(system, context) {
    CopyReportingToolbar(system) { Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show() }
  }
  CompositionLocalProvider(LocalTextToolbar provides toolbar, content = content)
}

/** The system's floating text toolbar, made to say when a copy happened. */
private class CopyReportingToolbar(
  private val system: TextToolbar,
  private val onCopied: () -> Unit,
) : TextToolbar {
  override val status: TextToolbarStatus get() = system.status

  override fun showMenu(
    rect: Rect,
    onCopyRequested: (() -> Unit)?,
    onPasteRequested: (() -> Unit)?,
    onCutRequested: (() -> Unit)?,
    onSelectAllRequested: (() -> Unit)?,
  ) {
    system.showMenu(
      rect,
      onCopyRequested?.let { copy ->
        {
          copy()
          onCopied()
        }
      },
      onPasteRequested,
      onCutRequested,
      onSelectAllRequested,
    )
  }

  override fun hide() = system.hide()
}

/** A row the person asked to see, from the conversation's message list. */
data class TimelineJump(val target: String? = null, val onDone: () -> Unit = {})

/** Puts the asked-for row on screen once, then hands the request back. */
@Composable
private fun jumpOnRequest(jump: TimelineJump, rows: List<TimelineRow>, listState: LazyListState) {
  LaunchedEffect(jump, rows) {
    val target = jump.target ?: return@LaunchedEffect
    val index = rows.indexOfFirst { it.key == target }
    if (index >= 0) listState.scrollToItem(index)
    jump.onDone()
  }
}

/** One row, drawn the way its kind reads best: a bubble, prose, a folded run, a card, a note. */
@Composable
private fun ChatRow(
  row: TimelineRow,
  cwd: String,
  onRetry: (ChatEcho) -> Unit,
  openRuns: Set<String>,
  onToggleRun: (String) -> Unit,
) {
  when (row) {
    is TimelineRow.User -> UserBubble(row.item)
    is TimelineRow.Echo -> EchoBubble(row.echo, onRetry)
    is TimelineRow.Agent -> AssistantText(row.item.text)
    is TimelineRow.Note -> NoteRow(row.item)
    is TimelineRow.Shell -> ShellRow(row)
    is TimelineRow.Command -> Box(Modifier.padding(start = Space.l)) { ToolCallRow(row.call, cwd) }
    is TimelineRow.Tools -> ToolRunRow(row, cwd, row.runKey in openRuns) { onToggleRun(row.runKey) }
    is TimelineRow.Subagent -> DelegationCardRow(
      title = inputField(row.call.inputJson, "description") ?: "Agent",
      detail = listOfNotNull(
        inputField(row.call.inputJson, "subagent_type"),
        modelName(inputField(row.call.inputJson, "model")),
      ).joinToString(" · "),
      kindWord = "Agent",
      call = row.call,
      notice = row.notice,
    )
    is TimelineRow.Workflow -> DelegationCardRow(
      title = inputField(row.call.inputJson, "name") ?: "Workflow",
      detail = inputField(row.call.inputJson, "description").orEmpty(),
      kindWord = "Workflow",
      call = row.call,
      notice = row.notice,
    )
    is TimelineRow.Question -> QuestionCardRow(row.call)
    is TimelineRow.Activity -> ActivityRow(row.preview)
  }
}

/**
 * An `AskUserQuestion` as a card of its own: what was asked, and once picked, the answer the
 * person gave. The agent's reply usually mentions the choice too, but this card is the record
 * of the question and the answer itself — the way the desktop transcript draws it.
 */
@Composable
private fun QuestionCardRow(call: ToolCall) {
  val asked = remember(call) { askedQuestions(call) }
  val answered = asked.any { it.answer != null }
  val shape = RoundedCornerShape(Radius.card)
  Column(
    Modifier.fillMaxWidth().clip(shape).background(Colors.surface)
      .border(Dp.Hairline, Colors.line, shape).padding(Space.m),
    verticalArrangement = Arrangement.spacedBy(Space.xs),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
      Text(
        if (answered) "✓" else "?",
        color = if (answered) Colors.ok else Colors.amber,
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
      )
      Text(
        when {
          answered -> "Answered Claude's questions"
          asked.size > 1 -> "Asked ${asked.size} questions"
          else -> "Asked 1 question"
        },
        modifier = Modifier.weight(1f),
        color = Colors.muted,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
      )
    }
    asked.forEach { qa ->
      Column(Modifier.fillMaxWidth().padding(top = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(qa.question, color = Colors.muted, fontSize = 12.sp, lineHeight = 17.sp)
        qa.answer?.let { answer ->
          Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text("→", color = Colors.accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(
              answer,
              modifier = Modifier.weight(1f),
              color = Colors.ink,
              fontSize = 14.sp,
              fontWeight = FontWeight.SemiBold,
              lineHeight = 19.sp,
            )
          }
        }
      }
    }
    // Nothing was picked (an error, a rejection): the tool's own words say what happened.
    if (!answered) {
      call.result?.trim()?.takeIf { it.isNotBlank() }?.let { body ->
        if (asked.isEmpty()) {
          Text(body, color = if (call.failed) Colors.danger else Colors.ink, fontSize = 13.sp, lineHeight = 18.sp)
        } else {
          Text(body, color = if (call.failed) Colors.danger else Colors.muted, fontSize = 12.sp, lineHeight = 17.sp)
        }
      }
    }
  }
}

/**
 * What you said: right-aligned, tinted, as wide as it needs and no wider than most of the page.
 * Pictures in the message — pasted on the desktop, or attached here and kept in the local
 * cache — are drawn above the words; a path whose picture is gone falls back to the path text.
 */
@Composable
private fun UserBubble(item: ChatItem) {
  val parts = remember(item.text) { userMessageParts(item.text) }
  BoxWithConstraints(Modifier.fillMaxWidth()) {
    Column(
      Modifier.align(Alignment.TopEnd)
        .widthIn(max = maxWidth * BUBBLE_FRACTION)
        .clip(
          RoundedCornerShape(
            topStart = Radius.card,
            topEnd = Radius.card,
            bottomEnd = Space.xs,
            bottomStart = Radius.card,
          ),
        )
        .background(Colors.accent)
        .padding(horizontal = Space.m, vertical = Space.s),
      verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
      item.images.forEach { ChatImageThumbnail(it) }
      parts.paths.forEach { hostPath -> CachedImageThumbnail(hostPath) }
      if (parts.text.isNotBlank()) {
        Text(
          parts.text,
          color = Colors.onAccent,
          fontSize = 15.sp,
          lineHeight = 21.sp,
        )
      }
      timeLabel(item.atMs)?.let {
        Text(
          it,
          modifier = Modifier.align(Alignment.End),
          color = Colors.onAccent.copy(alpha = 0.75f),
          fontSize = 10.sp,
        )
      }
    }
  }
}

/** A message this phone just sent: shown at once, with its state, until its transcript line lands. */
@Composable
private fun EchoBubble(echo: ChatEcho, onRetry: (ChatEcho) -> Unit) {
  Column(
    Modifier.fillMaxWidth(),
    horizontalAlignment = Alignment.End,
    verticalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    UserBubble(ChatItem(id = echo.id, kind = ChatKind.USER, text = echo.text, images = echo.images))
    if (echo.failed) {
      Text(
        "Failed to send, retry",
        modifier = Modifier.clip(RoundedCornerShape(Radius.chip)).clickable { onRetry(echo) }
          .padding(horizontal = Space.s, vertical = 4.dp),
        color = Colors.amber,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
      )
    } else {
      Text("Sending…", modifier = Modifier.padding(end = Space.m), color = Colors.muted, fontSize = 11.sp)
    }
  }
}

/** A slash command's own output, centred: neither side said it. */
@Composable
private fun NoteRow(item: ChatItem) {
  Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
    Text(
      item.text,
      modifier = Modifier.clip(RoundedCornerShape(Radius.chip)).background(Colors.surface)
        .padding(horizontal = Space.m, vertical = Space.xs),
      color = Colors.muted,
      fontSize = 12.sp,
      lineHeight = 17.sp,
      textAlign = TextAlign.Center,
    )
  }
}

/**
 * A run of tool activity, folded into one quiet line: "Ran 3 commands · edited 1 file · 1 failed".
 * It is the agent's machinery, not its answer, but it is how the phone shows that the agent is
 * doing something — so the line is always there, and opening it is optional.
 */
@Composable
private fun ToolRunRow(row: TimelineRow.Tools, cwd: String, open: Boolean, onToggle: () -> Unit) {
  val summary = remember(row.calls, row.thoughts) { toolRunSummary(row.calls, row.thoughts) }
  val failed = row.calls.any { it.failed }
  Column(Modifier.fillMaxWidth()) {
    Row(
      Modifier.fillMaxWidth().clickable { onToggle() }.padding(vertical = 2.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
      Text(if (open) "▾" else "▸", color = Colors.muted, fontSize = 11.sp)
      Text(
        summary,
        modifier = Modifier.weight(1f),
        color = Colors.muted,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      if (failed && !open) {
        Box(Modifier.size(RUN_FAILED_DOT).clip(CircleShape).background(Colors.danger))
      }
    }
    if (open) {
      Column(Modifier.padding(start = Space.m, top = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        row.calls.forEach { call ->
          key(call.key) { ToolCallRow(call, cwd) }
        }
      }
    }
  }
}

/** One call: a verb and its object, opened to show the change it made or what it returned. */
@Composable
private fun ToolCallRow(call: ToolCall, cwd: String) {
  var open by rememberSaveable(call.key) { mutableStateOf(false) }
  val line = remember(call, cwd) { toolCallLine(call, cwd) }
  val diff = remember(call) { editDiff(call) }
  val expandable = diff != null || !call.result.isNullOrBlank()
  val ink = if (call.failed) Colors.danger else Colors.muted
  Column(Modifier.fillMaxWidth()) {
    Row(
      Modifier.fillMaxWidth()
        .clickable(enabled = expandable) { open = !open }
        .padding(vertical = 2.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
      Text(toolGlyph(call.kind), color = ink, fontFamily = MonoFamily, fontSize = 11.sp)
      Text(line.verb, color = ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
      Text(
        line.detail,
        modifier = Modifier.weight(1f),
        color = ink,
        fontFamily = MonoFamily,
        fontSize = 11.sp,
        maxLines = if (open) Int.MAX_VALUE else 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
    // The desktop prints the change's size under every edit; the numbered lines open on a tap.
    if (diff != null) DiffSummary(diff)
    if (open && diff != null) DiffBlock(diff)
    // A picture a tool returned (a Read of an image) is the result itself: shown under its call
    // line the way the desktop draws it, without waiting for a tap; tapping opens it full screen.
    if (call.images.isNotEmpty()) ToolResultImages(call.images)
    if (open && diff == null && !call.result.isNullOrBlank()) ResultBlock(call.result.trim(), call.failed)
  }
}

/** The pictures a tool returned, indented under its call line. */
@Composable
private fun ToolResultImages(images: List<ChatImage>) {
  Column(
    Modifier.fillMaxWidth().padding(start = Space.m, top = 2.dp, bottom = Space.xs),
    verticalArrangement = Arrangement.spacedBy(Space.xs),
  ) {
    images.forEach { ChatImageThumbnail(it, fallbackColor = Colors.muted) }
  }
}

/** The line the desktop transcript prints under an edit (`Added 1 line, removed 1 line`). */
@Composable
private fun DiffSummary(diff: List<DiffLine>) {
  val added = remember(diff) { diff.count { it.kind == '+' } }
  val removed = remember(diff) { diff.count { it.kind == '-' } }
  Text(
    "⎿ ${addedLines(added)}, ${removedLines(removed)}",
    modifier = Modifier.padding(start = Space.m, top = 1.dp),
    color = Colors.muted,
    fontSize = 11.sp,
  )
}

private fun addedLines(n: Int): String = if (n == 1) "Added 1 line" else "Added $n lines"

private fun removedLines(n: Int): String = if (n == 1) "removed 1 line" else "removed $n lines"

/**
 * The change itself, drawn the way a terminal prints a diff: removed lines in red, added lines
 * in green, unchanged context in muted ink. Lines scroll sideways instead of wrapping, so code
 * stays shaped like code; a long change folds to a preview with the rest one tap away.
 */
@Composable
private fun DiffBlock(lines: List<DiffLine>) {
  var all by rememberSaveable { mutableStateOf(false) }
  val shown = if (all) lines else lines.take(DIFF_PREVIEW_LINES)
  val hidden = lines.size - shown.size
  Column(
    Modifier.fillMaxWidth().padding(start = Space.m, top = 2.dp, bottom = Space.xs)
      .clip(RoundedCornerShape(Radius.chip)).background(Colors.key).padding(Space.s),
  ) {
    Column(Modifier.horizontalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(1.dp)) {
      shown.forEach { line -> DiffLineRow(line) }
    }
    if (hidden > 0) {
      Text(
        "Show $hidden more lines",
        modifier = Modifier.clickable { all = true }.padding(top = Space.xs),
        color = Colors.accent,
        fontSize = 11.sp,
      )
    }
  }
}

@Composable
private fun DiffLineRow(line: DiffLine) {
  val color = when (line.kind) {
    '-' -> Colors.danger
    '+' -> Colors.ok
    else -> Colors.muted
  }
  Row(verticalAlignment = Alignment.CenterVertically) {
    Text(
      line.number?.toString().orEmpty(),
      modifier = Modifier.width(DIFF_NUMBER_WIDTH),
      color = Colors.muted.copy(alpha = 0.65f),
      fontFamily = MonoFamily,
      fontSize = 10.sp,
      textAlign = TextAlign.End,
      softWrap = false,
    )
    Spacer(Modifier.width(Space.s))
    Text(
      "${line.kind}${line.text}",
      color = color,
      fontFamily = MonoFamily,
      fontSize = 11.sp,
      lineHeight = 16.sp,
      softWrap = false,
    )
  }
}

/** What a call returned, in the terminal's own font; a long return folds to its first lines. */
@Composable
private fun ResultBlock(text: String, failed: Boolean) {
  var all by rememberSaveable { mutableStateOf(false) }
  val lineCount = remember(text) { text.count { it == '\n' } + 1 }
  val folded = lineCount > TOOL_RESULT_LINES && !all
  Column(
    Modifier.fillMaxWidth().padding(start = Space.m, top = 2.dp, bottom = Space.xs)
      .clip(RoundedCornerShape(Radius.chip)).background(Colors.key).padding(Space.s),
  ) {
    Text(
      text,
      color = if (failed) Colors.danger else Colors.code,
      fontFamily = MonoFamily,
      fontSize = 11.sp,
      lineHeight = 16.sp,
      maxLines = if (all) Int.MAX_VALUE else TOOL_RESULT_LINES,
      overflow = TextOverflow.Ellipsis,
    )
    if (folded) {
      Text(
        "Show all $lineCount lines",
        modifier = Modifier.clickable { all = true }.padding(top = Space.xs),
        color = Colors.accent,
        fontSize = 11.sp,
      )
    }
  }
}

/**
 * A subagent or workflow the agent handed work to: a card of its own, because it is a second
 * worker, not a step. The header always says what it is and where it stands; the result opens.
 */
@Composable
private fun DelegationCardRow(title: String, detail: String, kindWord: String, call: ToolCall, notice: ChatItem?) {
  val state = remember(call, notice) { delegationState(call, notice) }
  val body = remember(call, notice) {
    notice?.text?.takeIf(String::isNotBlank)
      ?: call.result?.takeIf {
        it.isNotBlank() && !it.startsWith("Async agent launched") && !it.startsWith("Workflow launched")
      }
  }
  var open by rememberSaveable(call.key) { mutableStateOf(false) }
  Column(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.card)).background(Colors.surface)
      .border(Dp.Hairline, Colors.line, RoundedCornerShape(Radius.card))
      .clickable(enabled = body != null) { open = !open }
      .padding(Space.m),
    verticalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
      Text(kindWord, color = Colors.muted, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
      Text(
        title,
        modifier = Modifier.weight(1f),
        color = Colors.ink,
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 2,
      )
      DelegationMark(state)
    }
    if (detail.isNotBlank()) {
      Text(
        detail,
        color = Colors.muted,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
    if (open && body != null) {
      Text(
        body,
        modifier = Modifier.fillMaxWidth().padding(top = Space.xs)
          .clip(RoundedCornerShape(Radius.chip)).background(Colors.key).padding(Space.s),
        color = if (state == DelegationState.FAILED) Colors.danger else Colors.ink,
        fontFamily = MonoFamily,
        fontSize = 11.sp,
        lineHeight = 16.sp,
        maxLines = TOOL_RESULT_LINES,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

/** Where delegated work stands: a spinner while it runs, a tick, or the failure mark. */
@Composable
private fun DelegationMark(state: DelegationState) {
  when (state) {
    DelegationState.RUNNING -> CircularProgressIndicator(
      modifier = Modifier.size(12.dp),
      strokeWidth = 1.5.dp,
      color = Colors.accent,
    )
    DelegationState.DONE -> Text("✓", color = Colors.ok, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    DelegationState.FAILED -> Text("✕", color = Colors.danger, fontSize = 13.sp, fontWeight = FontWeight.Bold)
  }
}

/** A `!` command and what it printed, as one block: the command, then stdout and stderr apart. */
@Composable
private fun ShellRow(row: TimelineRow.Shell) {
  var open by rememberSaveable(row.key) { mutableStateOf(false) }
  Column(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.card))
      .border(Dp.Hairline, Colors.line, RoundedCornerShape(Radius.card)),
  ) {
    Row(
      Modifier.fillMaxWidth().padding(horizontal = Space.m, vertical = Space.s),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
      Text("!", color = Colors.muted, fontFamily = MonoFamily, fontSize = 12.sp)
      Text(
        row.command?.text ?: "Output",
        modifier = Modifier.weight(1f),
        color = Colors.ink,
        fontFamily = MonoFamily,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
    ShellOutput(row.output, open) { open = !open }
  }
}

/** A shell block's output: stdout, stderr in the danger colour, and the fold past 12 lines. */
@Composable
private fun ShellOutput(output: ChatItem?, open: Boolean, onToggle: () -> Unit) {
  val stdout = output?.text.orEmpty()
  val stderr = output?.stderr.orEmpty()
  val lines = stdout.lines().size + if (stderr.isNotBlank()) stderr.lines().size else 0
  Column(
    Modifier.fillMaxWidth().background(Colors.key).padding(horizontal = Space.m, vertical = Space.s),
    verticalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    when {
      output == null -> Text("No output recorded", color = Colors.muted, fontSize = 11.sp)
      stdout.isBlank() && stderr.isBlank() -> Text("No output", color = Colors.muted, fontSize = 11.sp)
      else -> {
        ShellStream(stdout, Colors.code, open)
        ShellStream(stderr, Colors.danger, open)
        if (lines > SHELL_FOLD_LINES) {
          Text(
            if (open) "Show less" else "Show all $lines lines",
            modifier = Modifier.clickable(onClick = onToggle).padding(vertical = 2.dp),
            color = Colors.accent,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
          )
        }
      }
    }
  }
}

@Composable
private fun ShellStream(text: String, color: Color, open: Boolean) {
  if (text.isBlank()) return
  Text(
    if (open) text else text.firstLines(SHELL_FOLD_LINES),
    color = color,
    fontFamily = MonoFamily,
    fontSize = 11.sp,
    lineHeight = 16.sp,
  )
}

/** What the agent is doing right now: its in-progress answer, dim, over a working line. */
@Composable
private fun ActivityRow(preview: String?) {
  Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
    preview?.takeIf(String::isNotBlank)?.let {
      Text(it, color = Colors.muted, fontSize = 15.sp, lineHeight = 21.sp)
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
      CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.5.dp, color = Colors.accent)
      Text(if (preview.isNullOrBlank()) "Working" else "Writing…", color = Colors.muted, fontSize = 12.sp)
    }
  }
}

/** A short mark for a call's kind; no icon set carries every tool. */
private fun toolGlyph(kind: ToolKind): String = when (kind) {
  ToolKind.COMMAND -> "$"
  ToolKind.EDIT -> "✎"
  ToolKind.READ -> "▤"
  ToolKind.SEARCH -> "⌕"
  ToolKind.FETCH -> "⇣"
  ToolKind.TODO -> "☑"
  ToolKind.QUESTION -> "?"
  ToolKind.AGENT -> "◇"
  ToolKind.WORKFLOW -> "▦"
  ToolKind.TOOL -> "•"
}

/** A model id as a person reads it: "claude-opus-5" → "Opus 5". */
internal fun modelName(raw: String?): String? {
  val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
  return value.removePrefix("claude-").split('-', '_').filter(String::isNotBlank)
    .joinToString(" ") { word -> word.replaceFirstChar { it.uppercaseChar() } }
}

private fun timeLabel(atMs: Long): String? = if (atMs <= 0) {
  null
} else {
  runCatching { Instant.ofEpochMilli(atMs).atZone(ZoneId.systemDefault()).format(TIME_FORMAT) }.getOrNull()
}

private fun String.firstLines(count: Int): String = lines().take(count).joinToString("\n")

/** The words and picture paths of one user message: `附件：<path>` lines become pictures. */
internal data class UserMessageParts(val text: String, val paths: List<String>)

internal fun userMessageParts(text: String): UserMessageParts {
  val words = mutableListOf<String>()
  val paths = mutableListOf<String>()
  for (line in text.lines()) {
    val trimmed = line.trim()
    if (!trimmed.startsWith(ATTACHMENT_PREFIX)) {
      words += line
      continue
    }
    // The same line carries the paths a typed answer joined with commas.
    trimmed.removePrefix(ATTACHMENT_PREFIX)
      .split(", $ATTACHMENT_PREFIX", "，$ATTACHMENT_PREFIX")
      .map(String::trim)
      .filter(String::isNotEmpty)
      .forEach(paths::add)
  }
  return UserMessageParts(words.joinToString("\n").trim(), paths)
}

/**
 * A picture whose bytes the transcript carried — pasted on the desktop, or returned by a tool
 * such as a Read of an image file.
 */
@Composable
private fun ChatImageThumbnail(image: ChatImage, fallbackColor: Color = Colors.onAccent) {
  val bitmap by produceState<Bitmap?>(null, image.data) {
    value = withContext(Dispatchers.Default) {
      runCatching { Base64.decode(image.data, Base64.DEFAULT) }.getOrNull()?.let(::decodeChatImage)
    }
  }
  BitmapThumbnail(bitmap) { Text("[image]", color = fallbackColor, fontSize = 13.sp) }
}

/** A picture this phone attached, whose local copy is keyed by the path in the message. */
@Composable
private fun CachedImageThumbnail(hostPath: String) {
  val context = LocalContext.current
  val bitmap by produceState<Bitmap?>(null, hostPath) {
    value = withContext(Dispatchers.IO) {
      val file = ChatImageCache.file(context, hostPath)
      if (file.isFile) runCatching { decodeChatImage(file.readBytes()) }.getOrNull() else null
    }
  }
  BitmapThumbnail(bitmap) {
    Text(
      "$ATTACHMENT_PREFIX$hostPath",
      color = Colors.onAccent,
      fontSize = 12.sp,
      lineHeight = 17.sp,
    )
  }
}

/** One picture in a bubble, tapped to open it full screen. */
@Composable
private fun BitmapThumbnail(bitmap: Bitmap?, fallback: @Composable () -> Unit) {
  if (bitmap == null) {
    fallback()
    return
  }
  var open by remember(bitmap) { mutableStateOf(false) }
  Image(
    bitmap.asImageBitmap(),
    contentDescription = "Attached picture",
    contentScale = ContentScale.Fit,
    modifier = Modifier.fillMaxWidth().heightIn(max = CHAT_IMAGE_HEIGHT)
      .clip(RoundedCornerShape(Radius.chip))
      .clickable { open = true },
  )
  if (open) {
    Dialog(
      onDismissRequest = { open = false },
      properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
      Box(
        Modifier.fillMaxSize().background(Color.Black).clickable { open = false }.padding(Space.m),
        contentAlignment = Alignment.Center,
      ) {
        Image(
          bitmap.asImageBitmap(),
          contentDescription = "Attached picture",
          contentScale = ContentScale.Fit,
          modifier = Modifier.fillMaxSize(),
        )
      }
    }
  }
}

/** Bytes to a bitmap small enough for a phone: the long side is capped, never the detail. */
private fun decodeChatImage(bytes: ByteArray): Bitmap? {
  val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
  BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
  if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
  var sample = 1
  while (maxOf(bounds.outWidth, bounds.outHeight) / sample > IMAGE_DECODE_EDGE) sample *= 2
  return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}

/** What the agent answered: page ink, no container, with its Markdown read rather than shown. */
@Composable
private fun AssistantText(text: String) {
  MarkdownText(text, color = Colors.ink)
}

/** A tool's arguments: one folded line while closed, indented JSON in a well when open. */
@Composable
internal fun ParamBlock(input: String, open: Boolean) {
  Text(
    if (open) prettyJson(input) else compactJson(input),
    modifier = if (open) {
      Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.chip)).background(Colors.bg).padding(Space.s)
    } else {
      Modifier.fillMaxWidth()
    },
    color = Colors.muted,
    fontFamily = MonoFamily,
    fontSize = 12.sp,
    lineHeight = 17.sp,
    maxLines = if (open) Int.MAX_VALUE else 1,
    overflow = TextOverflow.Ellipsis,
  )
}

/** What the host is doing: a steady dot when idle, a breathing one while a turn runs. */
@Composable
internal fun PhasePill(phase: ChatPhase) {
  val color = when (phase) {
    ChatPhase.IDLE -> Colors.muted
    ChatPhase.WORKING -> Colors.accent
    ChatPhase.EXITED -> Colors.amber
  }
  val label = when (phase) {
    ChatPhase.IDLE -> "Idle"
    ChatPhase.WORKING -> "Working"
    ChatPhase.EXITED -> "Exited"
  }
  val pulse = if (phase == ChatPhase.WORKING) {
    rememberInfiniteTransition(label = "chatPhase").animateFloat(
      initialValue = PULSE_MIN,
      targetValue = 1f,
      animationSpec = infiniteRepeatable(tween(PULSE_MS, easing = FastOutSlowInEasing), RepeatMode.Reverse),
      label = "chatPhase",
    )
  } else {
    null
  }
  Row(
    Modifier.clip(
      RoundedCornerShape(Radius.chip),
    ).background(Colors.key).padding(horizontal = Space.s, vertical = 4.dp),
    horizontalArrangement = Arrangement.spacedBy(5.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(6.dp).graphicsLayer { alpha = pulse?.value ?: 1f }.clip(CircleShape).background(color))
    Text(label, color = Colors.muted, fontSize = 11.sp)
  }
}

/**
 * What you type: one line that grows to five, an image button that adds pictures to the message,
 * and one round button inside the field that sends — or, while a turn runs, interrupts it. A pane
 * chat has nothing to interrupt, so it passes no [onInterrupt]. The whole box takes the tap, not
 * just the text inside it: the padding around the field is part of what a person sees as the
 * input, so tapping it has to raise the keyboard.
 */
@Composable
internal fun ChatComposer(
  text: String,
  placeholder: String,
  onChange: (String) -> Unit,
  onSend: () -> Unit,
  modifier: Modifier = Modifier,
  onInterrupt: (() -> Unit)? = null,
  images: ComposerImages = ComposerImages(),
) {
  val shape = RoundedCornerShape(Radius.dock)
  val focus = remember { FocusRequester() }
  val keyboard = LocalSoftwareKeyboardController.current
  val scope = rememberCoroutineScope()
  // A tap's show, then two more beats later: some keyboards (WeType's plugin service among
  // them) attach and hide themselves just after the first request, swallowing it. A show on an
  // already visible keyboard is a no-op, so the repeats cost nothing.
  val raiseKeyboard: () -> Unit = {
    focus.requestFocus()
    keyboard?.show()
    scope.launch {
      delay(KEYBOARD_RETRY_MS)
      keyboard?.show()
      delay(KEYBOARD_RETRY_SLOW_MS)
      keyboard?.show()
    }
  }
  Column(
    modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.s),
    verticalArrangement = Arrangement.spacedBy(Space.s),
  ) {
    if (images.items.isNotEmpty()) AttachmentStrip(images)
    Row(
      Modifier.fillMaxWidth()
        .clip(shape)
        .background(Colors.key)
        .then(if (Colors.isDark) Modifier.border(Dp.Hairline, Colors.line, shape) else Modifier)
        // A tap asks for focus and the keyboard explicitly: requestFocus alone is a no-op when
        // the field already holds focus, so after an IME hid itself (WeType's plugin service
        // does) tapping the box again could never bring the keyboard back.
        .pointerInput(raiseKeyboard) {
          detectTapGestures { raiseKeyboard() }
        }
        .padding(horizontal = Space.xs, vertical = Space.xs),
      verticalAlignment = Alignment.Bottom,
    ) {
      // A tap picks photos; a long press takes the picture on the clipboard instead, the way the
      // terminal's paste does. Disabled at the strip's limit, where add() would drop it anyway.
      Box(
        Modifier.size(COMPOSER_BUTTON).clip(CircleShape)
          .combinedClickable(
            enabled = images.items.size < MAX_IMAGES,
            onClick = images.onPick,
            onLongClick = images.onPaste,
          ),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          Icons.Default.Image,
          contentDescription = "Attach image, long press to paste",
          tint = Colors.muted,
          modifier = Modifier.size(COMPOSER_ICON),
        )
      }
      ComposerField(text, placeholder, onChange, focus, Modifier.weight(1f))
      ComposerAction(text, images.items.isNotEmpty(), onSend, onInterrupt)
    }
  }
}

/** The field itself: one line that grows to five, with the placeholder inside it. */
@Composable
private fun ComposerField(
  text: String,
  placeholder: String,
  onChange: (String) -> Unit,
  focus: FocusRequester,
  modifier: Modifier = Modifier,
) {
  BasicTextField(
    value = text,
    onValueChange = onChange,
    modifier = modifier.padding(vertical = Space.s).focusRequester(focus),
    textStyle = TextStyle(color = Colors.ink, fontSize = 15.sp, lineHeight = 21.sp),
    cursorBrush = SolidColor(Colors.accent),
    maxLines = COMPOSER_MAX_LINES,
    keyboardOptions = KeyboardOptions(autoCorrectEnabled = true),
    decorationBox = { field ->
      Box {
        if (text.isEmpty()) {
          Text(placeholder, color = Colors.muted, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        field()
      }
    },
  )
}

/** The one round button: send what is typed, or stop the turn that is running. */
@Composable
private fun ComposerAction(text: String, hasImages: Boolean, onSend: () -> Unit, onInterrupt: (() -> Unit)?) {
  val stopping = onInterrupt != null
  IconButton(
    onClick = onInterrupt ?: onSend,
    enabled = stopping || text.isNotBlank() || hasImages,
    modifier = Modifier.size(COMPOSER_BUTTON),
    colors = IconButtonDefaults.iconButtonColors(
      containerColor = if (stopping) Colors.danger else Colors.accent,
      contentColor = Colors.onAccent,
      disabledContainerColor = Colors.line,
      disabledContentColor = Colors.muted,
    ),
  ) {
    Icon(
      if (stopping) Icons.Filled.Stop else Icons.AutoMirrored.Filled.Send,
      contentDescription = if (stopping) "Interrupt" else "Send",
      modifier = Modifier.size(COMPOSER_ICON),
    )
  }
}

/** What just failed — opening the chat, sending, answering — said plainly above the composer. */
@Composable
internal fun NoticeLine(text: String) {
  Text(
    text,
    modifier = Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.xs),
    color = Colors.danger,
    fontSize = 12.sp,
  )
}

/** The arguments on one line: the JSON as sent, with its line breaks squeezed out. */
private fun compactJson(input: String): String =
  input.lineSequence().map(String::trim).filter(String::isNotEmpty).joinToString(" ")

/** The arguments indented when they parse as JSON, exactly as sent when they do not. */
private fun prettyJson(input: String): String = runCatching {
  prettyJsonFormat.encodeToString(JsonElement.serializer(), Json.parseToJsonElement(input))
}.getOrDefault(input)

private val prettyJsonFormat = Json { prettyPrint = true }
private const val PULSE_MIN = 0.35f
private const val PULSE_MS = 900
private const val COMPOSER_MAX_LINES = 5
private val COMPOSER_BUTTON = 40.dp
private val COMPOSER_ICON = 18.dp
private const val BUBBLE_FRACTION = 0.86f
private const val IMAGE_DECODE_EDGE = 2048
private val CHAT_IMAGE_HEIGHT = 260.dp
private val RUN_FAILED_DOT = 6.dp
private const val TOOL_RESULT_LINES = 12

/** How much of a change the folded diff shows; the rest is one tap away. */
private const val DIFF_PREVIEW_LINES = 120

/** The gutter a diff's line numbers are drawn in, wide enough for five digits. */
private val DIFF_NUMBER_WIDTH = 34.dp
private const val SHELL_FOLD_LINES = 12
private val TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm")

/** When a tap's keyboard request is asked again: once the keyboard's own attach/hide has settled. */
private const val KEYBOARD_RETRY_MS = 350L
private const val KEYBOARD_RETRY_SLOW_MS = 900L
