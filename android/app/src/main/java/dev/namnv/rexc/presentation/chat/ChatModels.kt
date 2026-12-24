package dev.namnv.rexc.presentation.chat

import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf

/** The item kinds the chat protocol defines. A host may send others; the screen shows those as plain text. */
object ChatKind {
  const val USER = "user"
  const val ASSISTANT = "assistant"
  const val THINKING = "thinking"
  const val TOOL = "tool"
  const val RESULT = "result"
}

/** What the chat host is doing; crosses the FFI as `ChatPhase`. */
enum class ChatPhase {
  /** Nothing runs; the next message starts the agent. */
  IDLE,

  /** A turn is in flight. */
  WORKING,

  /** The host is gone; the timeline is all that is left. */
  EXITED,
}

/**
 * One timeline entry: what the person said, what the agent answered or thought, a tool it
 * ran, or what came back. The fields mirror the FFI's `ChatItem`, so engine items drop in as-is.
 */
@Immutable
data class ChatImage(
  /** The image's media type as the transcript recorded it (`image/png`). */
  val mediaType: String,
  /** The image's bytes, base64-encoded. */
  val data: String,
)

@Immutable
data class ChatItem(
  val id: String,
  val kind: String,
  val text: String = "",
  /** A tool's name, for [ChatKind.TOOL] items. */
  val tool: String? = null,
  /** A tool's arguments as JSON text, for [ChatKind.TOOL] items. */
  val inputJson: String? = null,
  /**
   * The tool call an item belongs to: the call's own id on a [ChatKind.TOOL] item, and the id it
   * answers on a [ChatKind.RESULT] item. Null for items that name no call, and for the history
   * recorded before the engine carried the id.
   */
  val toolUseId: String? = null,
  /** The item reports a failure; [ChatKind.RESULT] items show it in the error color. */
  val isError: Boolean = false,
  /** Pictures the person attached to this message, as the transcript stored them. */
  val images: List<ChatImage> = emptyList(),
  /** A shell command's error stream, for `shellout` items; [text] carries stdout. */
  val stderr: String? = null,
  /** When the host made the item, in unix milliseconds. */
  val atMs: Long = 0L,
)

/**
 * A message this phone just sent, shown at once and taken down when its transcript line lands.
 * The transcript is turn-granular, so without this a send would look like nothing happened until
 * the agent answers; a failed one stays with a retry.
 */
@Immutable
data class ChatEcho(
  val id: String,
  val text: String,
  val images: List<ChatImage> = emptyList(),
  val failed: Boolean = false,
)

/** A tool call the agent waits on; the card above the composer shows it. */
@Immutable
data class ChatAsk(val id: String, val tool: String, val inputJson: String, val description: String? = null)

/**
 * One sub-agent the session spawned (a Task/Agent call). The timeline lists them at its
 * bottom; tapping one opens its own conversation, read-only.
 */
@Immutable
data class ChatAgent(
  /** The id the host files the sub-agent's transcript under. */
  val id: String,
  /** What the sub-agent was told to do. */
  val description: String,
  /** The sub-agent kind (`general-purpose`, `Explore`, …). */
  val agentType: String = "",
  val finished: Boolean = false,
)

/** What [ChatScreen] draws, owned by [ChatViewModel]. */
@Immutable
data class ChatUiModel(
  /** The directory the chat runs in, shown under the title. */
  val cwd: String = "",
  val items: PersistentList<ChatItem> = persistentListOf(),
  val phase: ChatPhase = ChatPhase.IDLE,
  /** The tool waiting for approval, when one does; its card is fixed above the composer. */
  val pendingAsk: ChatAsk? = null,
  val composerText: String = "",
  /** A turn is in flight: the composer's send button becomes an interrupt. */
  val busy: Boolean = false,
  /** What just failed (opening, sending, answering); cleared once the chat answers again. */
  val notice: String? = null,
  /** The reader is being opened on the host: the pane exists, its conversation is not open yet. */
  val opening: Boolean = false,
  /**
   * A fresh agent with no transcript yet: the page waits for the first message, which goes
   * straight into the pane, and follows the conversation once it exists.
   */
  val pending: Boolean = false,
  /** The model the agent's latest turn reported, when it reported one. */
  val model: String? = null,
  /** The reasoning effort the agent reports, when it reports one. */
  val effort: String? = null,
  /** The answer the agent is writing right now, read off the pane's screen best-effort. */
  val livePreview: String? = null,
  /** Messages sent from here whose transcript lines have not landed yet. */
  val echoes: List<ChatEcho> = emptyList(),
  /** The session's sub-agents, oldest first: the strip under the timeline. */
  val agents: List<ChatAgent> = emptyList(),
)
