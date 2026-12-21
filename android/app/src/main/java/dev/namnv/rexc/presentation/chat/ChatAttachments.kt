package dev.namnv.rexc.presentation.chat

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.namnv.rexc.core.dispatcher.AppCoroutineDispatchers
import dev.namnv.rexc.core.ui.theme.Colors
import dev.namnv.rexc.core.ui.theme.Radius
import dev.namnv.rexc.core.ui.theme.Space
import dev.namnv.rexc.data.EngineRepository
import dev.namnv.rexc.data.ImageEncoder
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.rexc_ffi.RexcException

/** Where a picked image is on its way to the host. */
enum class AttachmentState { ENCODING, UPLOADING, READY, FAILED }

/** One image picked for the next message, with the small copy the strip shows while it travels. */
@Immutable
data class Attachment(
  val id: String,
  val name: String,
  val uri: Uri,
  val preview: Bitmap? = null,
  val state: AttachmentState = AttachmentState.ENCODING,
  /** Where it landed on the host, once it got there. */
  val path: String? = null,
  val error: String? = null,
)

/** What a picture strip asks for: a pick, a removal, or a retry of one that failed to send. */
sealed interface ImageAction {
  data class Add(val uris: List<Uri>) : ImageAction

  data class Remove(val id: String) : ImageAction

  data class Retry(val id: String) : ImageAction
}

/** The images waiting to go with the next message, and the three things the composer does with them. */
@Immutable
data class ComposerImages(
  val items: ImmutableList<Attachment> = persistentListOf(),
  val onPick: () -> Unit = {},
  /** An image on the clipboard, for a long press on the image button. */
  val onPaste: () -> Unit = {},
  val onRemove: (String) -> Unit = {},
  val onRetry: (String) -> Unit = {},
)

/**
 * The images picked for one message. Each is scaled on the phone, sent to the host before the
 * message goes, and its path is appended to the message so the agent can read the file. Nothing
 * is sent silently: while an image is still travelling the message waits, and one that failed
 * has to be retried or dropped first.
 */
@Stable
class ChatAttachments(
  private val scope: CoroutineScope,
  private val repo: EngineRepository,
  private val dispatchers: AppCoroutineDispatchers,
  private val encoder: ImageEncoder,
  private val hostId: String,
  private val sessionId: String,
) {
  private val _items = MutableStateFlow<ImmutableList<Attachment>>(persistentListOf())
  val items: StateFlow<ImmutableList<Attachment>> = _items.asStateFlow()
  private var picked = 0

  /** Adds as many of [uris] as the strip has room for and starts them on their way. */
  fun add(uris: List<Uri>) {
    val room = MAX_IMAGES - _items.value.size
    if (room <= 0) return
    val fresh = uris.take(room).map { uri ->
      picked++
      Attachment(id = "image-$picked", name = "image-$picked.jpg", uri = uri)
    }
    _items.update { (it + fresh).toImmutableList() }
    fresh.forEach(::load)
  }

  /** Applies one of the strip's gestures, so a screen needs one entry point rather than three. */
  fun apply(action: ImageAction) = when (action) {
    is ImageAction.Add -> add(action.uris)
    is ImageAction.Remove -> remove(action.id)
    is ImageAction.Retry -> retry(action.id)
  }

  fun remove(id: String) = _items.update { list -> list.filterNot { it.id == id }.toImmutableList() }

  /** Tries a failed image again, from the copy still on the phone. */
  fun retry(id: String) {
    val item = _items.value.firstOrNull { it.id == id && it.state == AttachmentState.FAILED } ?: return
    update(id) { it.copy(state = AttachmentState.ENCODING, error = null) }
    load(item)
  }

  /** Why the message cannot go yet, or null when every picked image is on the host. */
  fun blocker(): String? {
    val items = _items.value
    return when {
      items.any { it.state == AttachmentState.ENCODING || it.state == AttachmentState.UPLOADING } ->
        "Still sending the images…"
      else -> items.firstOrNull { it.state == AttachmentState.FAILED }
        ?.let { "Image not sent: ${it.error.orEmpty().ifBlank { "unknown error" }}" }
    }
  }

  /**
   * The message as it goes out: what was typed, then the path of every image that reached the
   * host, one per line. A bare absolute path is what the agent's file tools read best, and the
   * prefix keeps it clear these are attachments rather than words.
   */
  fun withImages(text: String): String {
    val paths = _items.value.filter { it.state == AttachmentState.READY }.mapNotNull { it.path }
    return (listOf(text.trim()) + paths.map { "$ATTACHMENT_PREFIX$it" })
      .filter { it.isNotEmpty() }
      .joinToString("\n")
  }

  fun clear() {
    _items.value = persistentListOf()
  }

  /** Reads, scales and sends one image; its state moves as each step finishes. */
  private fun load(item: Attachment) {
    scope.launch {
      // A retry of something that already landed only has to say so again: never send it twice.
      if (item.path != null) {
        update(item.id) { it.copy(state = AttachmentState.READY, error = null) }
        return@launch
      }
      val preview = try {
        withContext(dispatchers.io) { encoder.thumbnail(item.uri) }
      } catch (e: IOException) {
        repo.log("thumbnail ${item.name}", e)
        null
      } catch (e: SecurityException) {
        repo.log("thumbnail ${item.name}", e)
        null
      }
      update(item.id) { it.copy(preview = preview ?: it.preview) }
      val jpeg = try {
        withContext(dispatchers.io) { encoder.jpeg(item.uri) }
      } catch (e: IOException) {
        repo.log("read ${item.name}", e)
        null
      } catch (e: SecurityException) {
        repo.log("read ${item.name}", e)
        null
      }
      if (jpeg == null) {
        fail(item.id, "Couldn't read that image")
        return@launch
      }
      update(item.id) { it.copy(state = AttachmentState.UPLOADING) }
      try {
        val path = repo.call { uploadFileToSession(hostId, sessionId, item.name, jpeg) }
        // Keep a local copy keyed by the host path, so the timeline can show the picture it
        // just sent instead of the path that went into the message.
        ChatImageCache.put(encoder.context, path, jpeg)
        update(item.id) { it.copy(state = AttachmentState.READY, path = path, error = null) }
      } catch (e: RexcException) {
        fail(item.id, e.message ?: "Couldn't send the image")
      }
    }
  }

  private fun fail(id: String, message: String) = update(id) {
    it.copy(state = AttachmentState.FAILED, error = message)
  }

  private fun update(id: String, block: (Attachment) -> Attachment) = _items.update { list ->
    list.map { if (it.id == id) block(it) else it }.toImmutableList()
  }
}

