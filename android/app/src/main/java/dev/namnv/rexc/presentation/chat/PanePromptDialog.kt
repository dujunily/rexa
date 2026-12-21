@file:Suppress("TooManyFunctions") // one composable per part of the prompt bar

package dev.namnv.rexc.presentation.chat

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.namnv.rexc.core.ui.theme.Colors
import dev.namnv.rexc.core.ui.theme.MonoFamily
import dev.namnv.rexc.core.ui.theme.Radius
import dev.namnv.rexc.core.ui.theme.RexcTheme
import dev.namnv.rexc.core.ui.theme.Space
import dev.namnv.rexc.data.Settings
import dev.namnv.rexc.presentation.common.pressScale

/** One answer a pane's prompt offers; [isCustom] means it opens a box for typed text. */
@Immutable
data class PanePromptOptionView(
  val id: String,
  val label: String,
  val isDanger: Boolean,
  val isCustom: Boolean = false,
  /** The option's own explanation drawn under its label, when the dialog prints one. */
  val description: String? = null,
  /** A multi-select row's tick (`[✔]`). */
  val checked: Boolean = false,
)

/** What a permission prompt asks to do: the tool, the command or diff, and Claude's warnings. */
@Immutable
data class PanePromptDetailsView(
  val title: String? = null,
  val summary: String? = null,
  /** The command or diff, one logical line each (terminal wraps joined). */
  val body: List<String> = emptyList(),
  val notes: List<String> = emptyList(),
  /** Claude's auto-deny time as it printed it ("1:32"). */
  val deadline: String? = null,
)

/**
 * A prompt the pane is waiting on — a permission request or a question — as the phone can draw
 * it: the tool details, a title, the answers the pane offers, and a hint at what answering does.
 * A dialog that asks several questions says which one this is and offers a free-text answer of
 * its own. A plain view model, so nothing here depends on how the engine carries a prompt.
 */
@Immutable
data class PanePromptView(
  val kind: String,
  val title: String,
  val options: List<PanePromptOptionView>,
  /**
   * The pane's own key hints — the desktop's arrows, enter and escape. Kept for completeness and
   * deliberately never drawn: a phone has no such keys, so the bar says what to do instead.
   */
  val hint: String?,
  /** The question's own tab ("Editor"), when the dialog asks more than one. */
  val header: String? = null,
  /** Which question this is, counting from one. */
  val index: Int? = null,
  /** How many questions the dialog asks. */
  val total: Int? = null,
  /** The dialog offers "Type something else": the field under the list is that answer. */
  val allowsCustom: Boolean = false,
  /** The screen is the review step that submits or cancels the answers, not a question. */
  val isSubmit: Boolean = false,
  /** Every question's name, in the dialog's order: the switcher is drawn from these. */
  val headers: List<String> = emptyList(),
  /** Whether each of [headers] is answered, in the same order. */
  val answered: List<Boolean> = emptyList(),
  /** The rows are checkboxes: tapping toggles one, and Continue moves on to submit. */
  val multiSelect: Boolean = false,
  /** What is being approved, for a permission prompt; null for an AskUserQuestion. */
  val details: PanePromptDetailsView? = null,
  /** The prompt's start scrolled off the screen read, so its details could not be read. */
  val detailsOffScreen: Boolean = false,
) {
  /** `1/2` when the dialog says where it is; null when it asks a single thing. */
  val progress: String? get() = if (index != null && total != null) "$index/$total" else null

  /** The answer a typed reply belongs to: the row the pane marked as its free-text one. */
  val customOption: PanePromptOptionView? get() = if (allowsCustom) options.firstOrNull { it.isCustom } else null

  /**
   * The rows the list draws: the free-text row is drawn as the field below it instead. Only when
   * that field is there — a row taken off the list with nowhere to land would be lost.
   */
  val listedOptions: List<PanePromptOptionView>
    get() = if (allowsCustom) options.filterNot { it.isCustom } else options

  /** The question the chip row marks as current; [index] counts from one, [headers] from zero. */
  val currentTab: Int? get() = index?.minus(1)?.takeIf { it in headers.indices }

  /** Whether the dialog asks more than one question and so needs its switcher. */
  val showsTabs: Boolean get() = headers.size > 1

  /** Whether the question at [tab] already has an answer. */
  fun isAnswered(tab: Int): Boolean = answered.getOrNull(tab) == true

  /** On the review screen, the row that commits the answers: the pane puts it first. */
  val submitOption: PanePromptOptionView? get() = if (isSubmit) options.firstOrNull() else null

  /** On the review screen, the row that abandons them: every row but the one that submits. */
  val cancelOption: PanePromptOptionView?
    get() = if (isSubmit) options.firstOrNull { it.id != submitOption?.id } else null
}

