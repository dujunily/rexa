package dev.namnv.rexc.presentation.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import dev.namnv.rexc.presentation.common.pressScale

/**
 * One chat, read top to bottom: the timeline, the approval card while a tool waits, and the
 * composer. A message is a bubble of yours; everything the agent produces stays in the page
 * flow, with tools and their output folded into cards. Stateless.
 */
@Composable
fun ChatScreen(
  model: ChatUiModel,
  images: ComposerImages = ComposerImages(),
  onSend: (String) -> Unit,
  onComposerChange: (String) -> Unit,
  onAllow: () -> Unit,
  onDeny: () -> Unit,
  onDismissAsk: () -> Unit,
  onInterrupt: () -> Unit,
  onBack: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = Colors.bg,
    contentWindowInsets = WindowInsets(0),
  ) { padding ->
    Column(
      Modifier.fillMaxSize().padding(padding).statusBarsPadding().imePadding().navigationBarsPadding(),
    ) {
      ChatTopBar(model.phase, model.cwd, onBack)
      HorizontalDivider(thickness = Dp.Hairline, color = Colors.line)
      ChatTimeline(model.items, Modifier.weight(1f)) { EmptyChat(model.cwd) }
      model.notice?.let { NoticeLine(it) }
      model.pendingAsk?.let { ask ->
        AskCard(ask, onAllow = onAllow, onDeny = onDeny, onDismiss = onDismissAsk)
      }
      ChatComposer(
        text = model.composerText,
        placeholder = "Message the agent…",
        onChange = onComposerChange,
        onSend = { onSend(model.composerText) },
        onInterrupt = if (model.busy) onInterrupt else null,
        images = images,
      )
    }
  }
}

/** Back, what this is, the directory it runs in, and what the host is doing. */
@Composable
private fun ChatTopBar(phase: ChatPhase, cwd: String, onBack: () -> Unit) {
  Row(
    Modifier.fillMaxWidth().background(Colors.bg).padding(end = Space.l),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    IconButton(onClick = onBack, modifier = Modifier.pressScale(ICON_PRESS)) {
      Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Colors.control)
    }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
      Text("Chat", color = Colors.ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1)
      if (cwd.isNotBlank()) {
        Text(cwd, color = Colors.muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
    }
    PhasePill(phase)
  }
}

/**
 * A tool waits for the person: what it is, what it would run, and the two answers. The close
 * button hides it without answering; the host's next state brings it back while it still waits.
 */
@Composable
private fun AskCard(ask: ChatAsk, onAllow: () -> Unit, onDeny: () -> Unit, onDismiss: () -> Unit) {
  var open by rememberSaveable(ask.id) { mutableStateOf(false) }
  Column(
    Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.s)
      .clip(RoundedCornerShape(Radius.card)).background(Colors.surface).padding(Space.m),
    verticalArrangement = Arrangement.spacedBy(Space.s),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text("Permission", color = Colors.muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
      Spacer(Modifier.width(Space.s))
      Text(
        ask.tool,
        color = Colors.ink,
        fontFamily = MonoFamily,
        fontSize = 13.sp,
        fontWeight = FontWeight.Bold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Spacer(Modifier.weight(1f))
      IconButton(onClick = onDismiss, modifier = Modifier.size(DISMISS_SIZE)) {
        Icon(
          Icons.Default.Close,
          contentDescription = "Hide for now",
          tint = Colors.muted,
          modifier = Modifier.size(ICON_SIZE),
        )
      }
    }
    ask.description?.takeIf { it.isNotBlank() }?.let {
      Text(it, color = Colors.ink, fontSize = 14.sp)
    }
    if (ask.inputJson.isNotBlank()) {
      Column(Modifier.clickable { open = !open }) { ParamBlock(ask.inputJson, open) }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s, Alignment.End)) {
      TextButton(onClick = onDeny) { Text("Deny", color = Colors.danger) }
      Button(onClick = onAllow) { Text("Allow") }
    }
  }
}

/** Before the first message: where the agent will work. */
@Composable
private fun EmptyChat(cwd: String) {
  Text(
    if (cwd.isBlank()) "Ask the agent anything." else "Ask the agent anything — it works in $cwd.",
    modifier = Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.xl),
    color = Colors.muted,
    fontSize = 13.sp,
    textAlign = TextAlign.Center,
  )
}

private const val ICON_PRESS = 0.85f
private val ICON_SIZE = 14.dp
private val DISMISS_SIZE = 32.dp
