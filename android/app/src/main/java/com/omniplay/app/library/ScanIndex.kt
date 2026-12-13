package com.omniplay.app.library

import com.omniplay.app.model.MediaItem
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * What each folder held at the last scan, with the folder's own modified time. A folder's time
 * changes whenever something is added, removed or renamed directly in it, so a folder whose time
 * hasn't changed is taken from here instead of being read again: rescans of a big, mostly
 * unchanged library only read what changed. A full read still happens once a day and from
 * Settings' Scan buttons, to catch what this can miss (a file rewritten in place).
 */
@Serializable
data class IndexedSubfolder(val id: String, val rel: String)

@Serializable
data class IndexedFolder(val modifiedAt: Long, val files: List<MediaItem>, val subfolders: List<IndexedSubfolder>)

@Serializable
data class SourceIndexData(
    val fullAt: Long,
    val folders: Map<String, IndexedFolder>,
    /** Which file kinds the scan knew about ([KINDS_VERSION]); an older index is read again in full. */
    val kinds: Int = 1
)

/** One scan's use of the index: what the last scan saw, and what this one sees (saved at the end). */
class SourceIndex private constructor(private val file: File, private val previous: SourceIndexData?, full: Boolean) {
    /** Read every folder this time (no index yet, it's a day old, or asked for). */
    val readAll: Boolean = full || previous == null || previous.kinds < KINDS_VERSION ||
        System.currentTimeMillis() - previous.fullAt > FULL_SCAN_EVERY_MS
    private val fullAt = if (readAll) System.currentTimeMillis() else previous!!.fullAt
    private val next = ConcurrentHashMap<String, IndexedFolder>()

    /** The last scan's copy of [folderId], if its modified time is known and unchanged. */
    fun unchanged(folderId: String, modifiedAt: Long): IndexedFolder? {
        if (readAll || modifiedAt <= 0L) return null
        return previous?.folders?.get(folderId)?.takeIf { it.modifiedAt == modifiedAt }
    }

    fun put(folderId: String, folder: IndexedFolder) {
        next[folderId] = folder
    }

    /** Keeps what this scan saw for next time (only call after a complete scan). */
    fun save() {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json.encodeToString(SourceIndexData.serializer(), SourceIndexData(fullAt, HashMap(next), KINDS_VERSION)))
            tmp.renameTo(file)
        }
    }

    companion object {
        const val FULL_SCAN_EVERY_MS = 24 * 3_600_000L
        /** 2: games (NES / SNES files) are found too. */
        const val KINDS_VERSION = 2
        private val json = Json { ignoreUnknownKeys = true }

        fun open(filesDir: File, key: String, full: Boolean): SourceIndex {
            val file = File(File(filesDir, "scan-index"), key.replace(Regex("[^A-Za-z0-9_-]"), "_") + ".json")
            val previous = runCatching { json.decodeFromString(SourceIndexData.serializer(), file.readText()) }.getOrNull()
            return SourceIndex(file, previous, full)
        }
    }
}
