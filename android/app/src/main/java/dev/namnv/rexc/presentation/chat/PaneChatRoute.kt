package dev.namnv.rexc.presentation.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.namnv.rexc.navigation.PaneChat

/** Stateful host for one desktop pane's conversation; the view model drives the engine. */
@Suppress("LongMethod") // one call per collectAsState and per screen parameter, in order
@Composable
fun PaneChatRoute(
  key: PaneChat,
  onBack: () -> Unit,
  onSwitchPane: (PaneChat) -> Unit = {},
  onOpenAgent: (PaneChat) -> Unit = {},
  onOpenTerminal: () -> Unit = {},
  modifier: Modifier = Modifier,
) {
  val viewModel: PaneChatViewModel =
    hiltViewModel<PaneChatViewModel, PaneChatViewModel.Factory>(key = key.toString()) { it.create(key) }
  val model by viewModel.uiModel.collectAsStateWithLifecycle()
  val status by viewModel.status.collectAsStateWithLifecycle()
  val working by viewModel.working.collectAsStateWithLifecycle()
  val older by viewModel.older.collectAsStateWithLifecycle()
  val siblings by viewModel.siblings.collectAsStateWithLifecycle()
  val agents by viewModel.agents.collectAsStateWithLifecycle()
  val attachments by viewModel.images.collectAsStateWithLifecycle()
  val prompt by viewModel.prompt.collectAsStateWithLifecycle()
  val pending by viewModel.pending.collectAsStateWithLifecycle()
  val promptImages by viewModel.promptImages.collectAsStateWithLifecycle()
  val pick = rememberImagePicker { viewModel.onImages(ImageAction.Add(it)) }
  val paste = rememberPastedImage { viewModel.onImages(ImageAction.Add(listOf(it))) }
  val promptPick = rememberImagePicker { viewModel.onPromptImages(ImageAction.Add(it)) }
  val promptPaste = rememberPastedImage { viewModel.onPromptImages(ImageAction.Add(listOf(it))) }
  // The prompt is parsed off the pane's screen, so it is polled while this page is on screen;
  // leaving the page cancels the loop.
  LaunchedEffect(viewModel) { viewModel.pollPrompt() }
  PaneChatScreen(
    model = model,
    title = if (key.agentId.isNotBlank()) {
      key.agentTitle.ifBlank {
        "Sub-agent"
      }
    } else {
      key.blockLabel.ifBlank { key.blockId.takeLast(BLOCK_TAIL) }
    },
    session = key.sessionLabel,
    readOnly = key.agentId.isNotBlank(),
    subagents = model.agents,
    onOpenSubagent = { agent -> onOpenAgent(key.copy(agentId = agent.id, agentTitle = agent.description)) },
    status = status,
    working = working,
    older = older,
    onLoadOlder = viewModel::loadOlder,
    tab = TabSwitch(siblings, key.blockId) { pane -> onSwitchPane(key.switchedTo(pane)) },
    agents = agents,
    onOpenAgent = { agent -> onOpenAgent(agent.toKey()) },
    images = ComposerImages(
      items = attachments,
      onPick = pick,
      onPaste = paste,
      onRemove = { viewModel.onImages(ImageAction.Remove(it)) },
      onRetry = { viewModel.onImages(ImageAction.Retry(it)) },
    ),
    prompt = PanePromptHost(
      view = prompt,
      images = ComposerImages(
        items = promptImages,
        onPick = promptPick,
        onPaste = promptPaste,
        onRemove = { viewModel.onPromptImages(ImageAction.Remove(it)) },
        onRetry = { viewModel.onPromptImages(ImageAction.Retry(it)) },
      ),
      error = model.notice,
      pending = pending,
      onPick = viewModel::answer,
      onSwitch = viewModel::switchQuestion,
      onAnswerText = viewModel::answerText,
      onSubmit = viewModel::submit,
    ),
    onSend = viewModel::send,
    onComposerChange = viewModel::setComposer,
    onRetry = viewModel::retry,
    onInterrupt = viewModel::interrupt,
    onKeys = viewModel::sendKeys,
    onReload = viewModel::reload,
    onOpenTerminal = onOpenTerminal,
    onBack = onBack,
    modifier = modifier,
  )
}

/** The same host and session, following another pane of the tab. */
private fun PaneChat.switchedTo(pane: PaneSibling): PaneChat = copy(
  blockId = pane.blockId,
  blockLabel = pane.blockLabel,
  windowLabel = pane.windowLabel,
  sessionLabel = pane.sessionLabel,
  windowId = pane.windowId,
)

/** How much of a block id still names the pane when the host gave it no label. */
private const val BLOCK_TAIL = 6
