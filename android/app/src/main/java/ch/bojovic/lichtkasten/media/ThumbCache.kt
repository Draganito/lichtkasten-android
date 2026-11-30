package ch.bojovic.lichtkasten.media

import android.content.Context
import android.graphics.Bitmap
import ch.bojovic.lichtkasten.Logs
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlin.math.roundToInt
import kotlinx.coroutines.sync.Semaphore

/**
 * The only thumbnails this app keeps: JPEG renditions under
 * `cacheDir/thumbs`, named `<sha1(item)>-<edge>.jpg`. Nothing is asked of
 * MediaStore's thumbnail cache, so uninstalling the app removes every
 * preview it generated. The system may also wipe the directory at any
 * time; every file can be decoded again.
 *
 * Membership is the last successful library listing. A failed listing does
 * not change it. A decode that finishes after a picture left that listing
 * does not write the file back.
 */
object ThumbCache {
    /** Long edge of the one rendition the grid stores per file. */
    const val SOURCE_EDGE = 1024

    private const val DIR = "thumbs"

    /** 0.1.0 kept 512 px files under this name; removed on first start. */
    private const val LEGACY_DIR = "rust-thumbs"
    private const val MAX_BYTES = 200L * 1024 * 1024

    /** Decodes are CPU and memory heavy; three at a time, shared by every fetcher. */
    val slots = Semaphore(Runtime.getRuntime().availableProcessors().coerceIn(1, 3))

    private val membership = ThumbMembership()

    fun dir(context: Context): File = File(context.cacheDir, DIR)

    fun fileFor(context: Context, item: MediaItem, maxEdge: Int): File =
        File(dir(context), "${prefix(item)}-$maxEdge.jpg")

    /** Stable per row, so eviction can find every rendition of one picture. */
    fun prefix(item: MediaItem): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(item.cacheKey.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** A new library load. An older load must not apply its listing afterwards. */
    fun beginLoad(): Int = membership.begin()

    fun generation(): Int = membership.generation()

    /**
     * Keep renditions of [items] and delete every other file in the thumb
     * directory. Returns how many files went. Does nothing when [generation]
     * is no longer the current load, or when [still] is false (access was
     * revoked while the listing was in flight).
     */
    fun retain(context: Context, items: List<MediaItem>, generation: Int, still: () -> Boolean): Int {
        val keep = items.mapTo(HashSet()) { prefix(it) }
        return membership.retain(generation, keep, dir(context), still)
    }

    /** Access was refused. Drop every rendition; later stores are refused too. */
    fun wipe(context: Context): Int = membership.wipe(dir(context))

    /** True when [target] now holds the JPEG. A refusal means the picture left the library. */
    fun store(target: File, bitmap: Bitmap): StoreResult {
        val prefix = target.name.substringBefore('-')
        val tmp = File(target.path + ".part")
        val written = try {
            target.parentFile?.mkdirs()
            FileOutputStream(tmp).use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out) }
        } catch (e: Exception) {
            Logs.w("cache write skipped", e)
            tmp.delete()
            return StoreResult.Failed
        }
        if (!written) {
            tmp.delete()
            return StoreResult.Failed
        }
        return membership.commit(prefix, tmp, target)
    }

    /** Remove every cached rendition of [items]; called after a successful delete. */
    fun evict(context: Context, items: List<MediaItem>) {
        if (items.isEmpty()) return
        membership.block(items.mapTo(HashSet()) { prefix(it) }, dir(context))
    }

    /** Oldest first until the directory is under [MAX_BYTES]. */
    fun trim(context: Context) {
        membership.guard {
            File(context.cacheDir, LEGACY_DIR).deleteRecursively()
            val files = dir(context).listFiles() ?: return@guard
            var total = files.sumOf { it.length() }
            if (total <= MAX_BYTES) return@guard
            for (f in files.sortedBy { it.lastModified() }) {
                if (total <= MAX_BYTES) break
                val len = f.length()
                if (f.delete()) total -= len
            }
        }
    }
}

enum class StoreResult { Stored, Rejected, Failed }

/**
 * Which thumb files belong to the library the app is still allowed to show.
 * [allow] null means no listing has been applied yet, so a decode may write.
 * After a wipe it is empty, so nothing may write.
 */
internal class ThumbMembership {
    private val lock = Any()
    private var generation = 0
    private var allow: Set<String>? = null
    private val blocked = HashSet<String>()

    fun begin(): Int = synchronized(lock) { ++generation }

    fun generation(): Int = synchronized(lock) { generation }

    fun allows(prefix: String): Boolean = synchronized(lock) { allowsLocked(prefix) }

    fun retain(generation: Int, keep: Set<String>, dir: File, still: () -> Boolean): Int = synchronized(lock) {
        if (generation != this.generation || !still()) return 0
        allow = keep
        blocked.clear()
        sweepThumbDir(dir, keep)
    }

    fun wipe(dir: File): Int = synchronized(lock) {
        generation++
        allow = emptySet()
        blocked.clear()
        sweepThumbDir(dir, emptySet())
    }

    fun block(prefixes: Set<String>, dir: File): Int = synchronized(lock) {
        blocked.addAll(prefixes)
        allow = allow?.let { it - prefixes }
        var removed = 0
        dir.listFiles()?.forEach { f ->
            if (f.name.substringBefore('-') in prefixes && f.delete()) removed++
        }
        removed
    }

    fun commit(prefix: String, tmp: File, target: File): StoreResult = synchronized(lock) {
        if (!allowsLocked(prefix)) {
            tmp.delete()
            return StoreResult.Rejected
        }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            StoreResult.Failed
        } else {
            StoreResult.Stored
        }
    }

    fun guard(block: () -> Unit) = synchronized(lock) { block() }

    private fun allowsLocked(prefix: String): Boolean =
        prefix !in blocked && (allow == null || prefix in allow!!)
}

/** A finished rendition of a picture we still show: `<prefix>-<edge>.jpg`. */
internal fun isKeptThumb(name: String, keep: Set<String>): Boolean {
    val dash = name.indexOf('-')
    if (dash <= 0) return false
    val prefix = name.substring(0, dash)
    val rest = name.substring(dash + 1)
    if (prefix !in keep || !rest.endsWith(".jpg")) return false
    val edge = rest.removeSuffix(".jpg")
    return edge.isNotEmpty() && edge.all { it.isDigit() }
}

/** Delete every file in [dir] that is not a kept rendition. Returns how many went. */
internal fun sweepThumbDir(dir: File, keep: Set<String>): Int {
    var removed = 0
    dir.listFiles()?.forEach { f ->
        if (!isKeptThumb(f.name, keep) && f.delete()) removed++
    }
    return removed
}

/** Size that brings the long edge down to [edge] without enlarging. */
internal fun fittedSize(width: Int, height: Int, edge: Int): Pair<Int, Int> {
    if (width <= 0 || height <= 0) return 1 to 1
    val long = maxOf(width, height)
    if (edge <= 0 || long <= edge) return width to height
    val scale = edge.toFloat() / long
    return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
}