/** The prompt the page puts up, and what its answers do; empty when there is nothing to ask. */
@Immutable
data class PanePromptHost(
  val view: PanePromptView? = null,
  val images: ComposerImages = ComposerImages(),
  /** What the last answer said when it did not go through; shown inside the bar. */
  val error: String? = null,
  /** The option (or [SUBMIT_PENDING]) whose reply is in flight; every choice waits for it. */
  val pending: String? = null,
  val onPick: (String) -> Unit = {},
  /** Moves the bar to another of its questions, by the index of the chip that was tapped. */
  val onSwitch: (Int) -> Unit = {},
  val onAnswerText: (String, String) -> Unit = { _, _ -> },
  /** The multi-select Continue chip and the review screen's commit. */
  val onSubmit: () -> Unit = {},
)

/** The pending key for Continue and Submit, which are actions rather than numbered options. */
internal const val SUBMIT_PENDING = "submit"

/**
 * The prompt the pane is waiting on, drawn inline above the composer the way HerdrChat's blocked
 * bar is: it does not cover the conversation, and it stays until the pane moves on. The question
 * and its choices are the pane's own words; a permission prompt shows what would run above it, so
 * "Do you want to proceed?" can be answered without going to the terminal.
 */
@Composable
internal fun PanePromptBar(host: PanePromptHost) {
  val view = host.view ?: return
  val busy = host.pending != null
  val shape = RoundedCornerShape(Radius.card)
  Column(
    Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.xs)
      .clip(shape)
      .background(Colors.surface)
      .border(Dp.Hairline, Colors.amber.copy(alpha = 0.45f), shape),
  ) {
    Column(
      Modifier.fillMaxWidth().heightIn(max = PROMPT_BAR_MAX).verticalScroll(rememberScrollState())
        .padding(Space.m),
      verticalArrangement = Arrangement.spacedBy(Space.s),
    ) {
      if (view.isSubmit) {
        ReviewBody(view)
        host.error?.takeIf { it.isNotBlank() }?.let { PromptError(it) }
        ReviewActions(view, host, busy)
      } else {
        view.details?.let { PromptDetails(it) }
        if (view.detailsOffScreen) {
          Text(
            "The start of this prompt is off screen; check the terminal",
            color = Colors.amber,
            fontSize = 12.sp,
            lineHeight = 17.sp,
          )
        }
        PromptHead(view)
        if (view.showsTabs) QuestionTabs(view, host.onSwitch, busy)
        view.listedOptions.forEach { option ->
          PanePromptOptionRow(view, option, pending = host.pending, onPick = host.onPick)
        }
        if (view.multiSelect) {
          ContinueChip(pending = host.pending, enabled = !busy, onContinue = host.onSubmit)
        }
        if (view.allowsCustom) {
          CustomAnswer(view, host, busy)
        }
        host.error?.takeIf { it.isNotBlank() }?.let { PromptError(it) }
      }
    }
  }
}

