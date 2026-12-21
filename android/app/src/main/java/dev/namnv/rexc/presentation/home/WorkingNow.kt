package dev.namnv.rexc.presentation.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.namnv.rexc.core.ui.theme.Colors
import dev.namnv.rexc.core.ui.theme.Radius
import dev.namnv.rexc.core.ui.theme.Space
import dev.namnv.rexc.presentation.common.AgentBadge
import dev.namnv.rexc.presentation.common.pressScale
import kotlinx.collections.immutable.ImmutableList

/**
 * Who is working right now, across every host. An agent can run for minutes while its session
 * stays quiet, so a session's own row says nothing; this is the one place that does. Separate
 * from "Needs you" on purpose: that one is who waits for an answer, this one is who is busy.
 */
@Composable
internal fun WorkingNow(
  panes: ImmutableList<PaneUi>,
  opening: String?,
  onEvent: (HomeUiEvent) -> Unit,
  modifier: Modifier = Modifier,
) {
  Column(modifier) {
    SectionTitle("Working now")
    Spacer(Modifier.height(Space.s))
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.card)).background(Colors.surface)) {
      panes.forEachIndexed { i, pane ->
        if (i > 0) HorizontalDivider(color = Colors.line, modifier = Modifier.padding(horizontal = Space.l))
        WorkingRow(pane, opening = opening == pane.blockId) { onEvent(HomeUiEvent.OpenPane(pane)) }
      }
    }
  }
}

/** One busy pane: who runs, which pane it is, and where on the desktop it lives. */
@Composable
private fun WorkingRow(pane: PaneUi, opening: Boolean, onClick: () -> Unit) {
  Row(
    Modifier.fillMaxWidth().pressScale().clickable(onClick = onClick)
      .padding(horizontal = Space.l, vertical = Space.m),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    AgentBadge(pane.app, pane.state, BADGE_SIZE)
    Spacer(Modifier.width(Space.m))
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(pane.label, color = Colors.ink, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
      Text(paneWhere(pane), color = Colors.muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    Spacer(Modifier.width(Space.s))
    if (opening) {
      CircularProgressIndicator(Modifier.size(ICON_SIZE), strokeWidth = 2.dp, color = Colors.accent)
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

/** What runs, and where: the app, then the session and tab the pane belongs to. */
private fun paneWhere(pane: PaneUi): String {
  val place = listOf(pane.sessionLabel, pane.windowLabel).filter { it.isNotBlank() }.joinToString(" › ")
  return listOfNotNull(pane.app, place.takeIf { it.isNotBlank() }).joinToString(" · ")
}

private val BADGE_SIZE = 26.dp
private val ICON_SIZE = 16.dp
