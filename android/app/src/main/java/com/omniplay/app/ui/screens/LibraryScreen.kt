package com.omniplay.app.ui.screens

import androidx.compose.material3.TextButton

import androidx.compose.foundation.background

import androidx.compose.ui.draw.clip

import androidx.compose.ui.text.font.FontWeight

import androidx.compose.foundation.layout.PaddingValues

import androidx.compose.material3.ButtonDefaults

import androidx.compose.foundation.shape.RoundedCornerShape

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.ui.text.input.ImeAction
import com.omniplay.app.model.SearchResultItem
import com.omniplay.app.model.SiteProfile
import com.omniplay.app.ui.components.SearchResultRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.omniplay.app.ui.components.AppTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.omniplay.app.model.MediaItem
import com.omniplay.app.model.MediaKind
import com.omniplay.app.model.MediaSourceType
import com.omniplay.app.ui.LibraryViewModel
import com.omniplay.app.ui.components.FolderPickerDialog
import com.omniplay.app.ui.components.MediaBrowser
import com.omniplay.app.ui.components.TagFilterChips

/**
 * Local folders and network shares live in one browsable library here (see MediaBrowser's "Local"
 * + per-share top-level grouping). Tapping a local item opens it with the OS's default app; tapping
 * a network item streams it live in-app. Every item has "Copy to…" (any folder on this device or a
 * network share), which runs in the background; progress shows on the tile and in Downloads.
 */
