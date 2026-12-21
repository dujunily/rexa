package dev.namnv.rexc.presentation.chat

/**
 * A light Markdown reader for what the agent writes: enough of it that prose reads as prose —
 * bold, italics, inline code and fenced blocks, headings, lists, quotes, links, rules and tables
 * — and nothing else. It is not CommonMark: unknown syntax stays on screen as the words it is
 * made of, which is what a chat needs when the text is still arriving.
 */

/** One run of a line with the styling the markers around it asked for. */
internal data class MdSpan(
  val text: String,
  val bold: Boolean = false,
  val italic: Boolean = false,
  val code: Boolean = false,
  val link: String? = null,
)

/** One list entry: the marker as written, its text, and how deep it sits. */
internal data class MdListItem(val marker: String, val text: String, val depth: Int)

/** One block of a Markdown text, as the timeline draws it. */
internal sealed interface MdBlock {
  data class Heading(val level: Int, val text: String) : MdBlock

  data class Paragraph(val text: String) : MdBlock

  data class ListBlock(val items: List<MdListItem>) : MdBlock

  data class Quote(val text: String) : MdBlock

  data class Code(val text: String, val language: String?) : MdBlock

  data object Rule : MdBlock

  /** A table: its header cells and one list of cells per row, as GFM writes them. */
  data class Table(val header: List<String>, val rows: List<List<String>>) : MdBlock
}

/**
 * The blocks of [text]. Lines the reader does not know are kept as prose, never dropped: a chat
 * that loses words is worse than one that shows a stray asterisk.
 */
internal fun parseMarkdown(text: String): List<MdBlock> {
  val blocks = mutableListOf<MdBlock>()
  val lines = text.lines()
  var i = 0
  while (i < lines.size) {
    val trimmed = lines[i].trim()
    if (trimmed.isEmpty()) {
      i++
      continue
    }
    val level = headingLevel(trimmed)
    val parsed = when {
      trimmed.startsWith(FENCE) -> parseFence(lines, i)
      isTableStart(lines, i) -> parseTable(lines, i)
      isRule(trimmed) -> Parsed(MdBlock.Rule, i + 1)
      level > 0 -> Parsed(MdBlock.Heading(level, trimmed.drop(level).trim()), i + 1)
      trimmed.startsWith(QUOTE) -> parseQuote(lines, i)
      listMarker(trimmed) != null -> parseList(lines, i)
      else -> parseParagraph(lines, i)
    }
    blocks += parsed.block
    i = parsed.next
  }
  return blocks
}

/** One block and the line that follows it. */
internal data class Parsed(val block: MdBlock, val next: Int)

/** A fenced block from its opening fence to just past its closing one. */
private fun parseFence(lines: List<String>, start: Int): Parsed {
  val language = lines[start].trim().removePrefix(FENCE).trim().takeIf { it.isNotEmpty() }
  val body = mutableListOf<String>()
  var i = start + 1
  while (i < lines.size && !lines[i].trim().startsWith(FENCE)) {
    body += lines[i]
    i++
  }
  if (i < lines.size) i++
  return Parsed(MdBlock.Code(body.joinToString("\n"), language), i)
}

/** Consecutive quoted lines as one quotation. */
private fun parseQuote(lines: List<String>, start: Int): Parsed {
  val quoted = mutableListOf<String>()
  var i = start
  while (i < lines.size && lines[i].trim().startsWith(QUOTE)) {
    quoted += lines[i].trim().removePrefix(QUOTE).trim()
    i++
  }
  return Parsed(MdBlock.Quote(quoted.joinToString("\n")), i)
}

/** Consecutive list lines as one list, each keeping its marker and its indent. */
private fun parseList(lines: List<String>, start: Int): Parsed {
  val items = mutableListOf<MdListItem>()
  var i = start
  while (i < lines.size) {
    val marker = listMarker(lines[i].trim()) ?: break
    items += MdListItem(marker.marker, marker.text, depthOf(lines[i]))
    i++
  }
  return Parsed(MdBlock.ListBlock(items), i)
}

/** Consecutive plain lines as one paragraph, the way Markdown joins soft-wrapped prose. */
private fun parseParagraph(lines: List<String>, start: Int): Parsed {
  val paragraph = mutableListOf<String>()
  var i = start
  while (i < lines.size && !endsParagraph(lines, i)) {
    paragraph += lines[i].trim()
    i++
  }
  return Parsed(MdBlock.Paragraph(paragraph.joinToString(" ")), i)
}

/** Whether the line at [i] is where a paragraph stops: blank, another block, or a table. */
private fun endsParagraph(lines: List<String>, i: Int): Boolean {
  val trimmed = lines[i].trim()
  return trimmed.isEmpty() || startsBlock(trimmed) || isTableStart(lines, i)
}

/** Splits one line into plain and styled runs: bold, italic, inline code and links. */
internal fun parseInline(text: String): List<MdSpan> {
  val spans = mutableListOf<MdSpan>()
  scanInline(text, MdSpan(""), spans)
  return spans.filter { it.text.isNotEmpty() }
}

