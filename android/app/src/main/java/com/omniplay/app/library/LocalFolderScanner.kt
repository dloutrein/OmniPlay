package com.omniplay.app.library

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.omniplay.app.model.LocalFolder
import com.omniplay.app.model.MediaItem
import com.omniplay.app.model.MediaKind
import com.omniplay.app.model.MediaSourceType
import com.omniplay.app.model.classifyFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

private const val MAX_DEPTH = 12
/** Folders read at the same time within one library folder. */
private const val CONCURRENCY = 4

/** What a finished scan of one folder or share found. */
data class SourceScanResult(
    /** False when the folder itself couldn't be read (permission revoked, card removed): the caller
     *  must then keep what the library already has instead of treating everything as gone. */
    val complete: Boolean,
    val seenIds: Set<String>
)

/**
 * Scans a user-picked folder tree (Storage Access Framework) for media files. This is how
 * "which folders are considered" gets scoped on Android — MediaStoreScanner only sees the
 * whole device, with no folder-level control.
 *
 * Each folder is read with a single DocumentsContract query (name, type, size, date in one go —
 * DocumentFile would make several queries per file), a few folders at a time, and each folder's
 * media goes to [onBatch] as soon as it's read so the library fills in while the scan runs.
 */
class LocalFolderScanner(private val context: Context) {

    private class Child(val documentId: String, val name: String, val isDirectory: Boolean, val size: Long, val modified: Long)

    suspend fun scan(
        folder: LocalFolder,
        onBatch: (List<MediaItem>) -> Unit = {},
        excluded: Set<String> = emptySet(),
        /** Read every folder even if unchanged since the last scan (Settings' Scan button). */
        full: Boolean = false
    ): SourceScanResult = withContext(Dispatchers.IO) {
        val treeUri = Uri.parse(folder.treeUri)
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return@withContext SourceScanResult(complete = false, seenIds = emptySet())
        val seen = ConcurrentHashMap.newKeySet<String>()
        val permits = Semaphore(CONCURRENCY)
        val index = SourceIndex.open(context.filesDir, "local-${folder.id}", full)
        var rootReadable = true
        fun isExcluded(rel: String) = "local:${folder.id}:$rel" in excluded

        /**
         * One folder. Its modified time ([knownTime], from its parent's listing, or asked for)
         * decides whether the last scan's copy can be used instead of reading it again.
         */
        suspend fun walk(documentId: String, relPath: String, depth: Int, knownTime: Long?) {
            var time = knownTime ?: 0L
            if (depth > 0) {
                if (knownTime == null) time = permits.withPermit { modifiedAt(treeUri, documentId) }
                val cached = index.unchanged(documentId, time)
                if (cached != null) {
                    index.put(documentId, cached)
                    if (cached.files.isNotEmpty()) {
                        cached.files.forEach { seen += it.id }
                        onBatch(cached.files)
                    }
                    coroutineScope {
                        for (sub in cached.subfolders) {
                            if (depth + 1 > MAX_DEPTH || isExcluded(sub.rel)) continue
                            launch { walk(sub.id, sub.rel, depth + 1, null) }
                        }
                    }
                    return
                }
            }
            // Only the query holds a permit, never the recursion — so subfolders can't deadlock.
            val children = permits.withPermit { list(treeUri, documentId) }
            if (children == null) {
                if (depth == 0) rootReadable = false
                return
            }
            coroutineScope {
                val batch = ArrayList<MediaItem>()
                val subfolders = ArrayList<IndexedSubfolder>()
                for (child in children) {
                    val childRel = if (relPath.isEmpty()) child.name else "$relPath/${child.name}"
                    if (child.isDirectory) {
                        if (depth + 1 > MAX_DEPTH) continue
                        subfolders += IndexedSubfolder(child.documentId, childRel)
                        if (isExcluded(childRel)) continue
                        launch { walk(child.documentId, childRel, depth + 1, child.modified) }
                        continue
                    }
                    val extension = child.name.substringAfterLast('.', "")
                    val kind = classifyFile(extension, childRel)
                    if (kind == MediaKind.OTHER) continue
                    // Same uri DocumentFile gave (content://…/tree/<root>/document/<id>), so ids stay
                    // stable and ItemCacheRepository keeps lining fetched artwork/info up with them.
                    val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, child.documentId).toString()
                    batch += MediaItem(
                        id = uri,
                        name = child.name,
                        path = uri,
                        kind = kind,
                        extension = extension.lowercase(),
                        sizeBytes = child.size,
                        modifiedAtMillis = child.modified,
                        sourceType = MediaSourceType.LOCAL,
                        folderId = folder.id,
                        folderPath = relPath
                    )
                }
                if (depth > 0) index.put(documentId, IndexedFolder(time, batch, subfolders))
                if (batch.isNotEmpty()) {
                    batch.forEach { seen += it.id }
                    onBatch(batch)
                }
            }
        }

        walk(rootId, "", 0, null)
        if (rootReadable) index.save()
        SourceScanResult(complete = rootReadable, seenIds = seen)
    }

    /** A folder's modified time (0 when the storage doesn't say). */
    private fun modifiedAt(treeUri: Uri, documentId: String): Long = runCatching {
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
        context.contentResolver.query(uri, arrayOf(Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
        } ?: 0L
    }.getOrDefault(0L)

    /** One folder's children, or null if it couldn't be read. */
    private fun list(treeUri: Uri, documentId: String): List<Child>? = runCatching {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
        val projection = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED
        )
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val out = ArrayList<Child>(cursor.count)
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                val name = cursor.getString(1)
                if (id == null || name == null) continue
                out += Child(
                    documentId = id,
                    name = name,
                    isDirectory = cursor.getString(2) == Document.MIME_TYPE_DIR,
                    size = if (cursor.isNull(3)) 0L else cursor.getLong(3),
                    modified = if (cursor.isNull(4)) 0L else cursor.getLong(4)
                )
            }
            out
        }
    }.getOrNull()
}
