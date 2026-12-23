package com.omniplay.app.ui.components

import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import com.omniplay.app.model.AppSettings
import com.omniplay.app.model.MediaItem
import com.omniplay.app.model.MediaSourceType

/** The folder path segments an item sits under, prefixed with a top-level grouping segment — "Local"
 *  (plus that item's own configured folder's label, when more than one local folder is configured and
 *  their relative paths could otherwise collide) for a local item, or that item's network share's
 *  label for a network item — so Library and Network are one browsable tree whose first level is
 *  "Local" plus one folder per connected share, instead of two separate screens. */
fun segmentsForItem(item: MediaItem, settings: AppSettings): List<String> {
    val top = if (item.sourceType == MediaSourceType.LOCAL) {
        if (settings.localFolders.size > 1 && item.folderId != null) {
            val label = settings.localFolders.find { it.id == item.folderId }?.label
            if (label != null) listOf("Local", label) else listOf("Local")
        } else {
            listOf("Local")
        }
    } else {
        listOf(settings.networkShares.find { it.id == item.shareId }?.label ?: "Network")
    }
    return top + item.folderPath.split("/").filter { it.isNotEmpty() }
}

/**
 * The exclusion key ("local:<folderId>:<rel>" / "network:<shareId>:<rel>") of the folder at [path]
 * in the Folders view, or null for a grouping level (Local, a share's root) or the device-wide
 * media index (which has no folders to exclude).
 */
internal fun folderKeyForPath(path: List<String>, settings: AppSettings): String? {
    if (path.isEmpty()) return null
    if (path[0] == "Local") {
        val multi = settings.localFolders.size > 1
        val folder = if (multi) settings.localFolders.find { it.label == path.getOrNull(1) } else settings.localFolders.firstOrNull()
        val rel = path.drop(if (multi) 2 else 1)
        return if (folder != null && rel.isNotEmpty()) "local:${folder.id}:${rel.joinToString("/")}" else null
    }
    val share = settings.networkShares.find { it.label == path[0] } ?: return null
    val rel = path.drop(1)
    return if (rel.isNotEmpty()) "network:${share.id}:${rel.joinToString("/")}" else null
}

/** The Folders-view path of an exclusion key; null if its folder or share is no longer configured. */
internal fun pathForFolderKey(key: String, settings: AppSettings): List<String>? {
    val parts = key.split(":", limit = 3)
    if (parts.size < 3) return null
    val rel = parts[2].split("/").filter { it.isNotEmpty() }
    return if (parts[0] == "local") {
        val folder = settings.localFolders.find { it.id == parts[1] } ?: return null
        (if (settings.localFolders.size > 1) listOf("Local", folder.label) else listOf("Local")) + rel
    } else {
        val share = settings.networkShares.find { it.id == parts[1] } ?: return null
        listOf(share.label) + rel
    }
}

/** "Local / Movies / Kids" for an exclusion key, for Settings' list. */
fun excludedFolderLabel(key: String, settings: AppSettings): String =
    pathForFolderKey(key, settings)?.joinToString(" / ") ?: key.substringAfter(':').substringAfter(':')

