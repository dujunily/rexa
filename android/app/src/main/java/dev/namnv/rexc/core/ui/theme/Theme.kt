package dev.namnv.rexc.core.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import dev.namnv.rexc.R
import dev.namnv.rexc.data.Settings
import dev.namnv.rexc.data.ThemeMode
import uniffi.rexc_ffi.TerminalTheme

/**
 * One design system in two appearances: grouped paper by day, near-black at
 * night. One blue for anything you can act on; green, amber and red only for state.
 */
internal data class Palette(
  val dark: Boolean,
  val bg: Color,
  val surface: Color,
  val raised: Color,
  val key: Color,
  val keyOn: Color,
  val line: Color,
  val ink: Color,
  /** Code and other fixed-width content: a terminal prints it in its neutral, not its ink. */
  val code: Color,
  /** Icons and other controls: neutral, so the theme's text color stays on the text. */
  val control: Color,
  val muted: Color,
  val accent: Color,
  val onAccent: Color,
  val ok: Color,
  val amber: Color,
  val danger: Color,
  val badge: Color,
  val badgeInk: Color,
  val scrim: Color,
)

internal val Light = Palette(
  dark = false,
  bg = Color(0xFFF2F2F7),
  surface = Color(0xFFFFFFFF),
  raised = Color(0xFFFFFFFF),
  key = Color(0xFFE9E9EF),
  keyOn = Color(0xFFDCE7FB),
  line = Color(0xFFD9D9DE),
  ink = Color(0xFF1C1C1E),
  code = Color(0xFF1C1C1E),
  control = Color(0xFF1C1C1E),
  muted = Color(0xFF63636A),
  accent = Color(0xFF0A62E8),
  onAccent = Color(0xFFFFFFFF),
  ok = Color(0xFF137A3D),
  amber = Color(0xFF9A6300),
  danger = Color(0xFFC7162B),
  badge = Color(0xFF1C1C1E),
  badgeInk = Color(0xFF30D158),
  scrim = Color(0x40000000),
)

internal val Dark = Palette(
  dark = true,
  bg = Color(0xFF0A0A0B),
  surface = Color(0xFF161618),
  raised = Color(0xFF242427),
  key = Color(0xFF232326),
  keyOn = Color(0xFF12345C),
  line = Color(0xFF2C2C2E),
  ink = Color(0xFFF2F2F7),
  code = Color(0xFFF2F2F7),
  control = Color(0xFFF2F2F7),
  muted = Color(0xFF98989F),
  accent = Color(0xFF0A84FF),
  onAccent = Color(0xFFFFFFFF),
  ok = Color(0xFF30D158),
  amber = Color(0xFFFFD60A),
  danger = Color(0xFFFF453A),
  badge = Color(0xFF2C2C2E),
  badgeInk = Color(0xFF30D158),
  scrim = Color(0x99000000),
)

/** The terminal look for the whole app: flat black chrome, nothing but ink on it. */
private val TerminalLook = Dark.copy(
  bg = Color(0xFF000000),
  surface = Color(0xFF0D0D0F),
  raised = Color(0xFF1A1A1D),
  key = Color(0xFF1A1A1D),
  line = Color(0xFF26262A),
)

/** The palette in use, read through state so colors recompose on a light/dark switch. */
object Colors {
  private var palette by mutableStateOf(Light)
  val bg: Color get() = palette.bg
  val surface: Color get() = palette.surface
  val raised: Color get() = palette.raised
  val key: Color get() = palette.key
  val keyOn: Color get() = palette.keyOn
  val line: Color get() = palette.line
  val ink: Color get() = palette.ink
  val code: Color get() = palette.code
  val control: Color get() = palette.control
  val muted: Color get() = palette.muted
  val accent: Color get() = palette.accent
  val onAccent: Color get() = palette.onAccent
  val ok: Color get() = palette.ok
  val amber: Color get() = palette.amber
  val danger: Color get() = palette.danger
  val badge: Color get() = palette.badge
  val badgeInk: Color get() = palette.badgeInk
  val scrim: Color get() = palette.scrim
  val isDark: Boolean get() = palette.dark

  internal fun use(next: Palette) {
    if (palette != next) palette = next
  }
}

object Space {
  val xs = 4.dp
  val s = 8.dp
  val m = 12.dp
  val l = 16.dp
  val xl = 20.dp
}

object Radius {
  val chip = 12.dp
  val card = 16.dp
  val dock = 22.dp
}

