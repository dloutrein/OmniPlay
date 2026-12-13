package com.omniplay.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import com.omniplay.app.ui.theme.Coral
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.omniplay.app.model.MediaItem
import com.omniplay.app.model.MediaKind
import com.omniplay.app.model.MediaSourceType
import kotlin.math.ln
import kotlin.math.pow

private fun formatSize(bytes: Long): String {
    if (bytes <= 0) return "—"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    val group = (ln(bytes.toDouble()) / ln(1024.0)).toInt().coerceIn(0, units.size - 1)
    val value = bytes / 1024.0.pow(group)
    return "%.${if (group == 0) 0 else 1}f %s".format(value, units[group])
}

/**
 * The grid's scroll state plus what a TV remote needs from it: which tile has focus, and a focus
 * handle for each tile currently on screen. Only on-screen tiles are registered — a tile scrolled
 * out of a lazy grid no longer exists, so it can't be a focus target.
 */
class GridFocus {
    val state = LazyGridState()
    internal val tiles = mutableMapOf<Int, FocusRequester>()
    internal var focusedIndex = -1
    /** The lazy-grid index of the first tile (after the "Folders" heading, when shown). */
    internal var firstTileIndex = 0

    /** Focuses the top-left tile currently on screen. False if there's none (empty grid). */
    fun focusFirstVisible(): Boolean {
        val index = state.layoutInfo.visibleItemsInfo.map { it.index }.firstOrNull { it in tiles }
            ?: state.firstVisibleItemIndex
        val requester = tiles[index] ?: return false
        return runCatching { requester.requestFocus() }.isSuccess
    }
}

@Composable
private fun rememberTileModifier(gridFocus: GridFocus, index: Int): Modifier {
    val requester = remember { FocusRequester() }
    DisposableEffect(index, requester) {
        gridFocus.tiles[index] = requester
        onDispose { if (gridFocus.tiles[index] === requester) gridFocus.tiles.remove(index) }
    }
    return Modifier
        .focusRequester(requester)
        .onFocusChanged { if (it.hasFocus) gridFocus.focusedIndex = index }
}

/**
 * Subfolders (as 📁 tiles, first) and files. With a TV remote, Up from the top row goes to
 * [upFromFirstRow] and Down from the bottom row to [downFromLastRow] — the first control of the bar
 * above/below — rather than whichever control happens to be nearest the tile.
 */