private fun scanInline(text: String, style: MdSpan, out: MutableList<MdSpan>) {
  var plainFrom = 0
  var i = 0
  while (i < text.length) {
    val marker = markerAt(text, i)
    if (marker == null) {
      i++
      continue
    }
    if (i > plainFrom) out += style.copy(text = text.substring(plainFrom, i))
    scanInline(marker.inner, marker.styled(style), out)
    i = marker.end
    plainFrom = i
  }
  if (plainFrom < text.length) out += style.copy(text = text.substring(plainFrom))
}

/** A marker pair found at one index: what it wraps, where it ends, and what it turns on. */
private data class Marker(
  val inner: String,
  val end: Int,
  val bold: Boolean = false,
  val italic: Boolean = false,
  val code: Boolean = false,
  val link: String? = null,
) {
  fun styled(style: MdSpan): MdSpan = style.copy(
    bold = style.bold || bold,
    italic = style.italic || italic,
    code = style.code || code,
    link = link ?: style.link,
  )
}

private fun markerAt(text: String, at: Int): Marker? = when (text[at]) {
  '`' -> paired(text, at, "`", code = true)
  '[' -> linkAt(text, at)
  '*' -> if (text.startsWith("**", at)) paired(text, at, "**", bold = true) else paired(text, at, "*", italic = true)
  // An underscore inside a word is part of the word (snake_case), not an italic marker.
  '_' -> if (at == 0 || !text[at - 1].isLetterOrDigit()) {
    if (text.startsWith("__", at)) paired(text, at, "__", bold = true) else paired(text, at, "_", italic = true)
  } else {
    null
  }
  else -> null
}

/** [marker] opened at [at] and closed later on the same line; null when it is never closed. */
private fun paired(
  text: String,
  at: Int,
  marker: String,
  bold: Boolean = false,
  italic: Boolean = false,
  code: Boolean = false,
): Marker? {
  val close = text.indexOf(marker, at + marker.length)
  if (close <= at + marker.length) return null
  // Emphasis has to touch words: `2 * 3` and bullet-looking lines are not styling.
  val emphasis = marker in EMPHASIS &&
    (text[at + marker.length].isWhitespace() || text[close - 1].isWhitespace())
  val insideWord = marker == "_" && close + 1 < text.length && text[close + 1].isLetterOrDigit()
  return if (emphasis || insideWord) {
    null
  } else {
    Marker(text.substring(at + marker.length, close), close + marker.length, bold, italic, code)
  }
}

/** `[words](url)`: the words keep their styling, the url becomes the link. */
private fun linkAt(text: String, at: Int): Marker? {
  val middle = text.indexOf("](", at + 1)
  val end = if (middle > at + 1) text.indexOf(')', middle + 2) else -1
  return if (middle > at + 1 && end > middle + 2) {
    Marker(text.substring(at + 1, middle), end + 1, link = text.substring(middle + 2, end))
  } else {
    null
  }
}

private fun startsBlock(trimmed: String): Boolean = trimmed.startsWith(FENCE) || isRule(trimmed) ||
  headingLevel(trimmed) > 0 || trimmed.startsWith(QUOTE) || listMarker(trimmed) != null

/** A line of only one repeated marker, three or more long: a rule. */
internal fun isRule(trimmed: String): Boolean = trimmed.length >= RULE_MIN &&
  trimmed.all { it == trimmed[0] } && trimmed[0] in RULE_CHARS

/** `#`, `##` or `###` followed by a space; deeper levels are left as words. */
internal fun headingLevel(trimmed: String): Int {
  val hashes = trimmed.takeWhile { it == '#' }.length
  return if (hashes in 1..HEADING_LEVELS && trimmed.getOrNull(hashes) == ' ') hashes else 0
}

/** The bullet or number a list line starts with, and the text after it. */
private fun listMarker(trimmed: String): MdListItem? {
  val bullet = BULLETS.firstOrNull { trimmed.startsWith("$it ") }
  if (bullet != null) return MdListItem(BULLET_MARK, trimmed.drop(2).trim(), 0)
  val number = ORDERED.find(trimmed)
  return number?.let { MdListItem("${it.groupValues[1]}.", trimmed.drop(it.value.length).trim(), 0) }
}

/** How many two-space steps a list line is indented by, capped so deep nesting stays readable. */
private fun depthOf(line: String): Int = (line.takeWhile { it == ' ' }.length / 2).coerceAtMost(MAX_DEPTH)

private const val FENCE = "```"
private const val QUOTE = ">"
private const val RULE_MIN = 3
private const val HEADING_LEVELS = 3
private const val MAX_DEPTH = 3
private val BULLETS = listOf("-", "*", "+")
private const val BULLET_MARK = "•"
private val RULE_CHARS = setOf('-', '*', '_')
private val EMPHASIS = setOf("*", "**", "_", "__")
private val ORDERED = Regex("^(\\d{1,3})[.)]\\s+")