/** What a permission prompt asks to do, above its question: tool, command/diff, notes, deadline. */
@Composable
private fun PromptDetails(details: PanePromptDetailsView) {
  val body = details.body
  val folds = body.size > DETAILS_MAX_LINES
  // Fold state follows the prompt's subject: a new command starts folded, a ticking deadline
  // (which lives in notes) does not refold it.
  var open by rememberSaveable(details.title, details.summary, body) { mutableStateOf(false) }
  val shown = if (folds && !open) body.take(DETAILS_MAX_LINES) else body
  val fullText = body.joinToString("\n")
  val context = LocalContext.current
  val copy: () -> Unit = {
    context.getSystemService(ClipboardManager::class.java)
      ?.setPrimaryClip(ClipData.newPlainText("Prompt", fullText))
  }
  Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
    details.title?.takeIf { it.isNotBlank() }?.let { DetailsTitle(it, canCopy = fullText.isNotEmpty(), onCopy = copy) }
    details.summary?.takeIf { it.isNotBlank() }?.let {
      Text(it, color = Colors.muted, fontSize = 12.sp, lineHeight = 17.sp)
    }
    if (body.isNotEmpty()) {
      DetailsBody(shown, folds = folds, open = open, count = body.size, onToggle = { open = !open }, onCopy = copy)
    }
    // The deadline has its own line below; the sentence it came from would say it twice.
    val notes = if (details.deadline == null) {
      details.notes
    } else {
      details.notes.filterNot { it.contains(details.deadline) }
    }
    DetailsNotes(notes, details.deadline)
  }
}

/** The tool line: bold name, then its origin after `·`, with Copy on the right. */
@Composable
private fun DetailsTitle(title: String, canCopy: Boolean, onCopy: () -> Unit) {
  Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    val parts = title.split(" · ", limit = 2)
    Text(
      buildAnnotatedString {
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(parts[0]) }
        if (parts.size > 1) append(" · ${parts[1]}")
      },
      modifier = Modifier.weight(1f),
      color = Colors.ink,
      fontSize = 12.sp,
      lineHeight = 17.sp,
    )
    if (canCopy) CopyLink(onClick = onCopy)
  }
}

/** The command or diff, monospace and scrolling sideways; folded past the line limit with a link. */
@Composable
private fun DetailsBody(
  shown: List<String>,
  folds: Boolean,
  open: Boolean,
  count: Int,
  onToggle: () -> Unit,
  onCopy: () -> Unit,
) {
  Box(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.chip)).background(Colors.key)
      .combinedClickable(onClick = {}, onLongClick = onCopy)
      .horizontalScroll(rememberScrollState())
      .padding(Space.s),
  ) {
    Text(
      shown.joinToString("\n"),
      color = Colors.ink,
      fontFamily = MonoFamily,
      fontSize = 12.sp,
      lineHeight = 17.sp,
      softWrap = false,
    )
  }
  if (folds) {
    Text(
      if (open) "Show less" else "Show all $count lines",
      modifier = Modifier.clickable(role = Role.Button) { onToggle() }.padding(vertical = 2.dp),
      color = Colors.accent,
      fontSize = 11.sp,
      fontWeight = FontWeight.SemiBold,
    )
  }
}

