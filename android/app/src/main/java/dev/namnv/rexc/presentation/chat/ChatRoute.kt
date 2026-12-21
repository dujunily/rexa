package dev.namnv.rexc.presentation.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.namnv.rexc.navigation.Chat

/** Stateful host for one chat; the view model drives the engine through [ChatController]. */
@Composable
fun ChatRoute(key: Chat, onBack: () -> Unit, modifier: Modifier = Modifier) {
  val viewModel: ChatViewModel =
    hiltViewModel<ChatViewModel, ChatViewModel.Factory>(key = key.toString()) { it.create(key) }
  val model by viewModel.uiModel.collectAsStateWithLifecycle()
  val attachments by viewModel.images.collectAsStateWithLifecycle()
  val pick = rememberImagePicker { viewModel.onImages(ImageAction.Add(it)) }
  val paste = rememberPastedImage { viewModel.onImages(ImageAction.Add(listOf(it))) }
  ChatScreen(
    model = model,
    images = ComposerImages(
      items = attachments,
      onPick = pick,
      onPaste = paste,
      onRemove = { viewModel.onImages(ImageAction.Remove(it)) },
      onRetry = { viewModel.onImages(ImageAction.Retry(it)) },
    ),
    onSend = viewModel::send,
    onComposerChange = viewModel::setComposer,
    onAllow = viewModel::allow,
    onDeny = viewModel::deny,
    onDismissAsk = viewModel::dismissAsk,
    onInterrupt = viewModel::interrupt,
    onBack = onBack,
    modifier = modifier,
  )
}
