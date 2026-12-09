package com.omniplay.app.network

import com.omniplay.app.model.MediaItem
import com.omniplay.app.model.MediaKind
import com.omniplay.app.model.MediaSourceType
import com.omniplay.app.model.NetworkShare
import com.omniplay.app.model.classifyExtension
import jcifs.smb.SmbFile
import com.omniplay.app.library.IndexedFolder
import com.omniplay.app.library.IndexedSubfolder
import com.omniplay.app.library.SourceIndex
import com.omniplay.app.library.SourceScanResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

private const val MAX_DEPTH = 10
/** Folders listed at the same time on one share. */
private const val CONCURRENCY = 4

/**
 * Lists an SMB share's contents via jcifs-ng. Unlike the Node smb2 client the desktop app is
 * stuck with, jcifs-ng's SmbFile exposes real size/mtime directly (length()/lastModified()) —
 * no separate raw-protocol workaround needed for that part.
 */
class SmbShareBrowser(
    /** Where the scan index lives; null = no index (every scan reads everything). */
    private val filesDir: java.io.File? = null
) {

    suspend fun testConnection(share: NetworkShare): Result<Unit> = withContext(Dispatchers.IO) {
        SmbContextFactory.forgetHostChoices()
        fun attempt() = runCatching {
            SmbFile(SmbContextFactory.rootUrl(share), SmbContextFactory.contextFor(share)).listFiles()
            Unit
        }
        // One retry: over ZeroTier/VPN links the first connection can fail while the route warms up.
        val result = attempt().let { first -> if (first.isSuccess) first else attempt() }
        result.exceptionOrNull()?.let {
            com.omniplay.app.log.AppLog.log("share", "test ${share.label} (${share.host}) failed: ${causeChain(it)}")
        }
        result.fold({ Result.success(Unit) }, { Result.failure(Exception(friendlySmbError(share, it), it)) })
    }

    /**
     * Scans the share for media, listing a few folders at a time and handing each folder's media to
     * [onBatch] as soon as it's read, so the library fills in while the scan runs. Throws if the share
     * itself can't be reached (offline, wrong password), so callers keep what the library already has.
     */
    suspend fun scan(
        share: NetworkShare,
        onBatch: (List<MediaItem>) -> Unit = {},
        excluded: Set<String> = emptySet(),
        /** Read every folder even if unchanged since the last scan (Settings' Scan button). */
        full: Boolean = false,
        /** Files the library has no info for yet: their shared info file (from another device) is read. */
        needsInfo: (String) -> Boolean = { false }
    ): SourceScanResult = withContext(Dispatchers.IO) {
        val context = SmbContextFactory.contextFor(share)
        val seen = ConcurrentHashMap.newKeySet<String>()
        val permits = Semaphore(CONCURRENCY)
        val index = SourceIndex.open(filesDir ?: java.io.File(System.getProperty("java.io.tmpdir") ?: "/tmp"), "share-${share.id}", full || filesDir == null)
        fun isExcluded(rel: String) = "network:${share.id}:$rel" in excluded
        // The root is listed up front and allowed to throw: an unreachable share must not look empty.
        val rootFile = SmbFile(SmbContextFactory.rootUrl(share), context)
        val root = rootFile.listFiles()
        // Folders are kept by their path in the share (the host can change: home / away address).
        fun folderFile(rel: String) = SmbFile(rootFile, "$rel/")

        /**
         * One folder. [listed] is its listing when already read; otherwise its modified time
         * ([knownTime], from its parent's listing, or asked for) decides whether the last scan's
         * copy can be used instead of listing it again.
         */
        suspend fun visit(relPath: String, depth: Int, knownTime: Long?, listed: Array<SmbFile>?) {
            var children = listed
            var time = knownTime ?: 0L
            if (children == null) {
                if (knownTime == null) time = permits.withPermit { runCatching { folderFile(relPath).lastModified() }.getOrDefault(0L) }
                val cached = index.unchanged(relPath, time)
                if (cached != null) {
                    index.put(relPath, cached)
                    if (cached.files.isNotEmpty()) {
                        cached.files.forEach { seen += it.id }
                        onBatch(cached.files)
                    }
                    coroutineScope {
                        for (sub in cached.subfolders) {
                            if (depth + 1 > MAX_DEPTH || isExcluded(sub.rel)) continue
                            launch { visit(sub.rel, depth + 1, null, null) }
                        }
                    }
                    return
                }
                // Only the listing holds a permit, never the recursion — no deadlock.
                children = permits.withPermit { runCatching { folderFile(relPath).listFiles() }.getOrNull() } ?: return
            }
            coroutineScope {
                val batch = ArrayList<MediaItem>()
                val subfolders = ArrayList<IndexedSubfolder>()
                for (child in children) {
                    val childName = child.name.trimEnd('/')
                    val childRel = if (relPath.isEmpty()) childName else "$relPath/$childName"
                    val isDir = runCatching { child.isDirectory }.getOrDefault(false)
                    if (isDir) {
                        if (depth + 1 > MAX_DEPTH) continue
                        subfolders += IndexedSubfolder(childRel, childRel)
                        if (isExcluded(childRel)) continue
                        val childTime = runCatching { child.lastModified() }.getOrDefault(0L)
                        launch { visit(childRel, depth + 1, childTime, null) }
                        continue
                    }
                    val extension = childName.substringAfterLast('.', "")
                    val kind = classifyExtension(extension)
                    if (kind == MediaKind.OTHER) continue
                    val mediaPath = "smb://${share.id}/$childRel"
                    batch += MediaItem(
                        // Stable (not the random default) so a rescan's items line up by id with what
                        // was there before — ItemCacheRepository relies on that to carry forward
                        // fetched artwork/info instead of silently losing it on every rescan.
                        id = mediaPath,
                        name = childName,
                        path = mediaPath,
                        kind = kind,
                        extension = extension.lowercase(),
                        sizeBytes = runCatching { child.length() }.getOrDefault(0L),
                        modifiedAtMillis = runCatching { child.lastModified() }.getOrDefault(0L),
                        sourceType = MediaSourceType.NETWORK,
                        shareId = share.id,
                        folderPath = relPath
                    )
                }
                // The root is always listed; the others are kept with their modified time. The index
                // keeps the plain listing only, so it can never undo a later edit.
                if (depth > 0) index.put(relPath, IndexedFolder(time, batch, subfolders))
                if (batch.isNotEmpty()) {
                    batch.forEach { seen += it.id }
                    // A file without info that has a ".metadata.json" next to it (another device's
                    // Fetch or edit) gets that info straight away, without fetching anything.
                    val names = children.mapTo(HashSet()) { it.name.trimEnd('/').lowercase() }
                    onBatch(batch.map { item ->
                        if (!needsInfo(item.id) || "${item.name}.metadata.json".lowercase() !in names) item
                        else {
                            val rel = if (relPath.isEmpty()) item.name else "$relPath/${item.name}"
                            val meta = runCatching { SmbSidecar.read(share, rel) }.getOrNull()
                            if (meta == null) item
                            else item.copy(
                                title = meta.title, year = meta.year, artworkUrl = meta.artworkUrl, tags = meta.tags,
                                infoFetched = meta.infoFetched, titleEdited = meta.titleEdited,
                                season = meta.season, episode = meta.episode, episodeTitle = meta.episodeTitle
                            )
                        }
                    })
                }
            }
        }

        visit("", 0, null, root)
        index.save()
        SourceScanResult(complete = true, seenIds = seen)
    }
}