@Composable
fun MediaGrid(
    items: List<MediaItem>,
    allTags: List<String>,
    folders: List<String> = emptyList(),
    onOpenFolder: (String) -> Unit = {},
    /** Long press (or long OK on a remote) on a folder: its options. */
    onFolderLongClick: ((String) -> Unit)? = null,
    gridFocus: GridFocus = remember { GridFocus() },
    upFromFirstRow: FocusRequester? = null,
    downFromLastRow: FocusRequester? = null,
    onOpen: (MediaItem) -> Unit,
    onItemUpdated: (title: String, year: String, tags: List<String>, artworkUrl: String?, season: Int?, episode: Int?, item: MediaItem) -> Unit,
    onClearInfo: (MediaItem) -> Unit,
    onPickImage: ((onPicked: (String) -> Unit) -> Unit)? = null,
    /** "Copy to…" on any item, local or network. */
    onCopy: ((MediaItem) -> Unit)? = null,
    copyingItemId: String? = null,
    /** 0f..1f for the item being copied; null while its size is unknown (shows an indeterminate spinner instead of a percentage). */
    copyProgress: Float? = null,
    /** Full-width rows after the tiles, in the same scroll (the Library's search-site results). */
    footer: (LazyGridScope.() -> Unit)? = null,
    /** Folder names shown greyed with 🚫: left out of scans. */
    excludedFolders: Set<String> = emptySet(),
    /** How many files each folder holds (subfolders included), shown under its name. */
    folderCounts: Map<String, Int> = emptyMap(),
    /** Folders whose files this run's scan hasn't found again yet: dimmed until it does. */
    unconfirmedFolders: Set<String> = emptySet(),
    /** Files found this run (null: none dimmed). */
    confirmedIds: Set<String>? = null,
    scanning: Boolean = false,
    /** "Fetch" for one item, from its edit dialog. */
    onFetchInfo: ((MediaItem, com.omniplay.app.model.FetchSources) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var editingItem by remember { mutableStateOf<MediaItem?>(null) }

    if (items.isEmpty() && folders.isEmpty() && footer == null) {
        Box(modifier.fillMaxWidth().padding(24.dp)) {
            Text("No media found yet. Try a scan.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val isTv = LocalIsTv.current
    // "Folders" / "Files" headings when there are both (lazy-grid indices shift by one per heading).
    val showHeaders = folders.isNotEmpty() && items.isNotEmpty()
    val folderStart = if (showHeaders) 1 else 0
    val fileStart = folderStart + folders.size + (if (showHeaders) 1 else 0)
    gridFocus.firstTileIndex = if (folders.isNotEmpty()) folderStart else fileStart
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = if (isTv) 150.dp else 104.dp),
        state = gridFocus.state,
        modifier = modifier.onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            val layout = gridFocus.state.layoutInfo
            val focused = layout.visibleItemsInfo.firstOrNull { it.index == gridFocus.focusedIndex }
                ?: return@onPreviewKeyEvent false
            val target = when (event.key) {
                Key.DirectionUp -> {
                    val firstRow = layout.visibleItemsInfo.firstOrNull { it.index == gridFocus.firstTileIndex }?.row
                    upFromFirstRow.takeIf { firstRow != null && focused.row == firstRow }
                }
                Key.DirectionDown -> {
                    val lastTile = layout.visibleItemsInfo.firstOrNull { it.index == layout.totalItemsCount - 1 }
                    downFromLastRow.takeIf { lastTile != null && lastTile.row == focused.row }
                }
                else -> null
            } ?: return@onPreviewKeyEvent false
            runCatching { target.requestFocus() }
            true
        },
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(if (isTv) 16.dp else 12.dp),
        verticalArrangement = Arrangement.spacedBy(if (isTv) 18.dp else 14.dp)
    ) {
        if (items.isEmpty() && folders.isEmpty()) {
            item(key = "library-empty", span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    "Nothing in your library matches.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(8.dp)
                )
            }
        }
        if (showHeaders) {
            item(key = "folders-header", span = { GridItemSpan(maxLineSpan) }) { SectionHeader("Folders", folders.size) }
        }
        itemsIndexed(folders, key = { _, name -> "folder:$name" }) { index, name ->
            FolderTile(
                name = name,
                count = folderCounts[name],
                excluded = name in excludedFolders,
                unconfirmed = name in unconfirmedFolders,
                scanning = scanning,
                onClick = { onOpenFolder(name) },
                onLongClick = onFolderLongClick?.let { cb -> { cb(name) } },
                modifier = rememberTileModifier(gridFocus, folderStart + index)
            )
        }
        if (showHeaders) {
            item(key = "files-header", span = { GridItemSpan(maxLineSpan) }) { SectionHeader("Files", items.size) }
        }
        itemsIndexed(items, key = { _, item -> item.id }) { fileIndex, item ->
            FileTile(
                item = item,
                copying = item.id == copyingItemId,
                unconfirmed = confirmedIds != null && item.id !in confirmedIds,
                copyProgress = copyProgress,
                onOpen = { onOpen(item) },
                onEdit = { editingItem = item },
                onCopy = onCopy?.let { copy -> { copy(item) } },
                modifier = rememberTileModifier(gridFocus, fileStart + fileIndex)
            )
        }
        footer?.invoke(this)
    }

    editingItem?.let { item ->
        MediaDetailsDialog(
            item = item,
            allTags = allTags,
            onPickImage = onPickImage,
            onDismiss = { editingItem = null },
            onSave = { title, year, tags, artworkUrl, season, episode ->
                onItemUpdated(title, year, tags, artworkUrl, season, episode, item)
                editingItem = null
            },
            onApply = { title, year, tags, artworkUrl, season, episode -> onItemUpdated(title, year, tags, artworkUrl, season, episode, item) },
            onClear = {
                onClearInfo(item)
                editingItem = null
            },
            // Looked up by what's typed in the dialog (nothing typed: by the file name), not by the
            // title the item had — a wrong title would just find the same wrong match.
            onFetchInfo = onFetchInfo?.let { fetch ->
                { t, y, season, episode, sources ->
                    fetch(item.copy(title = t.trim().ifEmpty { null }, year = y.trim().ifEmpty { null }, season = season, episode = episode), sources)
                    editingItem = null
                }
            }
        )
    }
}

private fun kindIcon(kind: MediaKind) = when (kind) {
    MediaKind.VIDEO -> Icons.Rounded.Movie
    MediaKind.AUDIO -> Icons.Rounded.MusicNote
    MediaKind.IMAGE -> Icons.Rounded.Image
    MediaKind.GAME -> Icons.Rounded.SportsEsports
    MediaKind.OTHER -> Icons.Rounded.Description
}

/** A stable, muted colour pair for files without artwork (same as Home's posters). */
private fun placeholder(seed: String): Brush {
    val hue = ((seed.hashCode().toLong() and 0xffffffffL) % 360).toFloat()
    return Brush.verticalGradient(listOf(Color.hsl(hue, 0.32f, 0.30f), Color.hsl((hue + 30f) % 360f, 0.40f, 0.09f)))
}