/**
 * The Library's browsing area: a slim top bar (filter field, folder path, tag chips), the grid of
 * subfolders + files taking all the remaining height, and a slim bottom bar (scan buttons). With no filter active it browses one folder at a time
 * using [segmentsForItem]; any active filter (name text or tags) switches to a flat search across
 * every folder instead — browsing one folder and filtering the whole library are different
 * intents. Several selected tags match an item with ANY of them. ("Fetch" is in
 * Settings.)
 *
 * On a TV ([isTv]) the top bar is a single line, and the remote moves between bars and grid
 * by landing on the first control/tile, not on whatever happens to be nearest.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MediaBrowser(
    items: List<MediaItem>,
    settings: AppSettings,
    filter: String,
    tagFilter: List<String> = emptyList(),
    onOpen: (MediaItem) -> Unit,
    onItemUpdated: (title: String, year: String, tags: List<String>, artworkUrl: String?, season: Int?, episode: Int?, item: MediaItem) -> Unit,
    onClearInfo: (MediaItem) -> Unit,
    onPickImage: ((onPicked: (String) -> Unit) -> Unit)? = null,
    onCopy: ((MediaItem) -> Unit)? = null,
    copyingItemId: String? = null,
    copyProgress: Float? = null,
    isTv: Boolean = false,
    /** First thing in the top bar. */
    filterField: @Composable () -> Unit = {},
    /** Last thing in the top bar. */
    tagChips: @Composable () -> Unit = {},
    /** First things in the bottom bar. */
    scanButtons: @Composable () -> Unit = {},
    /** Attached (by the caller) to [filterField]: where Up from the grid's top row goes. */
    topBarFirst: FocusRequester? = null,
    /** Attached (by the caller) to the first *enabled* scan button, or null if none is enabled. */
    bottomBarFirst: FocusRequester? = null,
    /** Full-width rows after the library tiles, in the same scroll (search-site results). */
    gridFooter: (LazyGridScope.() -> Unit)? = null,
    /** Exclude the folder being browsed (and its subfolders) from scans, or include it again. */
    onSetFolderExcluded: ((key: String, excluded: Boolean) -> Unit)? = null,
    /** "Fetch" for every file in a folder (and its subfolders), from its long-press menu. */
    onFetchFolderInfo: ((ids: Set<String>, options: FetchOptions) -> Unit)? = null,
    onFetchInfo: ((MediaItem, com.omniplay.app.model.FetchSources) -> Unit)? = null,
    /** Items a scan has found this run (null: don't dim anything); the rest is from the last run. */
    confirmedIds: androidx.compose.runtime.State<Set<String>>? = null,
    /** A scan is running: dimmed folders are being checked, not missing. */
    scanning: Boolean = false,
    /** A folder to open (a music folder picked on Home); [onOpenPathShown] once it is. */
    openPath: List<String>? = null,
    onOpenPathShown: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var path by remember { mutableStateOf(listOf<String>()) }
    LaunchedEffect(openPath) {
        if (openPath != null) {
            path = openPath
            onOpenPathShown()
        }
    }
    val confirmed: Set<String>? = confirmedIds?.value
    // The folder whose long-press menu is open.
    var folderMenu by remember { mutableStateOf<String?>(null) }
    // A folder's files waiting on the Fetch options popup.
    var fetchFolder by remember { mutableStateOf<Set<String>?>(null) }
    fetchFolder?.let { ids ->
        FetchOptionsDialog(
            showForce = true,
            onDismiss = { fetchFolder = null },
            onStart = { o ->
                fetchFolder = null
                onFetchFolderInfo?.invoke(ids, o)
            }
        )
    }
    var browserHasFocus by remember { mutableStateOf(false) }
    val gridFocus = remember { GridFocus() }
    // Scan buttons are disabled (unfocusable) while scanning; then there's no bottom bar to go to.
    val bottomEntry = bottomBarFirst

    val allTags = remember(items) { items.flatMap { it.tags }.distinct().sorted() }
    val hasActiveFilter = filter.isNotBlank() || tagFilter.isNotEmpty()
    // Dots, dashes, case and accents don't count: a show's tile on Home finds "The.Show.S01E01"
    // and "The Show - S01E02" alike. The title (from edit info or TMDb) is searched too.
    val nameQuery = remember(filter) { searchKey(filter) }
    fun matches(item: MediaItem): Boolean {
        if (nameQuery.isNotEmpty() && nameQuery !in searchKey(item.name) && nameQuery !in searchKey(item.title.orEmpty())) return false
        if (tagFilter.isNotEmpty() && item.tags.none { it in tagFilter }) return false
        return true
    }

    val depth = path.size
    // What this folder holds — only recomputed when the library, the folder or the filter changes
    // (not on every focus move, which on a TV with thousands of files made the remote lag).
    val listing = remember(items, path, filter, tagFilter, settings, confirmed) {
        val excludedHere = mutableSetOf<String>()
        if (hasActiveFilter) {
            Listing(emptyList(), items.filter(::matches), excludedHere, emptyMap(), emptySet())
        } else {
            val subfolders = sortedSetOf<String>()
            val counts = HashMap<String, Int>()
            // Folders with a file this run's scan hasn't found again yet stay dimmed: each one
            // brightens as soon as everything in it has been checked.
            val pendingFolders = HashSet<String>()
            val filesHere = mutableListOf<MediaItem>()
            for (item in items) {
                val segments = segmentsForItem(item, settings)
                if (segments.size < depth) continue
                if ((0 until depth).any { segments.getOrNull(it) != path[it] }) continue
                if (segments.size == depth) filesHere += item
                else {
                    subfolders += segments[depth]
                    counts[segments[depth]] = (counts[segments[depth]] ?: 0) + 1
                    if (confirmed != null && item.id !in confirmed) pendingFolders += segments[depth]
                }
            }
            // Excluded folders have no scanned files, so they only show up (greyed) when Settings says to.
            if (settings.showExcludedFolders) {
                for (key in settings.excludedFolders) {
                    val p = pathForFolderKey(key, settings) ?: continue
                    if (p.size > depth && (0 until depth).all { p[it] == path[it] }) {
                        subfolders += p[depth]
                        if (p.size == depth + 1) excludedHere += p[depth]
                    }
                }
            }
            // A folder none of whose files this run's scan has found again (yet) is shown dimmed.
            Listing(subfolders.toList(), filesHere, excludedHere, counts, pendingFolders)
        }
    }
    val folders: List<String> = listing.folders
    val files: List<MediaItem> = listing.files
    val excludedHere: Set<String> = listing.excluded
    val gridHasTiles = folders.isNotEmpty() || files.isNotEmpty()

    // On a TV, opening a folder (or going back up) would otherwise leave nothing focused, since the
    // tile you clicked is gone — land on the new folder's first tile instead. Same on first load.
    LaunchedEffect(path) {
        gridFocus.state.scrollToItem(0)
        if (isTv) {
            withFrameNanos { }
            gridFocus.focusFirstVisible()
        }
    }
    LaunchedEffect(gridHasTiles) {
        if (isTv && gridHasTiles && !browserHasFocus) {
            withFrameNanos { }
            gridFocus.focusFirstVisible()
        }
    }

    @Composable
    fun RowScope.Crumbs() {
        if (hasActiveFilter || depth == 0) return
        ActionIcon(Icons.Filled.Home, "Top folder", { path = emptyList() })
        path.forEachIndexed { index, segment ->
            Text("›", color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterVertically))
            TextButton(onClick = { path = path.take(index + 1) }, enabled = index != depth - 1) {
                Text(segment)
            }
        }
    }

    folderMenu?.let { name ->
        val folderPath = path + name
        val key = folderKeyForPath(folderPath, settings)
        val excluded = key != null && key in settings.excludedFolders
        val ids = remember(name, items) {
            items.filter { item ->
                val seg = segmentsForItem(item, settings)
                seg.size > folderPath.size - 1 && seg.take(folderPath.size) == folderPath
            }.mapTo(HashSet()) { it.id }
        }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { folderMenu = null },
            title = { Text(name) },
            text = {
                Column {
                    Text(
                        "${ids.size} file${if (ids.size == 1) "" else "s"} in this folder and its subfolders.",
                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall
                    )
                    Spacer(Modifier.height(12.dp))
                    if (onFetchFolderInfo != null && ids.isNotEmpty()) {
                        TextButton(onClick = { fetchFolder = ids; folderMenu = null }) { Text("Fetch…") }
                    }
                    if (key != null && onSetFolderExcluded != null) {
                        TextButton(onClick = { onSetFolderExcluded(key, !excluded); folderMenu = null }) {
                            Text(if (excluded) "Include in scans again" else "Exclude from scans (with its subfolders)")
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { folderMenu = null }) { Text("Close") } }
        )
    }

    Column(modifier.onFocusChanged { browserHasFocus = it.hasFocus }) {
        if (isTv) {
            // One line, so Down from anywhere in it can go straight to the grid's first tile.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown) {
                        gridFocus.focusFirstVisible() || (bottomEntry != null && runCatching { bottomEntry.requestFocus() }.isSuccess)
                    } else {
                        false
                    }
                }
            ) {
                filterField()
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState())
                ) {
                    Crumbs()
                    tagChips()
                }
            }
        } else {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                filterField()
                Crumbs()
                tagChips()
            }
        }
        val currentKey = if (hasActiveFilter || onSetFolderExcluded == null) null else folderKeyForPath(path, settings)
        if (currentKey != null) {
            val ancestorExcluded = (1 until depth).any { i ->
                folderKeyForPath(path.take(i), settings)?.let { it in settings.excludedFolders } == true
            }
            val excluded = currentKey in settings.excludedFolders
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = excluded || ancestorExcluded,
                    enabled = !ancestorExcluded,
                    onCheckedChange = { exclude ->
                        onSetFolderExcluded?.invoke(currentKey, exclude)
                        if (exclude && !settings.showExcludedFolders) path = path.dropLast(1)
                    }
                )
                Text(
                    if (ancestorExcluded) "Excluded with its parent folder" else "Exclude this folder and its subfolders from scans",
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        MediaGrid(
            excludedFolders = excludedHere,
            folderCounts = listing.counts,
            unconfirmedFolders = listing.unconfirmed,
            confirmedIds = confirmed,
            scanning = scanning,
            items = files,
            allTags = allTags,
            folders = folders,
            onOpenFolder = { name -> path = path + name },
            onFolderLongClick = { name -> folderMenu = name },
            gridFocus = gridFocus,
            upFromFirstRow = topBarFirst,
            downFromLastRow = bottomEntry,
            onOpen = onOpen,
            onItemUpdated = onItemUpdated,
            onClearInfo = onClearInfo,
            onPickImage = onPickImage,
            onCopy = onCopy,
            copyingItemId = copyingItemId,
            copyProgress = copyProgress,
            footer = gridFooter,
            onFetchInfo = onFetchInfo,
            modifier = Modifier.weight(1f).fillMaxWidth()
        )
        Spacer(Modifier.height(4.dp))
        // FlowRow, not a plain Row: on a narrow phone (e.g. a folded Galaxy Z Flip) these don't
        // all fit on one line, and a plain Row would squeeze the buttons into unreadable slivers.
        FlowRow(
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            scanButtons()
        }
    }
}

/** What one folder holds: its subfolders (with how many files each), its files, and which are excluded. */
private data class Listing(
    val folders: List<String>,
    val files: List<MediaItem>,
    val excluded: Set<String>,
    val counts: Map<String, Int>,
    val unconfirmed: Set<String>
)