val MonoFamily = FontFamily(
  Font(R.font.jetbrains_mono_regular),
  Font(R.font.jetbrains_mono_bold, FontWeight.Bold),
)

private const val MIN_TEXT_CONTRAST = 4.5f

/** Material You mapped onto the app's palette; state colors stay fixed so green still means "ok". */
internal fun dynamicPalette(scheme: ColorScheme, base: Palette): Palette = base.copy(
  bg = if (base.dark) scheme.surfaceContainerLowest else scheme.surfaceContainerLow,
  surface = if (base.dark) scheme.surfaceContainerLow else scheme.surfaceContainerLowest,
  raised = if (base.dark) scheme.surfaceContainerHigh else scheme.surfaceContainerLowest,
  key = scheme.surfaceContainerHighest,
  keyOn = scheme.primaryContainer,
  line = scheme.outlineVariant,
  ink = scheme.onSurface,
  muted = scheme.onSurfaceVariant,
  accent = scheme.primary,
  onAccent = readableOn(scheme.primary, scheme.onPrimary),
  danger = scheme.error,
)

/** [preferred] if it reads on [bg], else whichever of black and white contrasts more. */
internal fun readableOn(bg: Color, preferred: Color): Color {
  if (contrast(bg, preferred) >= MIN_TEXT_CONTRAST) return preferred
  return if (contrast(bg, Color.White) >= contrast(bg, Color.Black)) Color.White else Color.Black
}

private const val LUMINANCE_OFFSET = 0.05f

/** WCAG contrast ratio between two colors. */
internal fun contrast(a: Color, b: Color): Float {
  val x = a.luminance()
  val y = b.luminance()
  return (maxOf(x, y) + LUMINANCE_OFFSET) / (minOf(x, y) + LUMINANCE_OFFSET)
}

/**
 * A terminal theme's colors as an app palette, so the phone looks like the terminal it belongs
 * to: the terminals' background and text, a surface a shade off each, the accent from ANSI blue,
 * and state colors from the ANSI red/green/yellow they are drawn in.
 */
internal fun terminalPalette(theme: TerminalTheme): Palette {
  val bg = Color(theme.background.toLong())
  val ink = Color(theme.foreground.toLong())
  val ansi = theme.palette.map { Color(it.toLong()) }
  fun ansiOr(index: Int, fallback: Color): Color = ansi.getOrNull(index) ?: fallback
  val accent = ansiOr(ANSI_BLUE, Dark.accent)
  val ok = ansiOr(ANSI_GREEN, Dark.ok)
  val amber = ansiOr(ANSI_YELLOW, Dark.amber)
  val danger = ansiOr(ANSI_RED, Dark.danger)
  val dark = bg.luminance() < MID_LUMINANCE
  // The theme's ink is for the body, where a terminal prints prose; its neutral (the light
  // gray a terminal draws code and prompts in) carries everything else, so buttons and code
  // do not come out in the ink's hue.
  val neutral = ansiOr(if (dark) ANSI_BRIGHT else ANSI_BRIGHT_BLACK, ink)

  // Surfaces climb from the background toward the neutral, not toward the ink: the chrome
  // takes the theme's gray, its text color stays on the text.
  fun mix(fraction: Float): Color = lerp(bg, neutral, fraction)
  return Palette(
    dark = dark,
    bg = bg,
    surface = mix(SURFACE_STEP),
    raised = mix(RAISED_STEP),
    key = mix(KEY_STEP),
    keyOn = lerp(bg, accent, KEY_ON_TINT),
    line = mix(LINE_STEP),
    ink = ink,
    code = neutral,
    control = neutral,
    muted = lerp(neutral, bg, MUTED_FADE),
    accent = accent,
    onAccent = readableOn(accent, Color.White),
    ok = ok,
    amber = amber,
    danger = danger,
    badge = mix(RAISED_STEP),
    badgeInk = ok,
    scrim = if (dark) DARK_SCRIM else LIGHT_SCRIM,
  )
}

// The 16-color ANSI indexes the app reads its accent and state colors from.
private const val ANSI_RED = 1
private const val ANSI_GREEN = 2
private const val ANSI_YELLOW = 3
private const val ANSI_BLUE = 4
private const val ANSI_BRIGHT = 15
private const val ANSI_BRIGHT_BLACK = 8

/** How far each surface sits from the background toward the text color. */
private const val SURFACE_STEP = 0.05f
private const val RAISED_STEP = 0.09f
private const val KEY_STEP = 0.13f
private const val LINE_STEP = 0.18f

