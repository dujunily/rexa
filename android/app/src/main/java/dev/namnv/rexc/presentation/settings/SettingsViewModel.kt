package dev.namnv.rexc.presentation.settings

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.namnv.rexc.BuildConfig
import dev.namnv.rexc.core.dispatcher.WHILE_UI_SUBSCRIBED
import dev.namnv.rexc.data.EngineRepository
import dev.namnv.rexc.data.SettingsRepository
import dev.namnv.rexc.data.Tailnet
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Edits the user's preferences; every change is written straight through to the store. */
@HiltViewModel
class SettingsViewModel @Inject constructor(
  private val repo: SettingsRepository,
  private val tailnet: Tailnet,
  engine: EngineRepository,
) : ViewModel() {
  private val static = SettingsUiState(
    version = BuildConfig.VERSION_NAME,
    dynamicColorSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
    terminalThemes = engine.terminalThemes,
  )

  val uiState: StateFlow<SettingsUiState> = combine(repo.settings, tailnet.state, tailnet.enabledFlow) { s, t, on ->
    static.copy(settings = s, tailnet = t, tailnetEnabled = on, tailnetAvailable = tailnet.available)
  }.stateIn(
    viewModelScope,
    WHILE_UI_SUBSCRIBED,
    static.copy(
      settings = repo.settings.value,
      tailnet = tailnet.state.value,
      tailnetEnabled = tailnet.enabledFlow.value,
    ),
  )

  fun onEvent(event: SettingsUiEvent) {
    when (event) {
      is SettingsUiEvent.TailnetEnabledChanged -> tailnet.setEnabled(event.on)
      SettingsUiEvent.TailnetLogout -> tailnet.logout()
      else -> viewModelScope.launch { repo.update { it.reduce(event) } }
    }
  }
}
