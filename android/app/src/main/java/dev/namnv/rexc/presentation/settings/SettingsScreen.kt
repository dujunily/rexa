package dev.namnv.rexc.presentation.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.namnv.rexc.core.ui.theme.Colors
import dev.namnv.rexc.core.ui.theme.MonoFamily
import dev.namnv.rexc.core.ui.theme.Radius
import dev.namnv.rexc.core.ui.theme.Space
import dev.namnv.rexc.data.FONT_FIRA
import dev.namnv.rexc.data.FONT_JETBRAINS
import dev.namnv.rexc.data.FONT_SYSTEM
import dev.namnv.rexc.data.MAX_FONT_SIZE
import dev.namnv.rexc.data.MIN_FONT_SIZE
import dev.namnv.rexc.data.OpenMode
import dev.namnv.rexc.data.TailnetState
import dev.namnv.rexc.data.ThemeMode
import dev.namnv.rexc.presentation.common.TerminalColorsRow

private const val REPO_URL = "https://github.com/Nam0101/rexc"
private const val SIZE_STEP = 0.5f

// Whole and half points between the ends: 7, 7.5 ... 28 has 41 stops inside the range.
private const val SIZE_STOPS = ((MAX_FONT_SIZE - MIN_FONT_SIZE) / SIZE_STEP).toInt() - 1

private val fonts = listOf(
  FONT_JETBRAINS to "JetBrains Mono",
  FONT_FIRA to "Fira Code",
  FONT_SYSTEM to "System monospace",
)

private val themes = listOf(
  Triple(ThemeMode.SYSTEM, "System", "Follow the phone's light or dark setting"),
  Triple(ThemeMode.LIGHT, "Light", null),
  Triple(ThemeMode.DARK, "Dark", null),
  Triple(ThemeMode.TERMINAL, "Terminal", "Flat black everywhere, like the grid"),
  Triple(
    ThemeMode.TERMINAL_COLORS,
    "Terminal colors",
    "Wear the desktop terminal's own colors (or the theme picked under Terminal): its background, text and accents",
  ),
)

/** App preferences, grouped the way you reach for them. Stateless. */
@Composable
fun SettingsScreen(
  state: SettingsUiState,
  onEvent: (SettingsUiEvent) -> Unit,
  onBack: () -> Unit,
  onOpenLicenses: () -> Unit,
  modifier: Modifier = Modifier,
  lockAvailable: Boolean = true,
) {
  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = Colors.bg,
    contentWindowInsets = WindowInsets(0),
  ) { pad ->
    Column(
      Modifier.fillMaxSize().padding(pad).statusBarsPadding().navigationBarsPadding()
        .verticalScroll(rememberScrollState()).padding(horizontal = Space.l),
      verticalArrangement = Arrangement.spacedBy(Space.m),
    ) {
      Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = Space.xs)) {
        IconButton(onClick = onBack) {
          Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Colors.control)
        }
        Text("Settings", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Colors.ink)
      }
      AppearanceSection(state, onEvent)
      TerminalSection(state, onEvent)
      TailnetSection(state, onEvent)
      FeedbackSection(state, onEvent)
      PrivacySection(state.settings.appLock, lockAvailable, onEvent)
      AboutSection(state.version, onOpenLicenses)
    }
  }
}

@Composable
private fun AppearanceSection(state: SettingsUiState, onEvent: (SettingsUiEvent) -> Unit) {
  val s = state.settings
  Section("Appearance", Icons.Default.Palette) {
    Text("Theme", fontSize = 13.sp, color = Colors.muted, modifier = Modifier.padding(start = Space.l, top = Space.m))
    themes.forEach { (mode, label, detail) ->
      RadioRow(label, detail, selected = s.theme == mode) { onEvent(SettingsUiEvent.ThemeChanged(mode)) }
    }
    Divider()
    val colorFromTheme = s.theme == ThemeMode.TERMINAL || s.theme == ThemeMode.TERMINAL_COLORS
    val dynamicOn = s.dynamicColor && state.dynamicColorSupported && !colorFromTheme
    SwitchRow(
      title = "Dynamic color",
      detail = when {
        !state.dynamicColorSupported -> "Needs Android 12 or newer"
        s.theme == ThemeMode.TERMINAL -> "Off in the Terminal theme"
        s.theme == ThemeMode.TERMINAL_COLORS -> "Off in the Terminal colors theme"
        else -> "Take the accent and surfaces from your wallpaper"
      },
      checked = dynamicOn,
      enabled = state.dynamicColorSupported && !colorFromTheme,
      onChange = { onEvent(SettingsUiEvent.DynamicColorChanged(it)) },
    )
    Divider()
    Text("Font", fontSize = 13.sp, color = Colors.muted, modifier = Modifier.padding(start = Space.l, top = Space.m))
    fonts.forEach { (key, label) ->
      RadioRow(label, detail = null, selected = s.font == key) { onEvent(SettingsUiEvent.FontChanged(key)) }
    }
    FontSizeRow(s.fontSize, previewFamily(s.font)) { onEvent(SettingsUiEvent.FontSizeChanged(it)) }
  }
}

