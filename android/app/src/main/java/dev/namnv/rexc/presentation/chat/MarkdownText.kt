package dev.namnv.rexc.presentation.chat

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.namnv.rexc.core.ui.theme.Colors
import dev.namnv.rexc.core.ui.theme.MonoFamily
import dev.namnv.rexc.core.ui.theme.Radius
import dev.namnv.rexc.core.ui.theme.Space
import kotlinx.coroutines.delay

/**
 * A Markdown text, block by block. The parse is remembered on the text, so a streamed answer
 * re-parses only when its text changes, not on every frame the timeline recomposes.
 */
@Composable
internal fun MarkdownText(
  text: String,
  modifier: Modifier = Modifier,
  color: Color = Colors.ink,
  fontSize: TextUnit = 15.sp,
  lineHeight: TextUnit = 22.sp,
) {
  val blocks = remember(text) { parseMarkdown(text) }
  Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
    blocks.forEach { block ->
      when (block) {
        is MdBlock.Heading -> Text(
          block.text,
          color = color,
          fontSize = when (block.level) {
            1 -> 18.sp
            2 -> 16.sp
            else -> 15.sp
          },
          fontWeight = FontWeight.Bold,
          lineHeight = 24.sp,
        )
        is MdBlock.Paragraph -> StyledText(block.text, color, fontSize, lineHeight)
        is MdBlock.ListBlock -> MarkdownList(block.items, color, fontSize, lineHeight)
        is MdBlock.Quote -> MarkdownQuote(block.text, color, fontSize, lineHeight)
        is MdBlock.Code -> CodeBlock(block)
        is MdBlock.Table -> MarkdownTable(block, color)
        MdBlock.Rule -> HorizontalDivider(color = Colors.line)
      }
    }
  }
}

/** A paragraph or list entry, with its inline markers turned into styles. */
@Composable
private fun StyledText(
  text: String,
  color: Color,
  fontSize: TextUnit,
  lineHeight: TextUnit,
  modifier: Modifier = Modifier,
  bold: Boolean = false,
) {
  val spans = remember(text) { parseInline(text) }
  val codeBackground = Colors.key
  val linkColor = Colors.accent
  val annotated = remember(spans, color, codeBackground, linkColor, bold) {
    annotate(spans, color, codeBackground, linkColor, bold)
  }
  Text(annotated, modifier = modifier, color = color, fontSize = fontSize, lineHeight = lineHeight)
}

/** One run's styling, as an annotated string; links are clickable through the platform handler. */
private fun annotate(
  spans: List<MdSpan>,
  color: Color,
  codeBackground: Color,
  linkColor: Color,
  bold: Boolean = false,
): AnnotatedString = buildAnnotatedString {
  spans.forEach { span ->
    val style = SpanStyle(
      // Code is fixed-width content: it takes the terminal's neutral, never the body's ink.
      color = when {
        span.link != null -> linkColor
        span.code -> Colors.code
        else -> color
      },
      fontWeight = if (span.bold || bold) FontWeight.Bold else null,
      fontStyle = if (span.italic) FontStyle.Italic else null,
      fontFamily = if (span.code) MonoFamily else null,
      background = if (span.code) codeBackground else Color.Unspecified,
    )
    if (span.link != null) {
      withStyle(style) {
        withLink(LinkAnnotation.Url(span.link)) { append(span.text) }
      }
    } else {
      withStyle(style) { append(span.text) }
    }
  }
}

/** A list, bulleted or numbered, indented by the depth its line carried. */
@Composable
private fun MarkdownList(items: List<MdListItem>, color: Color, fontSize: TextUnit, lineHeight: TextUnit) {
  Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
    items.forEach { item ->
      Row(Modifier.fillMaxWidth().padding(start = (item.depth * INDENT_STEP).dp)) {
        Text(item.marker, color = Colors.muted, fontSize = fontSize, modifier = Modifier.width(MARKER_WIDTH))
        StyledText(item.text, color, fontSize, lineHeight, Modifier.weight(1f))
      }
    }
  }
}

/** A quotation: the page's own rule down its left side, prose faded a step. */
@Composable
private fun MarkdownQuote(text: String, color: Color, fontSize: TextUnit, lineHeight: TextUnit) {
  Row(
    Modifier.fillMaxWidth().height(IntrinsicSize.Min).clip(RoundedCornerShape(Radius.chip))
      .background(Colors.surface),
  ) {
    Box(Modifier.width(RULE_WIDTH).fillMaxHeight().background(Colors.line))
    StyledText(text, color, fontSize, lineHeight, Modifier.weight(1f).padding(Space.m))
  }
}

