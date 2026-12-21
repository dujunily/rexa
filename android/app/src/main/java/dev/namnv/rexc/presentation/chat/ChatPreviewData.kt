package dev.namnv.rexc.presentation.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import dev.namnv.rexc.core.ui.theme.RexcTheme
import dev.namnv.rexc.data.Settings
import kotlinx.collections.immutable.persistentListOf

/**
 * A timeline with every shape in it — what you asked, the agent's thinking, its answer, a tool,
 * that tool's output, a failed one, and a tool waiting for approval — for the [ChatPreview]
 * below and for screenshots.
 */
val previewChat = ChatUiModel(
  cwd = "/Users/you/project",
  items = persistentListOf(
    ChatItem(
      id = "u1",
      kind = ChatKind.USER,
      text = "Rename the port setting to listenPort and update its callers.",
      atMs = 1_766_000_000_000,
    ),
    ChatItem(
      id = "k1",
      kind = ChatKind.THINKING,
      text = "Two files read the old key: src/config.ts and src/server.ts. Renaming means touching both.",
      atMs = 1_766_000_004_000,
    ),
    ChatItem(
      id = "a1",
      kind = ChatKind.ASSISTANT,
      text = "I'll rename the key in both files, then run the tests.",
      atMs = 1_766_000_008_000,
    ),
    ChatItem(
      id = "t1",
      kind = ChatKind.TOOL,
      tool = "Grep",
      inputJson = """{"pattern": "port", "path": "src"}""",
      atMs = 1_766_000_012_000,
    ),
    ChatItem(
      id = "r1",
      kind = ChatKind.RESULT,
      text = "src/config.ts:12  port: 8080\nsrc/server.ts:41  port: config.port",
      atMs = 1_766_000_016_000,
    ),
    ChatItem(
      id = "r2",
      kind = ChatKind.RESULT,
      text = "npm test — 2 failed, 38 passed",
      isError = true,
      atMs = 1_766_000_020_000,
    ),
  ),
  phase = ChatPhase.WORKING,
  pendingAsk = ChatAsk(
    id = "ask1",
    tool = "Edit",
    inputJson = """{"file_path": "/Users/you/project/src/config.ts", "new_string": "listenPort"}""",
    description = "Change the config key to listenPort",
  ),
  busy = true,
)

/**
 * A pane asking the first of two questions, with a free-text row: the shape the dialog takes
 * when the program asks more than one thing, for the prompt dialog's preview.
 */
val previewPanePrompt = PanePromptView(
  kind = "Question",
  header = "Timezone",
  index = 2,
  total = 2,
  title = "Which timezone are you in?",
  options = listOf(
    PanePromptOptionView(id = "1", label = "Asia/Shanghai", isDanger = false),
    PanePromptOptionView(id = "2", label = "UTC", isDanger = false),
    PanePromptOptionView(id = "3", label = "Type something else", isDanger = false, isCustom = true),
  ),
  hint = "↑/↓ to navigate · ←/→ to switch · enter to select · esc to cancel",
  allowsCustom = true,
  headers = listOf("Editor", "Timezone"),
  answered = listOf(true, false),
)

/** The review step a multi-part dialog stops on, with the answers it repeats back. */
val previewPaneReview = PanePromptView(
  kind = "Question",
  title = "Editor: Vim · Timezone: Suzhou",
  options = listOf(
    PanePromptOptionView(id = "1", label = "Submit answers", isDanger = false),
    PanePromptOptionView(id = "2", label = "Cancel", isDanger = true),
  ),
  hint = "enter to submit · esc to cancel",
  total = 2,
  isSubmit = true,
)

/** The chat screen over [previewChat], with the approval card and the composer in place. */
@Preview(name = "Chat", showBackground = true, widthDp = 400, heightDp = 820)
@Composable
internal fun ChatPreview() {
  RexcTheme(Settings()) {
    ChatScreen(
      model = previewChat,
      onSend = {},
      onComposerChange = {},
      onAllow = {},
      onDeny = {},
      onDismissAsk = {},
      onInterrupt = {},
      onBack = {},
    )
  }
}
