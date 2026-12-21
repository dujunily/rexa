package dev.namnv.rexc.presentation.chat

import kotlin.test.Test
import kotlin.test.assertEquals

class ChatMarkdownTest {
  private fun spans(text: String) = parseInline(text).map { it.text to it }

  @Test
  fun inline_stylesBoldItalicInlineCodeAndLinks() {
    val parsed = parseInline("a **bold** and *soft* with `code` and [docs](https://x.dev)")
    assertEquals("a ", parsed[0].text)
    assertEquals(true, parsed[1].bold)
    assertEquals("bold", parsed[1].text)
    assertEquals(" and ", parsed[2].text)
    assertEquals(true, parsed[3].italic)
    assertEquals("soft", parsed[3].text)
    assertEquals(" with ", parsed[4].text)
    assertEquals(true, parsed[5].code)
    assertEquals("code", parsed[5].text)
    assertEquals("https://x.dev", parsed[7].link)
    assertEquals("docs", parsed[7].text)
  }

  @Test
  fun inline_keepsSnakeCaseAsWords() {
    assertEquals(listOf("call snake_case_name now"), spans("call snake_case_name now").map { it.first })
    assertEquals(true, parseInline("an _emphasis_ here")[1].italic)
  }

  @Test
  fun inline_leavesMarkersThatAreNeverClosedOnScreen() {
    assertEquals("2 * 3 ** 4 `x", parseInline("2 * 3 ** 4 `x").joinToString("") { it.text })
    assertEquals("[not a link](missing", parseInline("[not a link](missing").joinToString("") { it.text })
  }

  @Test
  fun blocks_readHeadingsListsQuotesFencesAndRules() {
    val text = """
      # Title
      some **prose**
      - first
      - second

      1. one
      > quoted
      ```
      val x = 1
      ```
      ---
    """.trimIndent()
    val blocks = parseMarkdown(text)
    assertEquals(
      listOf("Heading", "Paragraph", "ListBlock", "ListBlock", "Quote", "Code", "Rule"),
      blocks.map { it::class.simpleName },
    )
    assertEquals(1, (blocks[0] as MdBlock.Heading).level)
    assertEquals("Title", (blocks[0] as MdBlock.Heading).text)
    assertEquals(listOf("first", "second"), (blocks[2] as MdBlock.ListBlock).items.map { it.text })
    assertEquals("1.", (blocks[3] as MdBlock.ListBlock).items.single().marker)
    assertEquals("quoted", (blocks[4] as MdBlock.Quote).text)
    assertEquals("val x = 1", (blocks[5] as MdBlock.Code).text)
  }

  @Test
  fun blocks_keepTextThatMerelyLooksLikeSyntaxAsProse() {
    val blocks = parseMarkdown("#hashtag is not a heading\nand 2 * 3 is not a list")
    assertEquals(1, blocks.size)
    assertEquals("#hashtag is not a heading and 2 * 3 is not a list", (blocks.single() as MdBlock.Paragraph).text)
  }

  @Test
  fun blocks_readAGfmTableAsATable() {
    val text = """
      | Name | Value |
      | --- | ---: |
      | alpha | 1 |
      | beta | **2** |
      after the table
    """.trimIndent()
    val blocks = parseMarkdown(text)
    assertEquals(listOf("Table", "Paragraph"), blocks.map { it::class.simpleName })
    val table = blocks[0] as MdBlock.Table
    assertEquals(listOf("Name", "Value"), table.header)
    assertEquals(listOf(listOf("alpha", "1"), listOf("beta", "**2**")), table.rows)
  }

  @Test
  fun blocks_readATableWithoutOuterPipesAndKeepEscapedBars() {
    val text = "a | b\n--- | ---\n1 | 2\nx \\| y | z"
    val table = parseMarkdown(text).single() as MdBlock.Table
    assertEquals(listOf("a", "b"), table.header)
    assertEquals(listOf(listOf("1", "2"), listOf("x | y", "z")), table.rows)
  }

  @Test
  fun blocks_endATableWhereTheCellsStop() {
    val text = "| a | b |\n| --- | --- |\n| 1 | 2 |\na line without a pipe\n- item"
    val blocks = parseMarkdown(text)
    assertEquals(listOf("Table", "Paragraph", "ListBlock"), blocks.map { it::class.simpleName })
    assertEquals(listOf(listOf("1", "2")), (blocks[0] as MdBlock.Table).rows)
  }

  @Test
  fun blocks_treatASeparatorWithoutRowsAsProseNotATable() {
    val blocks = parseMarkdown("text | with a pipe")
    assertEquals(1, blocks.size)
    assertEquals("text | with a pipe", (blocks.single() as MdBlock.Paragraph).text)
  }

  @Test
  fun tableColumns_getWidthFromTheirWidestCellNotEqualSlices() {
    val widths = tableColumnWidths(
      header = listOf("Name", "说明"),
      rows = listOf(listOf("alpha", "短"), listOf("a much longer value", "这是一段很长的中文说明")),
    )
    assertEquals(2, widths.size)
    // A long Latin column grows; Chinese counts double and pushes its column wider still.
    assertEquals(true, widths[0] > tableColumnWidths(listOf("a"), emptyList())[0])
    assertEquals(true, widths[1] > widths[0])
    // Both stay within the readable bounds so a tiny or huge table never collapses or explodes.
    assertEquals(true, widths.all { it in 84..260 })
  }
}