/** How much of the accent colors a chosen chip's fill. */
private const val KEY_ON_TINT = 0.22f

/** How far muted text fades from the theme's own text color toward its background. */
private const val MUTED_FADE = 0.4f

/** Below this brightness a background counts as dark. */
private const val MID_LUMINANCE = 0.5f
private val DARK_SCRIM = Color(0x99000000)
private val LIGHT_SCRIM = Color(0x40000000)

/** How far the dark look's selection highlight lifts from the accent toward the text color. */
private const val SELECTION_LIFT_DARK = 0.30f

/** The drag handles sit on the background, not under text, so they lift further. */
private const val HANDLE_LIFT_DARK = 0.45f
private const val SELECTION_ALPHA_DARK = 0.60f
private const val SELECTION_ALPHA_LIGHT = 0.32f

@Composable
fun RexcTheme(
  settings: Settings,
  themes: List<TerminalTheme> = emptyList(),
  /** The desktop client's own terminal colors, when the host has sent them. */
  desktopTheme: TerminalTheme? = null,
  content: @Composable () -> Unit,
) {
  val systemDark = isSystemInDarkTheme()
  // "Terminal colors" wears the theme picked for terminals; with none picked it wears the
  // desktop's own palette, and only falls back to dark when the host has not sent one yet.
  val picked = if (settings.theme == ThemeMode.TERMINAL_COLORS) {
    (themes.firstOrNull { it.name == settings.terminalTheme } ?: desktopTheme)?.let(::terminalPalette)
  } else {
    null
  }
  val dark = when (settings.theme) {
    ThemeMode.SYSTEM -> systemDark
    ThemeMode.DARK, ThemeMode.TERMINAL, ThemeMode.TERMINAL_COLORS -> picked?.dark ?: true
    ThemeMode.LIGHT -> false
  }
  val context = LocalContext.current
  val dynamic = settings.dynamicColor && settings.theme != ThemeMode.TERMINAL &&
    settings.theme != ThemeMode.TERMINAL_COLORS && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
  val palette = when {
    picked != null -> picked
    settings.theme == ThemeMode.TERMINAL -> TerminalLook
    dynamic -> {
      val scheme = if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
      dynamicPalette(scheme, if (dark) Dark else Light)
    }
    dark -> Dark
    else -> Light
  }
  val view = LocalView.current
  SideEffect {
    Colors.use(palette)
    val window = view.context.findActivity()?.window ?: return@SideEffect
    WindowCompat.getInsetsController(window, view).apply {
      isAppearanceLightStatusBars = !dark
      isAppearanceLightNavigationBars = !dark
    }
  }
  // The selection highlight: Material's default is the accent at 40%, which all but vanishes on
  // the near-black terminal look — and a terminal palette's ANSI blue can be darker still, so a
  // selection reads as "nothing happened". Lifting the color toward the text color keeps it
  // visible whatever the accent is, and more of it makes the selection read at a glance.
  val selection = remember(palette) { palette.selectionColors() }
  // Inside MaterialTheme, not around it: MaterialTheme installs its own selection colors.
  MaterialTheme(colorScheme = palette.toScheme()) {
    CompositionLocalProvider(LocalTextSelectionColors provides selection, content = content)
  }
}

/** [Palette]'s text-selection colors; see the call site for why the defaults are too faint. */
private fun Palette.selectionColors(): TextSelectionColors {
  val lift = if (dark) SELECTION_LIFT_DARK else 0f
  return TextSelectionColors(
    handleColor = lerp(accent, ink, if (dark) HANDLE_LIFT_DARK else 0f),
    backgroundColor = lerp(accent, ink, lift).copy(alpha = if (dark) SELECTION_ALPHA_DARK else SELECTION_ALPHA_LIGHT),
  )
}

private fun Palette.toScheme(): ColorScheme {
  val base = if (dark) darkColorScheme() else lightColorScheme()
  return base.copy(
    primary = accent, onPrimary = onAccent, background = bg, onBackground = ink,
    surface = surface, onSurface = ink, onSurfaceVariant = muted, outline = line,
    outlineVariant = line, surfaceContainer = raised, surfaceContainerHigh = raised,
    surfaceContainerHighest = key, surfaceVariant = key, error = danger, scrim = scrim,
  )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
  is Activity -> this
  is ContextWrapper -> baseContext.findActivity()
  else -> null
}