/** Warnings and Claude's auto-deny time, in the attention colour. */
@Composable
private fun DetailsNotes(notes: List<String>, deadline: String?) {
  notes.forEach { Text(it, color = Colors.amber, fontSize = 11.sp, lineHeight = 15.sp) }
  deadline?.let {
    Text("Auto-denies in $it", color = Colors.amber, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
  }
}

/** A small copy action for the prompt's command body. */
@Composable
private fun CopyLink(onClick: () -> Unit) {
  Text(
    "Copy",
    modifier = Modifier.clip(RoundedCornerShape(Radius.chip)).clickable(role = Role.Button, onClick = onClick)
      .padding(horizontal = Space.s, vertical = 2.dp),
    color = Colors.accent,
    fontSize = 11.sp,
    fontWeight = FontWeight.SemiBold,
  )
}

/**
 * The review step a multi-part dialog stops on: answering the last question does not send the
 * answers, so this is the screen that does. It repeats them — the pane's title is their summary —
 * and offers the one commit and the one way back.
 */
@Composable
private fun ReviewBody(view: PanePromptView) {
  Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
    Text("All answered", color = Colors.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    if (view.title.isNotBlank()) {
      Text(view.title, color = Colors.ink, fontSize = 14.sp, lineHeight = 20.sp)
    }
  }
}

/** Submit commits every answer; Cancel abandons them, which the pane takes as one of its rows. */
@Composable
private fun ReviewActions(view: PanePromptView, host: PanePromptHost, busy: Boolean) {
  Row(
    Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(Space.s, Alignment.End),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    view.cancelOption?.let { cancel ->
      TextButton(onClick = { host.onPick(cancel.id) }, enabled = !busy) {
        Text(cancel.label.ifBlank { "Cancel" }, color = if (cancel.isDanger) Colors.danger else Colors.muted)
      }
    }
    Button(onClick = host.onSubmit, enabled = !busy) {
      if (host.pending == SUBMIT_PENDING) {
        CircularProgressIndicator(Modifier.size(SPINNER_SIZE), color = Colors.onAccent, strokeWidth = 2.dp)
      } else {
        Text("Submit")
      }
    }
  }
}

/**
 * The questions of a multi-part dialog, one chip each: the one on screen is filled in, an
 * answered one carries a check, and a tap moves to it — the phone's stand-in for the desktop's
 * left and right arrows. It scrolls sideways when the names do not fit.
 */
@Composable
private fun QuestionTabs(view: PanePromptView, onSwitch: (Int) -> Unit, busy: Boolean) {
  Row(
    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
    horizontalArrangement = Arrangement.spacedBy(Space.s),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    view.headers.forEachIndexed { tab, name ->
      val current = view.currentTab == tab
      val answered = view.isAnswered(tab)
      Row(
        Modifier.heightIn(min = CHIP_HEIGHT)
          .clip(RoundedCornerShape(Radius.chip))
          .background(if (current) Colors.accent else Colors.key)
          .clickable(enabled = !busy, role = Role.Button) { onSwitch(tab) }
          .padding(horizontal = Space.m, vertical = Space.xs),
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        if (answered) {
          Icon(
            Icons.Default.Check,
            contentDescription = "Answered",
            tint = if (current) Colors.onAccent else Colors.ok,
            modifier = Modifier.size(CHIP_ICON),
          )
        }
        Text(
          cleanOptionLabel(name),
          color = if (current) Colors.onAccent else Colors.muted,
          fontSize = 12.sp,
          maxLines = 1,
        )
      }
    }
  }
}

/**
 * What the dialog is asking and where it is in its run: an attention mark with the header and
 * `1/2` when it names one, then the question itself in the pane's own words.
 */
@Composable
private fun PromptHead(view: PanePromptView) {
  Row(
    Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(Space.s),
    verticalAlignment = Alignment.Top,
  ) {
    Icon(
      Icons.Default.Info,
      contentDescription = null,
      tint = Colors.amber,
      modifier = Modifier.size(QUESTION_ICON),
    )
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      if (!view.showsTabs && view.header != null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(
            view.header,
            modifier = Modifier.weight(1f),
            color = Colors.ink,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
          )
          view.progress?.let {
            Text(it, color = Colors.muted, fontFamily = MonoFamily, fontSize = 11.sp)
          }
        }
      }
      Text(
        view.title,
        color = Colors.amber,
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 19.sp,
      )
    }
  }
}

/**
 * One answer: a full-width target with its number, a checkbox on multi-select dialogs, the label
 * and its explanation; the destructive one stays in the error colour. While a reply is in flight
 * every row dims, and the tapped one shows a spinner instead of its number.
 */
@Composable
private fun PanePromptOptionRow(
  view: PanePromptView,
  option: PanePromptOptionView,
  pending: String?,
  onPick: (String) -> Unit,
) {
  val busy = pending != null
  val tapped = pending == option.id
  Row(
    Modifier.fillMaxWidth().pressScale()
      .clip(RoundedCornerShape(Radius.chip))
      .background(if (busy) Colors.bg else Colors.key)
      .clickable(enabled = !busy) { onPick(option.id) }
      .padding(horizontal = Space.m, vertical = Space.s),
    horizontalArrangement = Arrangement.spacedBy(Space.s),
    verticalAlignment = Alignment.Top,
  ) {
    Box(Modifier.width(NUMBER_WIDTH).padding(top = 2.dp), contentAlignment = Alignment.Center) {
      if (tapped) {
        CircularProgressIndicator(Modifier.size(SPINNER_SIZE), color = Colors.amber, strokeWidth = 2.dp)
      } else {
        Text(
          option.id,
          color = if (busy) Colors.muted else Colors.amber,
          fontSize = 12.sp,
          fontWeight = FontWeight.Bold,
          fontFamily = MonoFamily,
        )
      }
    }
    if (view.multiSelect) {
      Text(
        if (option.checked) "☑" else "☐",
        color = if (busy) Colors.muted else Colors.amber,
        fontSize = 16.sp,
        lineHeight = 20.sp,
      )
    }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(
        cleanOptionLabel(option.label),
        color = when {
          option.isDanger -> Colors.danger
          busy -> Colors.muted
          else -> Colors.ink
        },
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium,
      )
      option.description?.takeIf { it.isNotBlank() }?.let {
        Text(it, color = Colors.muted, fontSize = 12.sp, lineHeight = 17.sp)
      }
    }
  }
}