/** A fenced block: a header with its language and Copy, then the code, scrolling sideways. */
@Composable
private fun CodeBlock(block: MdBlock.Code) {
  val scroll = rememberScrollState()
  var copied by remember(block.text) { mutableStateOf(false) }
  val context = LocalContext.current
  val hasCode = block.text.isNotBlank()
  // The tick is held only for the block that earned it; a new block starts uncopied.
  LaunchedEffect(copied) {
    if (copied) {
      delay(COPIED_FEEDBACK_MS)
      copied = false
    }
  }
  Column(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.chip)).background(Colors.key)
      .padding(Space.s),
    verticalArrangement = Arrangement.spacedBy(Space.xs),
  ) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Text(
        block.language?.lowercase().orEmpty(),
        modifier = Modifier.weight(1f),
        color = Colors.muted,
        fontFamily = MonoFamily,
        fontSize = 11.sp,
      )
      if (hasCode) {
        Text(
          if (copied) "Copied" else "Copy",
          modifier = Modifier.clip(RoundedCornerShape(Radius.chip))
            .clickable(role = Role.Button) {
              context.getSystemService(ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newPlainText("Code", block.text))
              copied = true
            }
            .padding(horizontal = Space.s, vertical = 2.dp),
          color = if (copied) Colors.ok else Colors.muted,
          fontSize = 11.sp,
          fontWeight = FontWeight.SemiBold,
        )
      }
    }
    Box(Modifier.fillMaxWidth().horizontalScroll(scroll)) {
      Text(
        block.text,
        color = Colors.code,
        fontFamily = MonoFamily,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        softWrap = false,
      )
    }
  }
}

private const val INDENT_STEP = 12
private val RULE_WIDTH = 3.dp
private val MARKER_WIDTH = 22.dp
private val TABLE_FONT = 13.sp
private val TABLE_LINE = 18.sp
private const val COPIED_FEEDBACK_MS = 1_500L

/**
 * A table as a grid that scrolls sideways when it is wider than the phone: each column gets a
 * width from its widest cell (Chinese counting double), so columns line up across every row
 * instead of being squeezed to equal slices. The page itself never scrolls horizontally.
 */
@Composable
private fun MarkdownTable(table: MdBlock.Table, color: Color) {
  val widths = remember(table) { tableColumnWidths(table.header, table.rows) }
  val total = widths.sum() + (widths.size - 1).coerceAtLeast(0) * COLUMN_RULE
  Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.chip)).background(Colors.surface)) {
    Column(Modifier.horizontalScroll(rememberScrollState())) {
      TableRow(table.header, widths, total, color, header = true)
      HorizontalDivider(thickness = Dp.Hairline, color = Colors.line)
      table.rows.forEachIndexed { i, row ->
        TableRow(row, widths, total, color, header = false)
        if (i != table.rows.lastIndex) HorizontalDivider(thickness = Dp.Hairline, color = Colors.line)
      }
    }
  }
}

/** Column widths in dp: estimated from the longest cell, bounded so short and long columns stay readable. */
internal fun tableColumnWidths(header: List<String>, rows: List<List<String>>): List<Int> {
  val columns = header.size
  return List(columns) { column ->
    val cells = listOf(header.getOrElse(column) { "" }) + rows.map { it.getOrElse(column) { "" } }
    val units = cells.maxOf { textUnits(it) }
    (units * COLUMN_UNIT_DP + COLUMN_PADDING_DP).toInt().coerceIn(COLUMN_MIN_DP, COLUMN_MAX_DP)
  }
}

/** Display width in Latin-character units: a CJK character takes two columns. */
private fun textUnits(text: String): Int = text.sumOf { c -> if (isWide(c.code)) 2L else 1L }.toInt()

private fun isWide(code: Int): Boolean =
  code in CJK_START..CJK_END || code in COMPAT_START..COMPAT_END || code in FULLWIDTH_START..FULLWIDTH_END

@Composable
private fun TableRow(cells: List<String>, widths: List<Int>, total: Int, color: Color, header: Boolean) {
  Row(
    Modifier.width(total.dp).height(IntrinsicSize.Min)
      .background(if (header) Colors.key else Color.Transparent),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    widths.forEachIndexed { column, width ->
      if (column > 0) {
        Box(Modifier.width(COLUMN_RULE.dp).fillMaxHeight().background(Colors.line.copy(alpha = 0.6f)))
      }
      Box(Modifier.width(width.dp).padding(horizontal = Space.s, vertical = Space.xs)) {
        StyledText(
          text = cells.getOrElse(column) { "" },
          color = color,
          fontSize = TABLE_FONT,
          lineHeight = TABLE_LINE,
          bold = header,
        )
      }
    }
  }
}

private const val COLUMN_RULE = 1
private const val COLUMN_UNIT_DP = 7.2f
private const val COLUMN_PADDING_DP = 20f
private const val COLUMN_MIN_DP = 84
private const val COLUMN_MAX_DP = 260
private const val CJK_START = 0x2E80
private const val CJK_END = 0x9FFF
private const val COMPAT_START = 0xF900
private const val COMPAT_END = 0xFAFF
private const val FULLWIDTH_START = 0xFF00
private const val FULLWIDTH_END = 0xFFEF
