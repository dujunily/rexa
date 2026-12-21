package dev.namnv.rexc.presentation.chat

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.namnv.rexc.core.dispatcher.AppCoroutineDispatchers
import dev.namnv.rexc.navigation.PaneChat
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The timeline a pane's conversation had the last time it was read, so opening it again shows
 * the conversation at once instead of an empty page while the reader replays the transcript
 * over the network. The engine's replay then upserts on top by item id, so a page that changed
 * on the desktop is corrected, not duplicated.
 */
@Serializable
internal data class CachedChat(
  val version: Int = ChatCacheCodec.VERSION,
  val items: List<CachedItem> = emptyList(),
  val phase: String = ChatPhase.IDLE.name,
  val cwd: String = "",
  val model: String? = null,
  val effort: String? = null,
)

@Serializable
internal data class CachedItem(
  val id: String,
  val kind: String,
  val text: String = "",
  val tool: String? = null,
  val inputJson: String? = null,
  val toolUseId: String? = null,
  val isError: Boolean = false,
  val images: List<CachedImage> = emptyList(),
  val stderr: String? = null,
  val atMs: Long = 0L,
)

@Serializable
internal data class CachedImage(val mediaType: String, val data: String)

/** What a cache file holds, as the screen reads it back. */
data class RestoredChat(
  val items: List<ChatItem>,
  val phase: ChatPhase,
  val cwd: String,
  val model: String?,
  val effort: String?,
)

/**
 * The cache's format, apart from the file system so it is plain JVM code: what to keep (the
 * newest messages; pictures within a byte budget, newest first) and how it is encoded.
 */
internal object ChatCacheCodec {
  /** Bumped when the shape changes; a file of another version is ignored. */
  const val VERSION: Int = 1

  /** As many messages as a reader ever replays at once, newest kept. */
  const val MAX_ITEMS: Int = 2000

  /** Pictures beyond this many base64 bytes, counted newest first, lose their data. */
  const val MAX_PICTURE_BYTES: Int = 3_000_000

  /** While a first page is still coming, this note stands in for the timeline; never cached. */
  private const val LOADING_ID = "rexc-replay-loading:0"

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  fun snapshot(model: ChatUiModel): CachedChat {
    val kept = model.items.filter { it.id != LOADING_ID }.takeLast(MAX_ITEMS)
    var pictureBudget = MAX_PICTURE_BYTES
    // Newest first: the pictures near the bottom of the conversation are the ones a person
    // sees on opening; older ones keep their place with no data.
    val items = kept.asReversed().map { item ->
      val images = item.images.map { image ->
        if (image.data.length <= pictureBudget) {
          pictureBudget -= image.data.length
          CachedImage(image.mediaType, image.data)
        } else {
          CachedImage(image.mediaType, "")
        }
      }
      CachedItem(
        id = item.id,
        kind = item.kind,
        text = item.text,
        tool = item.tool,
        inputJson = item.inputJson,
        toolUseId = item.toolUseId,
        isError = item.isError,
        images = images,
        stderr = item.stderr,
        atMs = item.atMs,
      )
    }.asReversed()
    return CachedChat(
      items = items,
      phase = model.phase.name,
      cwd = model.cwd,
      model = model.model,
      effort = model.effort,
    )
  }

  fun encode(model: ChatUiModel): String = json.encodeToString(CachedChat.serializer(), snapshot(model))

  /** The file's contents as the screen reads them; null when the file is not this format. */
  fun decode(text: String): RestoredChat? {
    val cached = runCatching { json.decodeFromString(CachedChat.serializer(), text) }.getOrNull()
    return cached?.takeIf { it.version == VERSION }?.let { chat ->
      RestoredChat(
        items = chat.items.map { it.toUi() },
        phase = ChatPhase.entries.firstOrNull { it.name == chat.phase } ?: ChatPhase.IDLE,
        cwd = chat.cwd,
        model = chat.model,
        effort = chat.effort,
      )
    }
  }
}

private fun CachedItem.toUi() = ChatItem(
  id = id,
  kind = kind,
  text = text,
  tool = tool,
  inputJson = inputJson,
  toolUseId = toolUseId,
  isError = isError,
  images = images.map { ChatImage(it.mediaType, it.data) },
  stderr = stderr,
  atMs = atMs,
)

/** Keeps each pane conversation's last timeline on the phone, keyed by pane. */
@Singleton
class ChatCache @Inject constructor(
  @ApplicationContext private val context: Context,
  private val dispatchers: AppCoroutineDispatchers,
) {
  /** Saves run here: the screen that asked may be gone before the write lands. */
  private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)

  /** The timeline the pane had last time, or null when there is none (or it is stale). */
  suspend fun load(key: PaneChat): RestoredChat? {
    val file = fileOf(key)
    return try {
      if (!file.exists()) return null
      ChatCacheCodec.decode(file.readText())
    } catch (_: Exception) {
      null
    }
  }

  /** Writes the model for the next open. Cheap when nothing changed: same size, same last id. */
  fun save(key: PaneChat, model: ChatUiModel) {
    if (model.items.isEmpty()) return
    val file = fileOf(key)
    val marker = "${model.items.size}:${model.items.lastOrNull()?.id}:${model.items.lastOrNull()?.text?.length}"
    scope.launch {
      try {
        if (file.exists() && readMarker(file) == marker) return@launch
        val text = ChatCacheCodec.encode(model)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
          tmp.delete()
        }
        File(file.parentFile, file.name + ".marker").writeText(marker)
      } catch (_: Exception) {
        // A cache that cannot be written only costs the next open its head start.
      }
    }
  }

  private fun readMarker(file: File): String? = try {
    File(file.parentFile, file.name + ".marker").readText()
  } catch (_: Exception) {
    null
  }

  private fun fileOf(key: PaneChat): File {
    val digest = MessageDigest.getInstance("SHA-256")
      .digest("${key.hostId}\u0000${key.sessionId}\u0000${key.blockId}".toByteArray())
    val name = digest.joinToString("") { "%02x".format(it) }
    return File(File(context.filesDir, "pane-chats"), "$name.json")
  }
}
