package dev.namnv.rexc.presentation.licenses

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.namnv.rexc.core.ui.theme.Colors
import dev.namnv.rexc.core.ui.theme.MonoFamily
import dev.namnv.rexc.core.ui.theme.Radius
import dev.namnv.rexc.core.ui.theme.Space
import dev.namnv.rexc.data.OssLicense
import dev.namnv.rexc.presentation.settings.Divider
import dev.namnv.rexc.presentation.settings.SectionTitle

private val LicenseGroupKind.icon: ImageVector
  get() = when (this) {
    LicenseGroupKind.REXC -> Icons.Default.Terminal
    LicenseGroupKind.ADAPTED -> Icons.Default.Code
    LicenseGroupKind.ANDROID -> Icons.Default.Android
    LicenseGroupKind.RUST -> Icons.Default.Build
  }

/** rexc's license, then every library it ships, in Settings' grouped style. A tap opens the full text. Stateless. */
@Composable
fun LicensesScreen(
  state: LicensesUiState,
  onEvent: (LicensesUiEvent) -> Unit,
  onBack: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = Colors.bg,
    contentWindowInsets = WindowInsets(0),
  ) { pad ->
    // Lazy: the Android and Rust groups together run to a couple of hundred rows.
    LazyColumn(
      Modifier.fillMaxSize().padding(pad).statusBarsPadding().navigationBarsPadding(),
      contentPadding = PaddingValues(start = Space.l, end = Space.l, bottom = Space.l),
    ) {
      item {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = Space.xs)) {
          IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Colors.control)
          }
          Text("Open-source licenses", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Colors.ink)
        }
      }
      if (state.loading) {
        item {
          Box(Modifier.fillMaxWidth().padding(Space.xl), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
          }
        }
      }
      state.groups.forEach { group ->
        item(contentType = "title") {
          Box(Modifier.padding(top = Space.m)) { SectionTitle(group.kind.title, group.kind.icon) }
        }
        itemsIndexed(group.entries, contentType = { _, _ -> "row" }) { index, entry ->
          LicenseRow(entry, first = index == 0, last = index == group.entries.lastIndex) {
            onEvent(LicensesUiEvent.Open(entry))
          }
        }
      }
    }
  }
  state.open?.let { LicenseSheet(it, onDismiss = { onEvent(LicensesUiEvent.Dismiss) }) }
}

/** One row of a group's rounded surface: name and version, the license under them. */
@Composable
private fun LicenseRow(entry: OssLicense, first: Boolean, last: Boolean, onClick: () -> Unit) {
  val top = if (first) Radius.card else 0.dp
  val bottom = if (last) Radius.card else 0.dp
  Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(top, top, bottom, bottom)).background(Colors.surface)) {
    if (!first) Divider()
    Column(
      Modifier.fillMaxWidth().clickable(onClickLabel = "Show license", onClick = onClick)
        .padding(horizontal = Space.l, vertical = Space.m),
    ) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(entry.name, color = Colors.ink, fontSize = 16.sp, modifier = Modifier.weight(1f))
        entry.version?.let {
          Text(
            it,
            color = Colors.muted,
            fontSize = 12.sp,
            fontFamily = MonoFamily,
            modifier = Modifier.padding(start = Space.s),
          )
        }
      }
      Text(entry.license, color = Colors.muted, fontSize = 12.sp)
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LicenseSheet(entry: OssLicense, onDismiss: () -> Unit) {
  ModalBottomSheet(
    onDismissRequest = onDismiss,
    containerColor = Colors.surface,
    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
  ) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = Space.xl).padding(bottom = Space.xl)) {
      Text(entry.name, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Colors.ink)
      Text(listOfNotNull(entry.version, entry.license).joinToString(" · "), fontSize = 13.sp, color = Colors.muted)
      Spacer(Modifier.height(Space.l))
      Text(entry.text.ifEmpty { "No license text was bundled for this entry." }, fontSize = 13.sp, color = Colors.ink)
    }
  }
}
