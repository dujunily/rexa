package dev.namnv.rexc.presentation.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.namnv.rexc.core.ui.theme.Colors
import dev.namnv.rexc.core.ui.theme.MonoFamily
import dev.namnv.rexc.core.ui.theme.Radius
import dev.namnv.rexc.core.ui.theme.Space

/**
 * The session's sub-agents, on a row of their own between the conversation and the composer.
 * The row is in the layout, not floating over the conversation, so no message hides behind it.
 * The ones still running come first, each a card that opens its own conversation; the finished
 * ones fold into one "N finished" chip that unfolds them, so a long session's row stays short
 * without losing the record. The idea (a card per running sub-agent, tap to follow it) follows
 * herdr-chat (github.com/cobanov/herdrchat); a prompt that opens takes the row's place and
 * covers it rather than pushing it up.
 */
@Composable
internal fun SubAgentStrip(agents: List<ChatAgent>, onOpen: (ChatAgent) -> Unit, modifier: Modifier = Modifier) {
  val running = remember(agents) { agents.filter { !it.finished } }
  val finished = remember(agents) { agents.filter { it.finished } }
  var folded by remember(agents.size) { mutableStateOf(true) }
  if (agents.isEmpty()) return
  LazyRow(
    modifier = modifier.fillMaxWidth().padding(horizontal = Space.m, vertical = 2.dp),
    horizontalArrangement = Arrangement.spacedBy(Space.xs),
  ) {
    items(running, key = { it.id }) { agent -> SubAgentCard(agent, onOpen) }
    if (finished.isNotEmpty()) {
      item(key = "finished") { FinishedChip(finished.size, folded) { folded = !folded } }
    }
    if (!folded) {
      items(finished, key = { it.id }) { agent -> SubAgentCard(agent, onOpen) }
    }
  }
}

/** Every item of the strip is this tall, so the chip and the cards line up exactly. */
private val StripItemHeight = 40.dp

/**
 * The height every item takes: one number for the chip and the cards, so folding and unfolding
 * never changes it, and it grows with the font scale so nothing is clipped.
 */
@Composable
private fun stripItemHeight(): Dp = StripItemHeight * LocalDensity.current.fontScale.coerceAtLeast(1f)

/** The one chip the finished sub-agents fold behind; the same height and shape as a card. */
@Composable
private fun FinishedChip(count: Int, folded: Boolean, onToggle: () -> Unit) {
  Row(
    Modifier
      .height(stripItemHeight())
      .clip(RoundedCornerShape(Radius.chip))
      .background(Colors.surface)
      .border(Dp.Hairline, Colors.line, RoundedCornerShape(Radius.chip))
      .clickable(onClick = onToggle)
      .padding(horizontal = Space.s, vertical = Space.xs),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(7.dp).clip(CircleShape).background(Colors.muted))
    Text(
      if (folded) "$count finished" else "hide finished",
      color = Colors.muted,
      fontSize = 12.sp,
      lineHeight = 15.sp,
      fontFamily = MonoFamily,
      modifier = Modifier.padding(start = Space.xs),
    )
  }
}

/** One sub-agent as a card: a dot (accent while it runs), what it was told to do, its kind. */
@Composable
internal fun SubAgentCard(agent: ChatAgent, onOpen: (ChatAgent) -> Unit) {
  Row(
    Modifier
      .height(stripItemHeight())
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
        // The two lines add up to 30sp; with the row's 8dp padding it stays inside the
        // shared height at every font scale the height itself grows with.
        lineHeight = 16.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        listOf(agent.agentType.ifBlank { "sub-agent" }, if (agent.finished) "done" else "running").joinToString(" · "),
        color = Colors.muted,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontFamily = MonoFamily,
        maxLines = 1,
      )
    }
  }
}