/** A multi-select dialog's way on: ticking sends nothing, so Continue moves to submit. */
@Composable
private fun ContinueChip(pending: String?, enabled: Boolean, onContinue: () -> Unit) {
  val tapped = pending == SUBMIT_PENDING
  Box(
    Modifier.clip(RoundedCornerShape(Radius.dock))
      .background(if (enabled) Colors.key else Colors.bg)
      .clickable(enabled = enabled, role = Role.Button, onClick = onContinue)
      .padding(horizontal = Space.xl, vertical = Space.s),
  ) {
    if (tapped) {
      CircularProgressIndicator(Modifier.size(SPINNER_SIZE), color = Colors.amber, strokeWidth = 2.dp)
    } else {
      Text(
        "Continue",
        color = if (enabled) Colors.amber else Colors.muted,
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
      )
    }
  }
}

@Composable
private fun PromptError(text: String) {
  Text(text, color = Colors.danger, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

/**
 * The dialog's own free-text answer: what to type, pictures to send with it, and the button that
 * sends both. A picture only travels with typed text — a preset answer has nowhere to carry it —
 * so the strip lives here, not beside the list.
 */
@Composable
private fun CustomAnswer(view: PanePromptView, host: PanePromptHost, busy: Boolean) {
  var draft by rememberSaveable(view.draftKey()) { mutableStateOf("") }
  val option = view.customOption ?: return
  val ready = host.images.items.filter { it.state == AttachmentState.READY }
  val sending = host.images.items.any {
    it.state == AttachmentState.ENCODING || it.state == AttachmentState.UPLOADING
  }
  val canSend = !busy && !sending && (draft.isNotBlank() || ready.isNotEmpty())
  val send = {
    if (canSend) host.onAnswerText(option.id, promptAnswerText(draft, ready.mapNotNull { it.path }))
  }
  if (host.images.items.isNotEmpty()) AttachmentStrip(host.images)
  CustomAnswerRow(
    draft,
    onChange = { draft = it },
    canSend = canSend,
    busy = busy,
    sending = host.pending == option.id,
    onSend = send,
    images = host.images,
  )
}

/** One row: the picture button, what to type, and the button that sends both. */
@Composable
private fun CustomAnswerRow(
  draft: String,
  onChange: (String) -> Unit,
  canSend: Boolean,
  busy: Boolean,
  sending: Boolean,
  onSend: () -> Unit,
  images: ComposerImages,
) {
  Row(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.dock)).background(Colors.key)
      .padding(horizontal = Space.xs, vertical = Space.xs),
    verticalAlignment = Alignment.Bottom,
  ) {
    AnswerImageButton(images, busy)
    BasicTextField(
      value = draft,
      onValueChange = onChange,
      enabled = !busy,
      modifier = Modifier.weight(1f).padding(vertical = Space.s),
      textStyle = TextStyle(color = Colors.ink, fontSize = 15.sp, lineHeight = 21.sp),
      cursorBrush = SolidColor(Colors.accent),
      maxLines = ANSWER_LINES,
      keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
      keyboardActions = KeyboardActions(onSend = { onSend() }),
      decorationBox = { field ->
        Box {
          if (draft.isEmpty()) {
            Text("Or type your answer…", color = Colors.muted, fontSize = 15.sp, maxLines = 1)
          }
          field()
        }
      },
    )
    AnswerSendButton(canSend, sending, onSend)
  }
}