@Composable
fun LibraryScreen(
    viewModel: LibraryViewModel,
    isTv: Boolean,
    onPickImage: (onPicked: (String) -> Unit) -> Unit,
    /** Home (Cinema rows) or Folders — chosen from the menu. */
    showFolders: Boolean = false,
    onOpenTv: () -> Unit = {},
    onOpenFolders: () -> Unit = {}
) {
    val context = LocalContext.current
    val items by viewModel.libraryItems.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val copyingItemId by viewModel.copyingItemId.collectAsState()
    val copyProgress by viewModel.copyProgress.collectAsState()
    var copyingFrom by remember { mutableStateOf<MediaItem?>(null) }
    val castTarget by viewModel.castTarget.collectAsState()
    val scanningLocal by viewModel.isScanningLocal.collectAsState()
    val scanningNetwork by viewModel.isScanningNetwork.collectAsState()
    var filter by remember { mutableStateOf("") }
    var selectedTags by remember { mutableStateOf(listOf<String>()) }
    // Search sites: the term last sent with the Search button (null = no site search shown), and
    // which sites to ask (empty = all of them).
    var webQuery by remember { mutableStateOf<String?>(null) }
    var webSites by remember { mutableStateOf(setOf<String>()) }
    var sendingResult by remember { mutableStateOf<SearchResultItem?>(null) }
    val webResults by viewModel.searchResults.collectAsState()
    val searching by viewModel.isSearching.collectAsState()
    val downloadingUrl by viewModel.downloadingUrl.collectAsState()
    // Phone: the search box shows once the top bar's Search is tapped (or while something is typed).
    val searchOpen by viewModel.librarySearchOpen.collectAsState()
    // Home's "On now": what's on the last 3 channels you watched.
    val tvGuide = remember { com.omniplay.app.di.ServiceLocator.tvGuide }
    val nowOn by tvGuide.nowOn.collectAsState()
    val tvTuning by tvGuide.tuning.collectAsState()
    LaunchedEffect(showFolders) { if (!showFolders) tvGuide.refreshNowOn() }
    // "Continue watching": re-read whenever the player closes or the library changes.
    val resumeStore = remember { com.omniplay.app.playback.ResumeStore(context) }
    val playback by viewModel.playback.collectAsState()
    val resumeEntries = remember(playback == null, items) { resumeStore.list() }
    val finishedEntries = remember(playback == null, items) { resumeStore.finished() }
    // Progress for "Fetch" started from an item's edit dialog.
    val fetchingArtwork by viewModel.isFetchingArtwork.collectAsState()
    val scanEvents by viewModel.scanEvents.collectAsState()
    val showScanDialog by viewModel.showScanDialog.collectAsState()
    if (showScanDialog) {
        com.omniplay.app.ui.components.ScanProgressDialog(
            running = fetchingArtwork,
            events = scanEvents,
            onCancel = { viewModel.cancelFetchInfo() },
            onClose = { viewModel.dismissScanDialog() }
        )
    }

    // Typing filters the library as you go; the Search button (or the keyboard's search key) also
    // asks the search sites, and their results are listed below the library's.
    fun searchSites() {
        val term = filter.trim()
        if (term.isEmpty()) return
        if (settings.siteProfiles.isEmpty()) {
            viewModel.showMessage("Add a search site in Settings to search for things to download.")
            return
        }
        webQuery = term
        viewModel.search(term, webSites)
    }

    fun onSearchTextChange(text: String) {
        filter = text
        if (text.isBlank() && webQuery != null) {
            webQuery = null
            viewModel.clearSearch()
        }
    }

    sendingResult?.let { result ->
        com.omniplay.app.ui.components.SendToDialog(
            viewModel = viewModel,
            source = result.downloadUrl,
            title = result.title,
            onDismiss = { sendingResult = null },
            onSent = { message ->
                sendingResult = null
                viewModel.showMessage(message)
            },
            onHere = {
                sendingResult = null
                viewModel.download(result)
            }
        )
    }

    val query = webQuery
    val siteResults: (LazyGridScope.() -> Unit)? = if (query == null) null else fun LazyGridScope.() {
        item(key = "web-header", span = { GridItemSpan(maxLineSpan) }) {
            SiteSearchHeader(
                query = query,
                searching = searching,
                count = webResults.size,
                sites = settings.siteProfiles,
                selected = webSites,
                onToggleSite = { id ->
                    webSites = if (id in webSites) webSites - id else webSites + id
                    viewModel.search(query, webSites)
                }
            )
        }
        itemsIndexed(webResults, key = { i, r -> "web:$i:${r.downloadUrl}" }, span = { _, _ -> GridItemSpan(maxLineSpan) }) { _, result ->
            SearchResultRow(
                result = result,
                downloadingUrl = downloadingUrl,
                // Asks first: this device or another one.
                onDownload = { sendingResult = it },
                onOpenInOtherApp = { viewModel.openInOtherApp(it) }
            )
        }
    }

    val filterRequester = remember { FocusRequester() }

    // Long press on a Home poster: its edit-info dialog (same as in Folders).
    var homeEditing by remember { mutableStateOf<MediaItem?>(null) }
    homeEditing?.let { editing ->
        // The latest copy, so Apply / Fetch show what changed.
        val item = items.firstOrNull { it.id == editing.id } ?: editing
        com.omniplay.app.ui.components.MediaDetailsDialog(
            item = item,
            allTags = remember(items) { items.flatMap { it.tags }.distinct().sorted() },
            onPickImage = onPickImage,
            onDismiss = { homeEditing = null },
            onSave = { title, year, tags, artworkUrl, season, episode ->
                viewModel.updateItemMetadata(title, year, tags, artworkUrl, item, season, episode)
                homeEditing = null
            },
            onApply = { title, year, tags, artworkUrl, season, episode -> viewModel.updateItemMetadata(title, year, tags, artworkUrl, item, season, episode) },
            onClear = {
                viewModel.clearItemMetadata(item)
                homeEditing = null
            },
            onFetchInfo = { t, y, season, episode, sources ->
                viewModel.fetchInfo(
                    setOf(item.id), force = true,
                    searchAs = listOf(item.copy(title = t.trim().ifEmpty { null }, year = y.trim().ifEmpty { null }, season = season, episode = episode)),
                    sources = sources
                )
                homeEditing = null
            }
        )
    }

    copyingFrom?.let { item ->
        FolderPickerDialog(
            title = "Copy \"${item.title ?: item.name}\" to…",
            confirmLabel = "Copy here",
            settings = settings,
            viewModel = viewModel,
            onPick = { target ->
                viewModel.copyItem(item, target)
                copyingFrom = null
            },
            onDismiss = { copyingFrom = null }
        )
    }

    // The top bar: Home/Folders, then Search (filters as you type; the button also asks the search sites).
    val searchBar: @Composable () -> Unit = {
        if (isTv) {
            // TV: one line — Home/Folders, then the Search box (press OK to type) + search-sites button.
            androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                AppTextField(
                    value = filter,
                    onValueChange = ::onSearchTextChange,
                    placeholder = { Text("Search") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { searchSites() }),
                    modifier = Modifier.width(280.dp).focusRequester(filterRequester)
                )
                IconButton(onClick = { searchSites() }, enabled = filter.isNotBlank() && !searching) {
                    Icon(Icons.Filled.Search, contentDescription = "Search sites")
                }
            }
        } else {
            // Phone: full-width Search, opened from the top bar's Search button.
            if (searchOpen || filter.isNotBlank()) Column(Modifier.fillMaxWidth()) {
                LaunchedEffect(Unit) { if (filter.isBlank()) runCatching { filterRequester.requestFocus() } }
                androidx.compose.foundation.layout.Row(
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    AppTextField(
                        value = filter,
                        onValueChange = ::onSearchTextChange,
                        placeholder = { Text("Search your library") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { searchSites() }),
                        modifier = Modifier.weight(1f).focusRequester(filterRequester)
                    )
                    IconButton(onClick = { searchSites() }, enabled = filter.isNotBlank() && !searching) {
                        Icon(Icons.Filled.Search, contentDescription = "Search sites")
                    }
                }
            }
        }
    }

    val playFromHome: (MediaItem) -> Unit = { item ->
        when {
            item.kind == MediaKind.GAME -> com.omniplay.app.games.Games.launch(context, item)
            castTarget != null && item.kind != MediaKind.OTHER -> viewModel.castItem(item)
            item.sourceType == MediaSourceType.NETWORK -> viewModel.playNetworkItem(item)
            else -> viewModel.playLocalItem(context, item)
        }
    }

    // TV: a show picked on Home has its own full screen. Home's scroll position is kept for Back.
    val openShow by viewModel.openShow.collectAsState()
    var returnToShow by remember { mutableStateOf<String?>(null) }
    val homeState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    openShow?.takeIf { isTv && !showFolders }?.let { show ->
        ShowScreen(
            show = show,
            items = items,
            resume = resumeEntries,
            finished = finishedEntries,
            tmdbApiKey = settings.tmdbApiKey,
            shares = settings.networkShares,
            active = playback == null,
            onPlay = playFromHome,
            onEdit = { homeEditing = it },
            onBack = {
                returnToShow = show
                viewModel.closeShow()
            }
        )
        return
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = if (isTv) 8.dp else 12.dp)) {
        // The library re-reads its folders and shares in the background (at launch, and after a
        // scan/copy/download) and fills in as it goes.
        if (scanningLocal || scanningNetwork) {
            Row(Modifier.padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                ScanCount(viewModel)
            }
        }
        if (settings.localFolders.isEmpty() && settings.networkShares.isEmpty()) {
            Text(
                "Nothing configured yet. Add a local folder or an SMB share in Settings — it's scanned automatically.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        // Phone: one search box above Home and the results, so typing the first letter (which
        // switches from Home's rows to the results) keeps the same box, its focus and the keyboard.
        if (!isTv) searchBar()
        if (!showFolders && filter.isBlank() && selectedTags.isEmpty()) {
            if (isTv) Row(verticalAlignment = Alignment.CenterVertically) { searchBar() }
            Spacer(Modifier.height(10.dp))
            // Back closes an open, empty search box first.
            androidx.activity.compose.BackHandler(enabled = !isTv && searchOpen) { viewModel.closeLibrarySearch() }
            val audioState by com.omniplay.app.di.ServiceLocator.audioLibrary.state.collectAsState()
            homeState.SaveableStateProvider("home") { com.omniplay.app.ui.components.CinemaHome(
                items = items,
                resume = resumeEntries,
                isTv = isTv,
                finished = finishedEntries,
                nowOn = nowOn,
                tuningChannel = tvTuning,
                onWatchChannel = { ch ->
                    if (tvGuide.castTarget.value != null) tvGuide.castChannel(ch.id, ch.name) else tvGuide.watch(ch.id, ch.name)
                },
                onOpenGuide = onOpenTv,
                onPlay = playFromHome,
                onOpenShow = { show -> if (isTv) viewModel.openShow(show) else onSearchTextChange(show) },
                returnToShow = returnToShow,
                onReturned = { returnToShow = null },
                onEdit = { homeEditing = it },
                onOpenFolderOf = { song ->
                    viewModel.openFolder(com.omniplay.app.ui.components.segmentsForItem(song, settings))
                    onOpenFolders()
                },
                onViewImage = { item -> if (castTarget != null) viewModel.castItem(item) else viewModel.viewImage(item) },
                imageModel = { com.omniplay.app.artwork.imageModel(it, settings.networkShares) },
                audioContinue = audioState.let { com.omniplay.app.di.ServiceLocator.audioLibrary.continueListening(it) },
                savedStations = audioState.stations,
                modifier = Modifier.weight(1f).fillMaxWidth()
            ) }
        } else {
        // Came from Home (a show, or a search): Back — or this button — returns there.
        val fromHome = !showFolders && (filter.isNotBlank() || selectedTags.isNotEmpty())
        androidx.activity.compose.BackHandler(enabled = fromHome) {
            onSearchTextChange("")
            selectedTags = emptyList()
            viewModel.closeLibrarySearch()
        }
        if (fromHome) {
            TextButton(onClick = { onSearchTextChange(""); selectedTags = emptyList() }) { Text("‹  Home") }
        }
        MediaBrowser(
            items = items,
            settings = settings,
            filter = filter,
            tagFilter = selectedTags,
            onOpen = { item: MediaItem ->
                when {
                    // Games play in the app's emulator (not on a TV).
                    item.kind == MediaKind.GAME -> com.omniplay.app.games.Games.launch(context, item)
                    // A TV is chosen with the Cast button: play it there instead.
                    castTarget != null && item.kind != MediaKind.OTHER -> viewModel.castItem(item)
                    // Pictures are shown in the app (local or on a share).
                    item.kind == MediaKind.IMAGE -> viewModel.viewImage(item)
                    item.sourceType == MediaSourceType.NETWORK -> viewModel.playNetworkItem(item)
                    item.kind == MediaKind.VIDEO || item.kind == MediaKind.AUDIO -> viewModel.playLocalItem(context, item)
                    else -> viewModel.openLocalItem(context, item)
                }
            },
            onItemUpdated = { title, year, tags, artworkUrl, season, episode, item ->
                viewModel.updateItemMetadata(title, year, tags, artworkUrl, item, season, episode)
            },
            onClearInfo = { item -> viewModel.clearItemMetadata(item) },
            onPickImage = onPickImage,
            onCopy = { copyingFrom = it },
            copyingItemId = copyingItemId,
            copyProgress = copyProgress,
            // Passed as State and read inside the browser: its once-a-second updates during a scan
            // then only redraw the folder grid, not this whole screen.
            confirmedIds = viewModel.confirmedIds.collectAsState(),
            scanning = scanningLocal || scanningNetwork,
            isTv = isTv,
            filterField = { if (isTv) searchBar() },
            tagChips = {
                TagFilterChips(
                    items = items,
                    selectedTags = selectedTags,
                    onToggleTag = { tag -> selectedTags = if (tag in selectedTags) selectedTags - tag else selectedTags + tag }
                )
            },
            topBarFirst = filterRequester,
            gridFooter = siteResults,
            onFetchInfo = { item, sources -> viewModel.fetchInfo(setOf(item.id), force = true, searchAs = listOf(item), sources = sources) },
            onFetchFolderInfo = { ids, o -> viewModel.fetchInfo(ids, o.force, sources = o.sources) },
            onSetFolderExcluded = { key, excluded -> viewModel.setFolderExcluded(key, excluded) },
            openPath = viewModel.openFolderPath.collectAsState().value,
            onOpenPathShown = { viewModel.folderOpened() },
            modifier = Modifier.weight(1f)
        )
        }
        if (!isTv) com.omniplay.app.ui.components.CastBar(viewModel, Modifier.padding(top = 6.dp))
    }
}

/** Heading above the search-site results: what was searched, how it went, and which sites to ask. */
@Composable
private fun SiteSearchHeader(
    query: String,
    searching: Boolean,
    count: Int,
    sites: List<SiteProfile>,
    selected: Set<String>,
    onToggleSite: (String) -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
        HorizontalDivider()
        Spacer(Modifier.height(10.dp))
        Text("From your search sites", style = MaterialTheme.typography.titleSmall)
        Text(
            when {
                searching -> "Searching for \"$query\"… (slow sites can take up to 2 minutes)"
                count == 0 -> "No results for \"$query\"."
                else -> "$count result${if (count == 1) "" else "s"} for \"$query\""
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (sites.size > 1) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                sites.forEach { site ->
                    FilterChip(selected = site.id in selected, onClick = { onToggleSite(site.id) }, label = { Text(site.label) })
                }
            }
            Text(
                if (selected.isEmpty()) "Asking every site — tap to pick some." else "Asking ${selected.size} of ${sites.size} sites.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** "Scanning… N found": reads the counter itself, so it ticking up only redraws this line. */
@Composable
private fun ScanCount(viewModel: LibraryViewModel) {
    val scanFound by viewModel.scanFound.collectAsState()
    val scanTotal by viewModel.scanTotal.collectAsState()
    Text(
        when {
            scanTotal > 0 -> "Scanning… $scanFound/${maxOf(scanTotal, scanFound)}"
            scanFound > 0 -> "Scanning… $scanFound found"
            else -> "Scanning…"
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}