/** "Failed to connect: 0.0.0.0<00>/172.28.214.162" (jcifs' label for a server given by IP) -> plain words. */
fun friendlySmbError(share: NetworkShare, error: Throwable): String {
    val message = generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(" / ")
    return when {
        Regex("Failed to connect|ConnectException|timed out|unreachable|No route", RegexOption.IGNORE_CASE).containsMatchIn(message) ->
            "Can't reach ${share.host}${if (share.backupHost.isNotBlank()) " or ${share.backupHost}" else ""}. Check the phone is on the same network (or ZeroTier is on, and no other VPN), " +
                "the computer is awake, and its firewall allows file sharing on that network."
        Regex("LOGON_FAILURE|Logon failure|ACCESS_DENIED", RegexOption.IGNORE_CASE).containsMatchIn(message) ->
            "${share.host} refused the username or password."
        Regex("BAD_NETWORK_NAME", RegexOption.IGNORE_CASE).containsMatchIn(message) ->
            "${share.host} has no share called \"${share.share}\"."
        else -> error.message ?: message
    }
}

/** "SmbException: Failed to connect … ← ConnectException: … ETIMEDOUT" — the root cause is what tells timeout / refused / unreachable apart. */
fun causeChain(error: Throwable): String =
    generateSequence(error) { it.cause }.take(6).joinToString(" ← ") { "${it.javaClass.simpleName}: ${it.message}" }
