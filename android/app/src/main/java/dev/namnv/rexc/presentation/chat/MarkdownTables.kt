package dev.namnv.rexc.presentation.chat

/**
 * The table half of the Markdown reader: a GFM table is a header line, a separator line
 * (`| --- | ---: |`) right under it, and every following line that still has cells. Anything
 * that does not open with that pair stays prose.
 */

/** A table starts at a line with cells and a separator row right under it (`| --- | --- |`). */
internal fun isTableStart(lines: List<String>, i: Int): Boolean {
  val head = lines.getOrNull(i)?.trim().orEmpty()
  val under = lines.getOrNull(i + 1)?.trim().orEmpty()
  return head.contains('|') && isTableRule(under)
}

/** The separator row of a table: cells of dashes, optionally anchored by colons. */
private fun isTableRule(line: String): Boolean {
  val cells = tableCells(line)
  return line.contains('|') && cells.isNotEmpty() && cells.all(::isTableRuleCell)
}

/** One cell of the separator row: dashes, optionally anchored by colons for alignment. */
private fun isTableRuleCell(cell: String): Boolean =
  cell.isNotEmpty() && cell.contains('-') && cell.all { it == '-' || it == ':' }

/** A header, its separator row, then each following line that still has cells. */
internal fun parseTable(lines: List<String>, start: Int): Parsed {
  val header = tableCells(lines[start])
  val rows = mutableListOf<List<String>>()
  var i = start + 2
  while (i < lines.size && isTableRow(lines[i].trim())) {
    val cells = tableCells(lines[i])
    rows += List(header.size) { col -> cells.getOrElse(col) { "" } }
    i++
  }
  return Parsed(MdBlock.Table(header, rows), i)
}

/** A line that continues the table: it still has cells and is not a rule or a heading. */
private fun isTableRow(line: String): Boolean {
  if (line.isEmpty()) return false
  return line.contains('|') && !isRule(line) && headingLevel(line) == 0
}

/** The cells of one table row: outer pipes dropped, `\|` kept as a pipe in the cell. */
private fun tableCells(line: String): List<String> {
  var body = line.trim()
  if (body.startsWith("|")) body = body.drop(1)
  if (body.endsWith("|") && !body.endsWith("\\|")) body = body.dropLast(1)
  return body.split(CELL_SPLIT).map { it.trim().replace("\\|", "|") }
}

private val CELL_SPLIT = Regex("(?<!\\\\)\\|")
