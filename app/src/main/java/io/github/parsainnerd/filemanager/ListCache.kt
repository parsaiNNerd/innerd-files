package io.github.parsainnerd.filemanager

import android.content.Context
import io.github.parsainnerd.filemanager.core.FileEntry
import io.github.parsainnerd.filemanager.core.SortKey
import io.github.parsainnerd.filemanager.core.SortOrder
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The last result of each category, so it can be shown while the real list is
 * loading again. It is never the final word: the caller always reloads.
 * Kept in memory and in the app's private cache folder.
 */
object ListCache {
    class Saved(val sort: SortOrder, val entries: List<FileEntry>)

    private const val FORMAT = 1
    private val memory = ConcurrentHashMap<String, Saved>()

    private fun key(name: String, hidden: Boolean) = if (hidden) "$name-hidden" else name

    private fun file(context: Context, key: String) = File(context.cacheDir, "lists/$key")

    /** Without reading the disk. */
    fun recall(name: String, hidden: Boolean): Saved? = memory[key(name, hidden)]

    /** Blocking. A missing or damaged file gives null. */
    @Synchronized
    fun read(context: Context, name: String, hidden: Boolean): Saved? {
        val key = key(name, hidden)
        memory[key]?.let { return it }
        return runCatching {
            DataInputStream(file(context, key).inputStream().buffered()).use { input ->
                check(input.readInt() == FORMAT)
                val sort = SortOrder(
                    SortKey.valueOf(input.readUTF()),
                    input.readBoolean(),
                    input.readBoolean(),
                )
                val entries = List(input.readInt()) {
                    val path = input.readUTF()
                    FileEntry(
                        name = path.substringAfterLast('/'),
                        path = path,
                        isDir = input.readBoolean(),
                        sizeBytes = input.readLong().toULong(),
                        modifiedUnixSeconds = input.readLong(),
                    )
                }
                Saved(sort, entries)
            }
        }.getOrNull()?.also { memory[key] = it }
    }

    /** Blocking. Writes only if something changed. */
    @Synchronized
    fun store(context: Context, name: String, hidden: Boolean, saved: Saved) {
        val key = key(name, hidden)
        val old = memory.put(key, saved)
        if (old != null && old.sort == saved.sort && old.entries == saved.entries) return
        // Losing the disk copy only means a spinner next time.
        runCatching {
            val target = file(context, key)
            target.parentFile?.mkdirs()
            val temp = File(target.path + ".tmp")
            DataOutputStream(temp.outputStream().buffered()).use { out ->
                out.writeInt(FORMAT)
                out.writeUTF(saved.sort.key.name)
                out.writeBoolean(saved.sort.ascending)
                out.writeBoolean(saved.sort.foldersFirst)
                out.writeInt(saved.entries.size)
                saved.entries.forEach {
                    out.writeUTF(it.path)
                    out.writeBoolean(it.isDir)
                    out.writeLong(it.sizeBytes.toLong())
                    out.writeLong(it.modifiedUnixSeconds)
                }
            }
            check(temp.renameTo(target))
        }
    }
}
