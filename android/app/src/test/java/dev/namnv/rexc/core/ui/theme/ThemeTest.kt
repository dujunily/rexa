package dev.namnv.rexc.core.ui.theme

import androidx.compose.ui.graphics.Color
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import uniffi.rexc_ffi.TerminalTheme

class ThemeTest {
  private fun theme(background: Long, foreground: Long, ansi: List<Long> = List(16) { 0xFF808080 }) = TerminalTheme(
    name = "Test",
    background = (background and 0xFFFFFFFFL).toUInt(),
    foreground = (foreground and 0xFFFFFFFFL).toUInt(),
    palette = ansi.map { (it and 0xFFFFFFFFL).toUInt() },
  )

  @Test
  fun terminalPalette_wearsTheThemesOwnBackgroundTextAndAnsiHues() {
    val ansi = List(16) { 0xFF808080L }.toMutableList<Long>().apply {
      this[1] = 0xFFCC241DL // red
      this[2] = 0xFF98971AL // green
      this[3] = 0xFFD79921L // yellow
      this[4] = 0xFF458588L // blue
    }
    val palette = terminalPalette(theme(0xFF282828L, 0xFFEBDBB2L, ansi))
    assertEquals(Color(0xFF282828), palette.bg)
    assertEquals(Color(0xFFEBDBB2), palette.ink)
    assertEquals(Color(0xFF458588), palette.accent)
    assertEquals(Color(0xFF98971A), palette.ok)
    assertEquals(Color(0xFFD79921), palette.amber)
    assertEquals(Color(0xFFCC241D), palette.danger)
    assertTrue(palette.dark)
    // Surfaces sit between the background and the text, not at either end.
    assertTrue(contrast(palette.surface, palette.bg) < contrast(palette.ink, palette.bg))
    // Whatever the accent, the ink on it stays readable.
    assertTrue(contrast(palette.accent, palette.onAccent) >= 4.5f)
  }

  @Test
  fun terminalPalette_isLightOnALightBackgroundAndSurvivesAShortPalette() {
    val palette = terminalPalette(theme(0xFFFBF1C7L, 0xFF3C3836L, emptyList()))
    assertEquals(false, palette.dark)
    // Missing ANSI entries fall back instead of failing.
    assertEquals(Dark.accent, palette.accent)
    assertEquals(Dark.danger, palette.danger)
  }

  @Test
  fun readableOn_keepsThePreferredColorWhenItContrastsEnough() {
    assertEquals(Color.White, readableOn(Color(0xFF0A62E8), Color.White))
  }

  @Test
  fun readableOn_switchesToBlackOnALightAccent() {
    val lightAccent = Color(0xFFFFE082)
    assertEquals(Color.Black, readableOn(lightAccent, Color.White))
  }

  @Test
  fun readableOn_switchesToWhiteOnADarkAccentWhenThePreferredInkIsDark() {
    assertEquals(Color.White, readableOn(Color(0xFF1B1F3B), Color(0xFF222222)))
  }

  @Test
  fun contrast_isSymmetricAndSpansOneToTwentyOne() {
    assertEquals(contrast(Color.Black, Color.White), contrast(Color.White, Color.Black))
    assertTrue(contrast(Color.Black, Color.White) in 20.9f..21.1f)
    assertEquals(1f, contrast(Color.Gray, Color.Gray))
  }
}
