package io.github.parsainnerd.filemanager

import io.github.parsainnerd.filemanager.core.FileEntry

enum class MediaKind {
    IMAGE,
    VIDEO,
    AUDIO,
}

enum class RepeatMode {
    OFF,
    ALL,
    ONE,
}

/**
 * In-memory handoff of the current list so swiping images or stepping through
 * an audio playlist works across folders, categories, Recent and search without
 * pushing huge lists through Intent extras.
 */
object ViewerSession {
    var entries: List<FileEntry> = emptyList()
        private set
    var startIndex: Int = 0
        private set
    var kind: MediaKind = MediaKind.IMAGE
        private set

    fun set(list: List<FileEntry>, index: Int, mediaKind: MediaKind) {
        entries = list
        startIndex = index.coerceIn(0, (list.size - 1).coerceAtLeast(0))
        kind = mediaKind
    }

    fun removePath(path: String): List<FileEntry> {
        entries = entries.filterNot { it.path == path }
        return entries
    }
}