/** The picture button for a typed answer: tap picks photos, long press pastes from the clipboard. */
@Composable
private fun AnswerImageButton(images: ComposerImages, busy: Boolean) {
  Box(
    Modifier.size(ANSWER_BUTTON).clip(CircleShape)
      .combinedClickable(enabled = !busy, onClick = images.onPick, onLongClick = images.onPaste),
    contentAlignment = Alignment.Center,
  ) {
    Icon(
      Icons.Default.Image,
      contentDescription = "Attach a picture to the answer, long press to paste",
      tint = Colors.muted,
      modifier = Modifier.size(ANSWER_ICON),
    )
  }
}

/** The send button for a typed answer, spinning while the reply is on its way. */
@Composable
private fun AnswerSendButton(canSend: Boolean, sending: Boolean, onSend: () -> Unit) {
  IconButton(
    onClick = onSend,
    enabled = canSend,
    modifier = Modifier.size(ANSWER_BUTTON),
    colors = IconButtonDefaults.iconButtonColors(
      containerColor = Colors.accent,
      contentColor = Colors.onAccent,
      disabledContainerColor = Colors.line,
      disabledContentColor = Colors.muted,
    ),
  ) {
    if (sending) {
      CircularProgressIndicator(Modifier.size(SPINNER_SIZE), color = Colors.onAccent, strokeWidth = 2.dp)
    } else {
      Icon(
        Icons.AutoMirrored.Filled.Send,
        contentDescription = "Send the answer",
        modifier = Modifier.size(ANSWER_ICON),
      )
    }
  }
}

/**
 * A row's words without the check mark the pane draws on the row its cursor sits on. The mark
 * comes glued to the row it marks — `Spring ✔ Spring` when the row's description was joined to
 * its label, `Yes ✔` when there was none — and neither reads as an answer. Display only: the
 * engine keeps its marks, since they are what tells a chosen row apart.
 */
internal fun cleanOptionLabel(label: String): String {
  val at = label.indexOf(CHECK_MARK)
  if (at < 0) return label
  val head = label.substring(0, at).trim()
  val tail = label.substring(at + CHECK_MARK.length).trim()
  val repeat = tail.isEmpty() || tail.startsWith(head)
  return when {
    head.isEmpty() -> tail
    repeat -> head
    else -> "$head $tail"
  }
}

/**
 * A typed answer as the pane receives it: what was typed, then each picture's path on the
 * computer. The paths are joined with the text by commas, not line breaks — the pane's prompt
 * flattens newlines — and each keeps the "附件：" prefix so the agent reads it as an attachment
 * rather than as words.
 */
internal fun promptAnswerText(text: String, paths: List<String>): String =
  (listOf(text.trim()) + paths.map { "附件：$it" }).filter { it.isNotEmpty() }.joinToString(", ")

/** The permission prompt, inline above the composer, with a command body to copy. */
@Preview(name = "Pane prompt", showBackground = true, widthDp = 400, heightDp = 620)
@Composable
internal fun PanePromptPreview() {
  PromptPreview(previewPanePrompt)
}

/** The review step, where a multi-part dialog's answers are committed or dropped. */
@Preview(name = "Pane prompt review", showBackground = true, widthDp = 400, heightDp = 520)
@Composable
internal fun PanePromptReviewPreview() {
  PromptPreview(previewPaneReview)
}

/** A prompt bar at the bottom of its page, the way the pane chat shows it. */
@Composable
private fun PromptPreview(view: PanePromptView) {
  RexcTheme(Settings()) {
    Box(Modifier.fillMaxWidth().background(Colors.bg).padding(vertical = Space.l)) {
      PanePromptBar(PanePromptHost(view = view))
    }
  }
}

private val PROMPT_BAR_MAX = 440.dp
private val QUESTION_ICON = 16.dp
private const val DETAILS_MAX_LINES = 12
private val SPINNER_SIZE = 14.dp
private val NUMBER_WIDTH = 18.dp
private val ANSWER_BUTTON = 40.dp
private val CHIP_ICON = 14.dp
private val CHIP_HEIGHT = 40.dp
private const val CHECK_MARK = "✔"
private val ANSWER_ICON = 18.dp
private const val ANSWER_LINES = 3
