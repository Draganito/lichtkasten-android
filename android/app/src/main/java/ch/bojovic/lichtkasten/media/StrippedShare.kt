package ch.bojovic.lichtkasten.media

import android.content.Context
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import ch.bojovic.lichtkasten.Logs
import ch.bojovic.lichtkasten.core.CropBox
import ch.bojovic.lichtkasten.core.DecodeException
import ch.bojovic.lichtkasten.core.cropJpegLossless
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * A shareable JPEG copy with the source's pixels and its orientation tag,
 * and nothing else. Built by the same lossless path as a full-frame crop:
 * DCT blocks are copied, every marker except the ICC profile is dropped.
 * The copy is omitted when that path refuses (HEIC, video, RAW, a JPEG
 * past the memory budget, a frame that would move). There is no fallback
 * to the original.
 *
 * Files live in `cacheDir/share` under a random name. They stay after the
 * chooser opens, because the other app has not read them yet; the next
 * share deletes them, and anything older than a day is deleted at startup.
 */
object StrippedShare {

    private const val DIR = "share"
    private const val MAX_AGE_MS = 24L * 60 * 60 * 1000

    fun trimOld(context: Context, now: Long = System.currentTimeMillis()) {
        val files = File(context.cacheDir, DIR).listFiles() ?: return
        for (f in files) {
            if (now - f.lastModified() > MAX_AGE_MS) f.delete()
        }
    }

    /** One URI per file that could be stripped, in the same order. */
    suspend fun prepare(context: Context, items: List<MediaItem>): List<Uri> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val dir = File(app.cacheDir, DIR)
        dir.mkdirs()
        // Previous share's copies. The receiver of this share still needs the new ones.
        dir.listFiles()?.forEach { it.delete() }
        items.mapNotNull { strip(app, dir, it) }
    }

    private suspend fun strip(context: Context, dir: File, item: MediaItem): Uri? {
        if (item.isVideo || !MediaKinds.isJpeg(item.mimeType, item.displayName)) return null
        val header = readHeader(context, item) ?: return null
        val fd = try {
            context.contentResolver.openFileDescriptor(item.uri, "r")?.detachFd()
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        } ?: return null
        // Rust owns `fd` and closes it.
        val cut = try {
            ThumbCache.slots.withPermit {
                cropJpegLossless(fd, CropBox(0u, 0u, header.width.toUInt(), header.height.toUInt()))
            }
        } catch (e: DecodeException) {
            Logs.file { "strip failed for ${item.displayName}: ${e.message}" }
            return null
        } catch (e: OutOfMemoryError) {
            Logs.w("strip: out of memory")
            return null
        }
        if (cut.jpeg.isEmpty() || !isFullFrame(
                cut.rect.left.toLong(),
                cut.rect.top.toLong(),
                cut.rect.width.toLong(),
                cut.rect.height.toLong(),
                header.width,
                header.height,
            )
        ) {
            Logs.file { "strip changed the frame of ${item.displayName}" }
            return null
        }
        val out = File(dir, "${UUID.randomUUID()}.jpg")
        val tmp = File(out.path + ".part")
        try {
            FileOutputStream(tmp).use { it.write(cut.jpeg) }
            if (!tmp.renameTo(out)) {
                tmp.delete()
                return null
            }
        } catch (e: IOException) {
            tmp.delete()
            out.delete()
            return null
        }
        when (val action = orientationAction(header.orientation)) {
            OrientationAction.None -> Unit
            OrientationAction.Refuse -> {
                out.delete()
                return null
            }
            is OrientationAction.Write -> if (!writeOrientation(out, action.tag)) {
                out.delete()
                return null
            }
        }
        return try {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", out)
        } catch (e: IllegalArgumentException) {
            out.delete()
            null
        }
    }

    private fun writeOrientation(file: File, orientation: Int): Boolean {
        return try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).use { pfd ->
                val exif = ExifInterface(pfd.fileDescriptor)
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                exif.saveAttributes()
            }
            true
        } catch (e: IOException) {
            Logs.w("strip: orientation not written")
            false
        }
    }

    /** Stored size and the raw EXIF Orientation value, without decoding pixels. */
    private fun readHeader(context: Context, item: MediaItem): Header? {
        return try {
            val size = context.contentResolver.openFileDescriptor(item.uri, "r")?.use { pfd ->
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, opts)
                if (opts.outWidth <= 0 || opts.outHeight <= 0 || opts.outMimeType != "image/jpeg") null
                else opts.outWidth to opts.outHeight
            } ?: return null
            val orientation = context.contentResolver.openFileDescriptor(item.uri, "r")?.use { pfd ->
                ExifInterface(pfd.fileDescriptor)
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)
            } ?: return null
            Header(size.first, size.second, orientation)
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        }
    }

    private class Header(val width: Int, val height: Int, val orientation: Int)
}

/** True when the lossless result is the whole stored image, origin included. */
internal fun isFullFrame(left: Long, top: Long, width: Long, height: Long, imageW: Int, imageH: Int): Boolean =
    imageW > 0 && imageH > 0 && left == 0L && top == 0L && width == imageW.toLong() && height == imageH.toLong()

/**
 * `None`: upright or untagged, no tag needed. `Write`: a known rotation or
 * mirror, which the stripped file must carry or the receiver shows it wrong.
 * `Refuse`: a value this writer does not know; sending the file would guess.
 */
internal fun orientationAction(orientation: Int): OrientationAction = when (orientation) {
    ExifInterface.ORIENTATION_UNDEFINED, ExifInterface.ORIENTATION_NORMAL -> OrientationAction.None
    ExifInterface.ORIENTATION_FLIP_HORIZONTAL,
    ExifInterface.ORIENTATION_ROTATE_180,
    ExifInterface.ORIENTATION_FLIP_VERTICAL,
    ExifInterface.ORIENTATION_TRANSPOSE,
    ExifInterface.ORIENTATION_ROTATE_90,
    ExifInterface.ORIENTATION_TRANSVERSE,
    ExifInterface.ORIENTATION_ROTATE_270,
    -> OrientationAction.Write(orientation)
    else -> OrientationAction.Refuse
}

internal sealed interface OrientationAction {
    data object None : OrientationAction
    data object Refuse : OrientationAction
    data class Write(val tag: Int) : OrientationAction
}
