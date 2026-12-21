package dev.namnv.rexc.presentation.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.namnv.rexc.core.dispatcher.AppCoroutineDispatchers
import dev.namnv.rexc.core.dispatcher.WHILE_UI_SUBSCRIBED
import dev.namnv.rexc.data.EngineRepository
import dev.namnv.rexc.data.ImageEncoder
import dev.namnv.rexc.navigation.Chat
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * One chat's timeline, approval and composer, over [ChatController]: the engine owns the
 * conversation, this screen owns the draft, the picked images and the actions.
 */
@HiltViewModel(assistedFactory = ChatViewModel.Factory::class)
class ChatViewModel @AssistedInject constructor(
  @Assisted private val key: Chat,
  repo: EngineRepository,
  dispatchers: AppCoroutineDispatchers,
  encoder: ImageEncoder,
) : ViewModel() {
  @AssistedFactory
  interface Factory {
    fun create(key: Chat): ChatViewModel
  }

  private val controller = ChatController(repo, key)
  private val attachments = ChatAttachments(viewModelScope, repo, dispatchers, encoder, key.hostId, key.sessionId)

  /** The draft is the screen's alone; it survives recreation, the engine never sees it. */
  private val draft = MutableStateFlow("")

  /** Why the last send did not go out; it sits over the engine's own notice until the next try. */
  private val notice = MutableStateFlow<String?>(null)

  /** The images picked for the next message. */
  val images: StateFlow<ImmutableList<Attachment>> = attachments.items

  val uiModel: StateFlow<ChatUiModel> =
    combine(controller.model, draft, notice) { model, text, said ->
      model.copy(composerText = text, notice = said ?: model.notice)
    }.stateIn(viewModelScope, WHILE_UI_SUBSCRIBED, ChatUiModel(cwd = key.cwd))

  init {
    // The chat stays open while the screen is: opening is a server round trip, so it lives as
    // long as the view model, not as long as the UI happens to be subscribed.
    viewModelScope.launch { controller.run() }
  }

  /** Sends the draft with the images that reached the host; the host echoes it into the timeline. */
  fun send(text: String) {
    attachments.blocker()?.let {
      notice.value = it
      return
    }
    val body = attachments.withImages(text)
    if (body.isEmpty() || uiModel.value.busy) return
    draft.value = ""
    notice.value = null
    viewModelScope.launch {
      if (controller.say(body)) {
        attachments.clear()
      } else if (draft.value.isEmpty()) {
        // A refused message goes back in the field; its images stay picked.
        draft.value = text.trim()
      }
    }
  }

  /** Edits the draft; the composer reports every keystroke here so the text survives recreation. */
  fun setComposer(text: String) {
    draft.value = text
  }

  /** The composer's picture strip: a pick, a removal, or a retry. */
  fun onImages(action: ImageAction) = attachments.apply(action)

  /** Approves the waiting tool. */
  fun allow() = answer(allow = true)

  /** Refuses the waiting tool. */
  fun deny() = answer(allow = false)

  private fun answer(allow: Boolean) {
    viewModelScope.launch { controller.answer(allow) }
  }

  /**
   * Hides the approval card without answering. The host still waits, so its next state carries
   * the ask again, which is what brings the card back.
   */
  fun dismissAsk() = controller.dismissAsk()

  /** Stops the running turn. */
  fun interrupt() {
    viewModelScope.launch { controller.interrupt() }
  }
}
