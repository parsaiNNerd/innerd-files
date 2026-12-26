package io.github.parsainnerd.filemanager

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.security.MessageDigest

/**
 * Thumbnails kept in the app's cache folder, so they survive a restart. Only
 * files inside that one folder are ever written or deleted. Every function
 * reads or writes the disk: call off the UI thread.
 */
object ThumbnailDisk {
    private const val CAP = 100L * 1024 * 1024
    /** Trimming goes a bit below the cap, so it does not run on every write. */
    private const val TRIMMED = 90L * 1024 * 1024

    /** Total size of the folder, or -1 until it has been counted. */
    private var total = -1L

    private fun folder(context: Context) = File(context.cacheDir, "thumbnails")

    private fun files(context: Context): List<File> =
        folder(context).listFiles()?.filter { it.isFile }.orEmpty()

    /** A changed file has another time or size and so another name. */
    private fun entry(context: Context, path: String, pixels: Int): File {
        val source = File(path)
        val key = "$path|${source.lastModified()}|${source.length()}|$pixels"
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        return File(folder(context), hash.joinToString("") { "%02x".format(it) })
    }

    /** Null if not cached. A damaged entry is deleted, to be made again. */
    fun get(context: Context, path: String, pixels: Int): Bitmap? = runCatching {
        val file = entry(context, path, pixels)
        if (!file.isFile) return@runCatching null
        BitmapFactory.decodeFile(file.path) ?: run {
            remove(file)
            null
        }
    }.getOrNull()

    fun put(context: Context, path: String, pixels: Int, bitmap: Bitmap) {
        // A full disk only means the thumbnail is made again next time.
        runCatching {
            val target = entry(context, path, pixels)
            folder(context).mkdirs()
            val temp = File(target.path + ".${Thread.currentThread().id}.tmp")
            try {
                // App icons need transparency; photos are much smaller as JPEG.
                val format =
                    if (bitmap.hasAlpha()) Bitmap.CompressFormat.PNG
                    else Bitmap.CompressFormat.JPEG
                val written = temp.outputStream().use { bitmap.compress(format, 85, it) }
                if (written) added(context, temp, target)
            } finally {
                temp.delete()
            }
        }
    }

    @Synchronized
    private fun added(context: Context, temp: File, target: File) {
        if (total < 0) total = files(context).filter { it != temp }.sumOf { it.length() }
        val replaced = target.length()
        val length = temp.length()
        if (!temp.renameTo(target)) return
        total += length - replaced
        if (total > CAP) trim(context)
    }

    /** Deletes the oldest entries first. */
    private fun trim(context: Context) {
        val oldest = files(context)
            .filter { !it.name.endsWith(".tmp") }
            .map { Triple(it, it.lastModified(), it.length()) }
            .sortedBy { it.second }
        total = oldest.sumOf { it.third }
        for ((file, _, length) in oldest) {
            if (total <= TRIMMED) break
            if (file.delete()) total -= length
        }
    }

    @Synchronized
    private fun remove(file: File) {
        file.delete()
        total = -1
    }

    fun size(context: Context): Long = files(context).sumOf { it.length() }

    @Synchronized
    fun clear(context: Context) {
        files(context).forEach { it.delete() }
        total = -1
    }
}