/** The image on the clipboard, when the clip holds one; it takes the same path as a picked photo. */
@Composable
internal fun rememberPastedImage(onPasted: (Uri) -> Unit): () -> Unit {
  val context = LocalContext.current
  return {
    val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
    val item = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
    val uri = item?.uri?.takeIf { clip.description.hasMimeType("image/*") }
    if (uri != null) onPasted(uri)
  }
}

/** A picker for up to [MAX_IMAGES] images: the photo picker, so no storage permission is needed. */
@Composable
internal fun rememberImagePicker(onPicked: (List<Uri>) -> Unit): () -> Unit {
  val launcher = rememberLauncherForActivityResult(
    ActivityResultContracts.PickMultipleVisualMedia(MAX_IMAGES),
  ) { uris -> onPicked(uris) }
  return { launcher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
}

/**
 * The picked images above the field: a thumbnail each, a spinner while it travels, the failure
 * word with a tap to try again, and a corner button to drop it.
 */
@Composable
internal fun AttachmentStrip(images: ComposerImages, modifier: Modifier = Modifier) {
  Row(
    modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
    horizontalArrangement = Arrangement.spacedBy(Space.s),
  ) {
    images.items.forEach { item ->
      AttachmentTile(item, onRemove = { images.onRemove(item.id) }, onRetry = { images.onRetry(item.id) })
    }
  }
}

@Composable
private fun AttachmentTile(item: Attachment, onRemove: () -> Unit, onRetry: () -> Unit) {
  Box(
    Modifier.size(TILE_SIZE).clip(RoundedCornerShape(Radius.chip)).background(Colors.key)
      .clickable(enabled = item.state == AttachmentState.FAILED, onClick = onRetry),
  ) {
    item.preview?.let {
      Image(
        it.asImageBitmap(),
        contentDescription = item.name,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
      )
    }
    when (item.state) {
      AttachmentState.ENCODING, AttachmentState.UPLOADING -> CircularProgressIndicator(
        Modifier.align(Alignment.Center).size(PROGRESS_SIZE),
        strokeWidth = 2.dp,
        color = Colors.accent,
      )
      AttachmentState.FAILED -> Text(
        item.error ?: "Failed",
        modifier = Modifier.align(Alignment.Center).padding(Space.xs),
        color = Colors.danger,
        fontSize = 9.sp,
        lineHeight = 11.sp,
        textAlign = TextAlign.Center,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      AttachmentState.READY -> Unit
    }
    Box(
      Modifier.align(Alignment.TopEnd).padding(TILE_EDGE).size(CLOSE_SIZE).clip(CircleShape)
        .background(Colors.scrim).clickable(onClick = onRemove),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        Icons.Default.Close,
        contentDescription = "Remove image",
        tint = Colors.onAccent,
        modifier = Modifier.size(CLOSE_ICON),
      )
    }
  }
}

/** The most images one message can carry. */
internal const val MAX_IMAGES = 9

/**
 * The pictures this phone sent, kept in the app's cache under their path on the host. The
 * transcript only carries the path the message typed, so without this copy the bubble could
 * only show that path back. Files are named by a hash of the host path, and a cache eviction
 * just falls back to the path text.
 */
internal object ChatImageCache {
  fun put(context: Context, hostPath: String, jpeg: ByteArray) {
    runCatching {
      val file = file(context, hostPath)
      file.parentFile?.mkdirs()
      file.writeBytes(jpeg)
    }
  }

  fun file(context: Context, hostPath: String): File = File(File(context.cacheDir, DIR), sha256(hostPath) + EXTENSION)

  private fun sha256(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
    .joinToString("") { "%02x".format(it) }

  private const val DIR = "chat-images"
  private const val EXTENSION = ".img"
}

/** How an attached image is written into the message; the path follows it on the same line. */
internal const val ATTACHMENT_PREFIX = "附件："
private val TILE_SIZE = 56.dp
private val TILE_EDGE = 2.dp
private val CLOSE_SIZE = 16.dp
private val CLOSE_ICON = 11.dp
private val PROGRESS_SIZE = 18.dp
