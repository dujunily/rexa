package dev.namnv.rexc.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import javax.inject.Inject
import kotlin.math.roundToInt
import timber.log.Timber

/** The longest side of an image sent to a server; agents scale bigger ones down anyway. */
private const val MAX_EDGE = 2048

/** The longest side of the small copy the composer shows while the image is on its way. */
private const val THUMB_EDGE = 160
private const val JPEG_QUALITY = 90

/** Turns a picked or pasted image into the JPEG that goes to the server. */
class ImageEncoder @Inject constructor(@ApplicationContext internal val context: Context) {
  /**
   * [uri] as a JPEG whose long side is at most [MAX_EDGE] px, upright as the photo's EXIF says.
   * Blocking: call it off the main thread. Throws IOException when the image can't be read.
   */
  fun jpeg(uri: Uri): ByteArray {
    val bitmap = decode(uri, MAX_EDGE)
    return try {
      ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }.toByteArray()
    } finally {
      bitmap.recycle()
    }
  }

  /**
   * A small copy for the composer's strip, [THUMB_EDGE] px on its long side; null when the
   * image can't be read. Blocking, like [jpeg].
   */
  fun thumbnail(uri: Uri): Bitmap? = try {
    decode(uri, THUMB_EDGE)
  } catch (e: IOException) {
    Timber.w(e, "reading an image thumbnail")
    null
  } catch (e: SecurityException) {
    Timber.w(e, "reading an image thumbnail")
    null
  }

  /** [uri] decoded so its long side is at most [edge] px; never scaled up. */
  private fun decode(uri: Uri, edge: Int): Bitmap {
    val source = ImageDecoder.createSource(context.contentResolver, uri)
    return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
      val w = info.size.width
      val h = info.size.height
      val scale = edge.toFloat() / maxOf(w, h)
      if (scale < 1f) {
        decoder.setTargetSize((w * scale).roundToInt().coerceAtLeast(1), (h * scale).roundToInt().coerceAtLeast(1))
      }
      // A hardware bitmap can't be compressed.
      decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
  }
}