/** Fira Code has no bundled file yet, so its preview shows the default mono. */
private fun previewFamily(key: String): FontFamily = if (key == FONT_SYSTEM) FontFamily.Monospace else MonoFamily

@Composable
private fun FontSizeRow(size: Float, family: FontFamily, onCommit: (Float) -> Unit) {
  var live by remember(size) { mutableFloatStateOf(size) }
  Column(Modifier.padding(horizontal = Space.l).padding(bottom = Space.m)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text("Size", color = Colors.ink, fontSize = 16.sp, modifier = Modifier.weight(1f))
      Text("$live pt", color = Colors.muted, fontSize = 13.sp, fontFamily = MonoFamily)
    }
    Slider(
      value = live,
      onValueChange = { live = (it / SIZE_STEP).toInt() * SIZE_STEP },
      onValueChangeFinished = { onCommit(live) },
      valueRange = MIN_FONT_SIZE..MAX_FONT_SIZE,
      steps = SIZE_STOPS,
    )
    Text(
      "\$ ls -la\ndrwxr-xr-x  rexc  src\n-rw-r--r--  rexc  Cargo.toml",
      fontFamily = family,
      fontSize = live.sp,
      color = Colors.ink,
      modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.chip)).background(Colors.bg).padding(Space.m),
    )
  }
}

@Composable
private fun TerminalSection(state: SettingsUiState, onEvent: (SettingsUiEvent) -> Unit) {
  val s = state.settings
  Section("Terminal", Icons.Default.Terminal) {
    TerminalColorsRow(
      themes = state.terminalThemes,
      selected = s.terminalTheme,
      unsetLabel = "From server",
      onSelect = { onEvent(SettingsUiEvent.TerminalThemeChanged(it)) },
      contentPadding = PaddingValues(horizontal = Space.l, vertical = Space.m),
    )
    Divider()
    RadioRow(
      label = "Fit this screen",
      detail = "Opening a pane resizes it to your phone, like taking the keyboard.",
      selected = s.openMode == OpenMode.FIT,
    ) { onEvent(SettingsUiEvent.OpenModeChanged(OpenMode.FIT)) }
    RadioRow(
      label = "Mirror the desktop",
      detail = "Watch at the desktop's size and leave its layout alone. Take over from the pane's menu.",
      selected = s.openMode == OpenMode.MIRROR,
    ) { onEvent(SettingsUiEvent.OpenModeChanged(OpenMode.MIRROR)) }
    Divider()
    SwitchRow(
      title = "Local echo",
      detail = "Show what you type before the server confirms it.",
      checked = s.localEcho,
      onChange = { onEvent(SettingsUiEvent.LocalEchoChanged(it)) },
    )
    SwitchRow(
      title = "Keep screen on",
      detail = "Stop the display from sleeping while a terminal is open.",
      checked = s.keepScreenOn,
      onChange = { onEvent(SettingsUiEvent.KeepScreenOnChanged(it)) },
    )
    SwitchRow(
      title = "Confirm before closing a pane",
      detail = "Ask first, so a stray tap does not kill a running program.",
      checked = s.confirmClosePane,
      onChange = { onEvent(SettingsUiEvent.ConfirmClosePaneChanged(it)) },
    )
  }
}

/**
 * The app's own Tailscale node: no Tailscale app and no VPN on the phone. While it runs,
 * tailnet hosts ({@code *.ts.net}, 100.64/10) go through it; a sign-in opens in the browser.
 */
@Composable
private fun TailnetSection(state: SettingsUiState, onEvent: (SettingsUiEvent) -> Unit) {
  val uri = LocalUriHandler.current
  Section("Tailscale", Icons.Default.Language) {
    SwitchRow(
      title = "Built-in Tailscale",
      detail = if (state.tailnetAvailable) {
        "Reach your Mac from mobile data without the Tailscale app and without a VPN."
      } else {
        "Not in this build."
      },
      checked = state.tailnetEnabled,
      enabled = state.tailnetAvailable,
      onChange = { onEvent(SettingsUiEvent.TailnetEnabledChanged(it)) },
    )
    if (!state.tailnetEnabled) return@Section
    Divider()
    when (val t = state.tailnet) {
      TailnetState.Off -> TailnetStatus("Not running", null)
      TailnetState.Starting -> TailnetStatus("Contacting Tailscale…", null)
      is TailnetState.NeedsLogin -> TailnetAction(
        "Log in to Tailscale",
        "Opens the browser to sign this phone into your tailnet",
      ) { uri.openUri(t.url) }
      is TailnetState.Running -> TailnetStatus("Connected as ${t.name}", t.ips.firstOrNull())
      is TailnetState.Error -> TailnetStatus(t.message, null, danger = true)
    }
    if (state.tailnet !is TailnetState.Off) {
      Divider()
      TailnetAction("Log out", "Forget this phone's sign-in; the next start needs a new one") {
        onEvent(SettingsUiEvent.TailnetLogout)
      }
    }
  }
}

