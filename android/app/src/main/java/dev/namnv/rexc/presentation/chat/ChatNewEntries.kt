package dev.namnv.rexc.presentation.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.namnv.rexc.core.ui.theme.Colors
import dev.namnv.rexc.core.ui.theme.Radius
import dev.namnv.rexc.core.ui.theme.Space

/**
 * How the timeline keeps to the newest entry: like herdr-chat's sticky timeline, the page opens
 * pinned to the bottom and stays there as entries arrive until the person scrolls up themselves.
 * Then it holds still and counts what came instead; [unseen] drives the pill that says so, and
 * [followAgain] pins it back (the pill's tap did the scrolling already). [following] is false
 * whenever the person is reading above, so the jump pill is there even before anything arrives.
 */
internal class NewestFollow(val unseen: Int, val following: Boolean, val followAgain: () -> Unit)

/**
 * Watches the newest entry ([newest], the bottom row's key) against [listState] (reverse layout,
 * so index 0 is the bottom). Only a drag the person made can unpin the list: snaps the list runs
 * itself as entries arrive, including one cut short by the next entry, never count. Once
 * unpinned, reaching the bottom again pins it back.
 */
@Composable
internal fun followNewest(newest: String?, listState: LazyListState, holdOn: String? = null): NewestFollow {
  var unseen by remember { mutableStateOf(0) }
  var seen by remember { mutableStateOf<String?>(null) }
  var follow by remember { mutableStateOf(true) }
  var dragged by remember { mutableStateOf(false) }
  // A jump asked for elsewhere — the message list — takes the list off the newest entry;
  // following stops, so the next arrival is counted instead of dragging the list back down.
  LaunchedEffect(holdOn) {
    if (holdOn != null) follow = false
  }
  LaunchedEffect(listState) {
    listState.interactionSource.interactions.collect { interaction ->
      if (interaction is DragInteraction.Start) dragged = true
    }
  }
  LaunchedEffect(listState) {
    snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
      if (scrolling || !dragged) return@collect
      dragged = false
      follow = atBottom(listState)
      if (follow) unseen = 0
    }
  }
  // The first batch that arrives is where the page opens, wherever the person had nothing read
  // yet; from then on, following is the person's choice. A finger on the list wins: a live run
  // re-keys its row on every call, and pulling the list back to the newest entry mid-drag made
  // it feel unscrollable while the agent was working.
  LaunchedEffect(newest) {
    if (newest == null || newest == seen) return@LaunchedEffect
    if (seen == null || (follow && !listState.isScrollInProgress)) {
      listState.scrollToItem(0)
      unseen = 0
    } else {
      unseen += 1
    }
    seen = newest
  }
  return NewestFollow(unseen, follow) {
    unseen = 0
    follow = true
  }
}

/** Whether the newest entry is close enough to the edge to count as being watched. */
private fun atBottom(listState: LazyListState): Boolean =
  listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset < BOTTOM_SLACK

/** What arrived while the person was reading above, or the way back down when nothing did. */
@Composable
internal fun NewEntriesPill(count: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
  Row(
    modifier
      .clip(RoundedCornerShape(Radius.chip))
      .background(Colors.accent)
      .clickable(onClick = onClick)
      .padding(horizontal = Space.m, vertical = Space.s),
    horizontalArrangement = Arrangement.spacedBy(Space.xs),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(
      Icons.Default.KeyboardArrowDown,
      contentDescription = null,
      tint = Colors.onAccent,
      modifier = Modifier.size(16.dp),
    )
    Text(
      when (count) {
        0 -> "Jump to latest"
        1 -> "New message"
        else -> "$count new messages"
      },
      color = Colors.onAccent,
      fontSize = 12.sp,
      fontWeight = FontWeight.SemiBold,
    )
  }
}

/** How far from the very bottom still counts as watching the newest entry. */
private const val BOTTOM_SLACK = 24