@Composable
private fun SectionHeader(title: String, count: Int) {
    Row(Modifier.padding(start = 4.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.width(8.dp))
        Text("$count", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A folder: coral folder badge, its name and how many files are inside. Focus = coral outline. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderTile(
    name: String,
    count: Int?,
    excluded: Boolean,
    unconfirmed: Boolean,
    scanning: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    modifier: Modifier
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier
            .onFocusChanged { focused = it.hasFocus }
            .scale(if (focused) 1.04f else 1f)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .border(if (focused) 3.dp else 1.dp, if (focused) Coral else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), shape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .alpha(if (excluded || unconfirmed) 0.5f else 1f)
            .padding(12.dp)
    ) {
        Box(
            Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(if (unconfirmed) MaterialTheme.colorScheme.surfaceVariant else Coral.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                if (excluded) Icons.Rounded.Block else Icons.Rounded.Folder,
                contentDescription = if (excluded) "Excluded from scans" else null,
                tint = if (unconfirmed) MaterialTheme.colorScheme.onSurfaceVariant else Coral,
                modifier = Modifier.size(24.dp)
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        Text(
            when {
                excluded -> "Not scanned"
                count == null -> "Folder"
                // From the last run, not found again yet: being checked, or its share couldn't be read.
                unconfirmed -> "$count item${if (count == 1) "" else "s"} · ${if (scanning) "checking…" else "not rechecked"}"
                else -> "$count item${if (count == 1) "" else "s"}"
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** A file as a poster (artwork, or a tinted card with its kind), with Info and Copy on the art. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileTile(
    item: MediaItem,
    copying: Boolean,
    unconfirmed: Boolean,
    copyProgress: Float?,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    onCopy: (() -> Unit)?,
    modifier: Modifier
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    // An episode (set in edit info, or by its file name): "S01E02 · Episode name".
    val isEpisode = (item.season != null && item.episode != null) || (item.kind == MediaKind.VIDEO && episodeInfoOf(item.name) != null)
    val label = if (isEpisode) displayTitle(item) else item.title ?: item.name.substringBeforeLast('.')
    Column(modifier.onFocusChanged { focused = it.hasFocus }.alpha(if (unconfirmed && !focused) 0.55f else 1f)) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(if (item.kind == MediaKind.VIDEO) 2f / 3f else 1f)
                .scale(if (focused) 1.04f else 1f)
                .clip(shape)
                .then(if (item.artworkUrl == null) Modifier.background(placeholder(label)) else Modifier.background(MaterialTheme.colorScheme.surfaceContainer))
                .border(if (focused) 3.dp else 0.dp, if (focused) Coral else Color.Transparent, shape)
                // Long press: edit info.
                .combinedClickable(onClick = onOpen, onLongClick = onEdit)
        ) {
            if (item.artworkUrl != null) {
                AsyncImage(
                    model = item.artworkUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize()
                )
            } else {
                Icon(
                    kindIcon(item.kind),
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.35f),
                    modifier = Modifier.align(Alignment.Center).size(36.dp)
                )
                Text(
                    label,
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.BottomStart).padding(8.dp)
                )
            }
            TileButton(Icons.Rounded.Info, "Edit info", onEdit, Modifier.align(Alignment.TopStart))
            if (onCopy != null && !copying) TileButton(Icons.Rounded.ContentCopy, "Copy to…", onCopy, Modifier.align(Alignment.TopEnd))
            if (copying) {
                Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        if (copyProgress != null) {
                            CircularProgressIndicator(progress = { copyProgress }, modifier = Modifier.size(32.dp), color = Color.White, strokeWidth = 3.dp)
                            Text("${(copyProgress * 100).toInt()}%", color = Color.White, style = MaterialTheme.typography.labelMedium)
                        } else {
                            CircularProgressIndicator(modifier = Modifier.size(32.dp), color = Color.White, strokeWidth = 3.dp)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
        Text(
            (item.year?.let { "$it · " } ?: "") + "${item.extension.uppercase()} · ${formatSize(item.sizeBytes)}",
            maxLines = 1,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** A small round button on a poster's corner. */
@Composable
private fun TileButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit, modifier: Modifier) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier
            .padding(6.dp)
            .size(30.dp)
            .clip(CircleShape)
            .background(if (focused) Coral else Color.Black.copy(alpha = 0.55f))
            .onFocusChanged { focused = it.isFocused }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = label, tint = Color.White, modifier = Modifier.size(17.dp))
    }
}