/** A line of the tailnet card: the node's state, and its address when it has one. */
@Composable
private fun TailnetStatus(title: String, detail: String?, danger: Boolean = false) {
  Column(Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.m)) {
    Text(title, color = if (danger) Colors.danger else Colors.ink, fontSize = 16.sp)
    if (detail != null) Text(detail, color = Colors.muted, fontSize = 12.sp, fontFamily = MonoFamily)
  }
}

/** A tap on the tailnet card: the sign-in link, or logging out. */
@Composable
private fun TailnetAction(title: String, detail: String?, onClick: () -> Unit) {
  Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = Space.l, vertical = Space.m)) {
    Text(title, color = Colors.accent, fontSize = 16.sp)
    if (detail != null) Text(detail, color = Colors.muted, fontSize = 12.sp)
  }
}

@Composable
private fun FeedbackSection(state: SettingsUiState, onEvent: (SettingsUiEvent) -> Unit) {
  Section("Feedback", Icons.Default.Vibration) {
    SwitchRow(
      title = "Haptics",
      detail = "A short tick on keys, selection and long presses.",
      checked = state.settings.haptics,
      onChange = { onEvent(SettingsUiEvent.HapticsChanged(it)) },
    )
  }
}

/** Without a screen lock there is nothing to ask for: the switch stays off and says why. */
@Composable
private fun PrivacySection(appLock: Boolean, available: Boolean, onEvent: (SettingsUiEvent) -> Unit) {
  Section("Privacy", Icons.Default.Lock) {
    SwitchRow(
      title = "App lock",
      detail = if (available || appLock) {
        "Ask for your fingerprint or screen lock on launch and after 30 s away."
      } else {
        "Set a screen lock on this phone first."
      },
      checked = appLock,
      enabled = available || appLock,
      onChange = { onEvent(SettingsUiEvent.AppLockChanged(it)) },
    )
  }
}

@Composable
private fun AboutSection(version: String, onOpenLicenses: () -> Unit) {
  val uri = LocalUriHandler.current
  Section("About", Icons.Default.Info) {
    Row(Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.m)) {
      Text("Version", color = Colors.ink, fontSize = 16.sp, modifier = Modifier.weight(1f))
      Text(version, color = Colors.muted, fontSize = 16.sp, fontFamily = MonoFamily)
    }
    Divider()
    Column(Modifier.fillMaxWidth().clickable { uri.openUri(REPO_URL) }.padding(Space.l)) {
      Text("Source code", color = Colors.accent, fontSize = 16.sp)
      Text("github.com/Nam0101/rexc", color = Colors.muted, fontSize = 12.sp)
    }
    Divider()
    Column(Modifier.fillMaxWidth().clickable(onClickLabel = "Open", onClick = onOpenLicenses).padding(Space.l)) {
      Text("Open-source licenses", color = Colors.ink, fontSize = 16.sp)
      Text("rexa and the code and libraries it ships", color = Colors.muted, fontSize = 12.sp)
    }
  }
}

/** A titled group: an icon and a small heading over one rounded surface of rows. */
@Composable
private fun Section(title: String, icon: ImageVector, content: @Composable ColumnScope.() -> Unit) {
  Column {
    SectionTitle(title, icon)
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.card)).background(Colors.surface), content = content)
  }
}

/** A section's small heading: an icon and its title. */
@Composable
internal fun SectionTitle(title: String, icon: ImageVector) {
  Row(
    verticalAlignment = Alignment.CenterVertically,
    modifier = Modifier.padding(start = Space.xs, bottom = Space.s),
  ) {
    Icon(icon, contentDescription = null, tint = Colors.muted, modifier = Modifier.size(16.dp))
    Text(
      title,
      fontSize = 13.sp,
      fontWeight = FontWeight.SemiBold,
      color = Colors.muted,
      modifier = Modifier.padding(start = Space.s),
    )
  }
}

@Composable
internal fun Divider() {
  HorizontalDivider(color = Colors.line, modifier = Modifier.padding(horizontal = Space.l))
}

@Composable
private fun SwitchRow(
  title: String,
  detail: String,
  checked: Boolean,
  onChange: (Boolean) -> Unit,
  enabled: Boolean = true,
) {
  Row(
    Modifier.fillMaxWidth().clickable(enabled = enabled) { onChange(!checked) }
      .padding(horizontal = Space.l, vertical = Space.m),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(Modifier.weight(1f).padding(end = Space.m)) {
      Text(title, color = if (enabled) Colors.ink else Colors.muted, fontSize = 16.sp)
      Text(detail, color = Colors.muted, fontSize = 12.sp)
    }
    Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
  }
}

@Composable
private fun RadioRow(label: String, detail: String?, selected: Boolean, onClick: () -> Unit) {
  Row(
    Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = Space.l, vertical = Space.s),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    RadioButton(selected = selected, onClick = null)
    Column(Modifier.padding(start = Space.m)) {
      Text(label, color = Colors.ink, fontSize = 16.sp)
      if (detail != null) Text(detail, color = Colors.muted, fontSize = 12.sp)
    }
  }
}
