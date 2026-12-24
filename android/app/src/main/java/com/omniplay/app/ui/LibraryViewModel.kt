package com.omniplay.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.omniplay.app.di.ServiceLocator
import com.omniplay.app.model.AppSettings
import com.omniplay.app.model.LocalFolder
import com.omniplay.app.model.MediaItem
import com.omniplay.app.model.MediaKind
import com.omniplay.app.model.MediaMetadata
import com.omniplay.app.model.MediaSourceType
import com.omniplay.app.model.NetworkShare
import com.omniplay.app.model.ScanProgressEvent
import com.omniplay.app.model.SearchResultItem
import com.omniplay.app.model.SiteProfile
import com.omniplay.app.model.TransferTarget
import com.omniplay.app.torrent.TorrentSnapshot
import com.omniplay.app.transfer.CopyJob
import com.omniplay.app.transfer.CopyState
import com.omniplay.app.transfer.Delivery
import com.omniplay.app.network.SmbContextFactory
import com.omniplay.app.network.SmbDataSource
import com.omniplay.app.network.SmbSidecar
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

data class PlaybackRequest(
    val item: MediaItem,
    val streamUrl: String,
    val dataSourceFactory: DataSource.Factory,
    /** Streams from an SMB share (the player shows network speed for these). */
    val isNetwork: Boolean
)

class LibraryViewModel : ViewModel() {
    private val settingsRepo = ServiceLocator.settingsRepository
    private val mediaStoreScanner = ServiceLocator.mediaStoreScanner
    private val localFolderScanner = ServiceLocator.localFolderScanner
    private val artworkFetcher = ServiceLocator.artworkFetcher
    private val itemCache = ServiceLocator.itemCacheRepository
    private val smbBrowser = ServiceLocator.smbShareBrowser
    private val transfers = ServiceLocator.transferManager
    private val transferStorage = ServiceLocator.transferStorage
    private val remote = ServiceLocator.remoteManager
    private val castManager = ServiceLocator.castManager

    /** The TV chosen with the Cast button (tapping an item plays it there), and what's playing on it. */
    val castTarget: StateFlow<com.omniplay.app.cast.CastTarget?> = castManager.target
    val castState: StateFlow<com.omniplay.app.cast.CastUiState?> = castManager.state

    suspend fun discoverCastTargets() = castManager.discover()

    fun selectCastTarget(target: com.omniplay.app.cast.CastTarget?) = castManager.selectTarget(target)

    fun castItem(item: MediaItem) = castManager.cast(item)

    fun castControl(action: String, value: Double = 0.0) = castManager.control(action, value)

    fun stopCasting() = castManager.stopCasting()
    private val siteSearch = ServiceLocator.siteSearchRepository
    private val torrentHandoff = ServiceLocator.torrentHandoff

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _localItems = MutableStateFlow<List<MediaItem>>(emptyList())
    val localItems: StateFlow<List<MediaItem>> = _localItems.asStateFlow()

    private val _networkItems = MutableStateFlow<List<MediaItem>>(emptyList())
    val networkItems: StateFlow<List<MediaItem>> = _networkItems.asStateFlow()

    /** Local and network items combined into one browsable library (see MediaBrowser's "Local" + per-share top-level grouping). */
    val libraryItems: StateFlow<List<MediaItem>> =
        combine(_localItems, _networkItems) { local, network -> local + network }
            .flowOn(kotlinx.coroutines.Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _searchResults = MutableStateFlow<List<SearchResultItem>>(emptyList())
    val searchResults: StateFlow<List<SearchResultItem>> = _searchResults.asStateFlow()

    /**
     * Every item a scan has found since the app opened. The rest of the library comes from the
     * last run's cache and isn't confirmed yet: Folders shows it dimmed until it is.
     */
    private val _confirmedIds = MutableStateFlow<Set<String>>(emptySet())
    val confirmedIds: StateFlow<Set<String>> = _confirmedIds.asStateFlow()

    private val _isScanningLocal = MutableStateFlow(false)
    val isScanningLocal: StateFlow<Boolean> = _isScanningLocal.asStateFlow()

    private val _isScanningNetwork = MutableStateFlow(false)
    val isScanningNetwork: StateFlow<Boolean> = _isScanningNetwork.asStateFlow()

    private val _scanFound = MutableStateFlow(0)
    /** Media files found so far by the running background scan (the Library's "Scanning…" line). */
    val scanFound: StateFlow<Int> = _scanFound.asStateFlow()
    private val _scanTotal = MutableStateFlow(0)
    /** How many the library had from the last run for what's being scanned ("215/269"); 0 = unknown. */
    val scanTotal: StateFlow<Int> = _scanTotal.asStateFlow()

    // A copy/download that lands while a scan is running asks for one more pass afterwards.
    @Volatile private var rescanLocalAfter = false
    @Volatile private var rescanNetworkAfter = false

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    private val _downloadingUrl = MutableStateFlow<String?>(null)
    val downloadingUrl: StateFlow<String?> = _downloadingUrl.asStateFlow()

    /** In-app torrent downloads, newest first. */
    val torrents: StateFlow<List<TorrentSnapshot>> = transfers.torrents

    /** Finished downloads being saved to their destination right now, by torrent id. */
    val deliveries: StateFlow<Map<String, Delivery>> = transfers.deliveries

    /** "Copy to…" jobs (running, queued, and finished ones until cleared). */
    val copies: StateFlow<List<CopyJob>> = transfers.copies

    /** The item being copied right now, for the progress overlay on its tile. */
    val copyingItemId: StateFlow<String?> = transfers.copies
        .map { jobs -> jobs.firstOrNull { it.state == CopyState.RUNNING }?.item?.id }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** 0f..1f for [copyingItemId]; null while its size is unknown. */
    val copyProgress: StateFlow<Float?> = transfers.copies
        .map { jobs -> jobs.firstOrNull { it.state == CopyState.RUNNING }?.let { if (it.totalBytes > 0) it.copiedBytes.toFloat() / it.totalBytes else null } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _addingTorrent = MutableStateFlow(false)
    val addingTorrent: StateFlow<Boolean> = _addingTorrent.asStateFlow()

    private val _shareTestResult = MutableStateFlow<String?>(null)
    val shareTestResult: StateFlow<String?> = _shareTestResult.asStateFlow()

    private val _isFetchingArtwork = MutableStateFlow(false)
    val isFetchingArtwork: StateFlow<Boolean> = _isFetchingArtwork.asStateFlow()

    /** Live, per-item progress for the fetch-progress dialog — see fetchInfo(). Not persisted. */
    private val _scanEvents = MutableStateFlow<List<ScanProgressEvent>>(emptyList())
    val scanEvents: StateFlow<List<ScanProgressEvent>> = _scanEvents.asStateFlow()

    /** Whether the fetch-progress dialog should be shown — stays true after the scan finishes, until dismissScanDialog(). */
    private val _showScanDialog = MutableStateFlow(false)
    val showScanDialog: StateFlow<Boolean> = _showScanDialog.asStateFlow()

    /** Checked by fetchForLibrary before starting each new item; cancelFetchInfo() sets it. Reset at the start of each fetchInfo() call. */
    @Volatile
    private var scanCancelled = false

    /** The Library's search box, opened from the top bar's Search button (phone). */
    private val _librarySearchOpen = MutableStateFlow(false)
    val librarySearchOpen: StateFlow<Boolean> = _librarySearchOpen.asStateFlow()
    /** A folder for the Folders view to open (a music folder picked on Home); consumed once shown. */
    private val _openFolderPath = MutableStateFlow<List<String>?>(null)
    val openFolderPath: StateFlow<List<String>?> = _openFolderPath.asStateFlow()
    fun openFolder(path: List<String>) { _openFolderPath.value = path }
    fun folderOpened() { _openFolderPath.value = null }

    /** TV: the show whose screen is open (null = none). It takes the whole screen, menu included. */
    private val _openShow = MutableStateFlow<String?>(null)
    val openShow: StateFlow<String?> = _openShow.asStateFlow()
    fun openShow(show: String) { _openShow.value = show }
    fun closeShow() { _openShow.value = null }

    fun toggleLibrarySearch() { _librarySearchOpen.value = !_librarySearchOpen.value }
    fun closeLibrarySearch() { _librarySearchOpen.value = false }

    private val _playback = MutableStateFlow<PlaybackRequest?>(null)
    val playback: StateFlow<PlaybackRequest?> = _playback.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    init {
        viewModelScope.launch {
            settingsRepo.settingsFlow.collect { _settings.value = it }
        }
        // "Started X on TV" / "Started X, sent from Phone".
        viewModelScope.launch { remote.events.collect { _errorMessage.value = it } }
        // Every message the app pops up goes to the log too, so "it showed an error" can be traced.
        viewModelScope.launch { _errorMessage.collect { msg -> if (msg != null) com.omniplay.app.log.AppLog.log("message", msg) } }
        // New files landed in a library folder or share (a copy, or a finished download): rescan it.
        viewModelScope.launch {
            transfers.libraryChanged.collect { target ->
                when (target.type) {
                    TransferTarget.FOLDER -> scanLocal()
                    TransferTarget.SHARE -> scanNetwork()
                }
            }
        }
        // On launch: show the library as it was last time straight away, then re-read every folder
        // and share in the background, all at once, filling the library in as items are found.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            val initial = settingsRepo.settingsFlow.first()
            _settings.value = initial
            restoreCachedLibrary(initial)
            prefetchArtwork()
            scanLocal()
            scanNetwork()
        }
    }

    /** The library from the last run (only folders/shares still configured), shown before the scan. */
    private suspend fun restoreCachedLibrary(settings: AppSettings) {
        val cached = runCatching { itemCache.load().values }.getOrNull() ?: return
        if (cached.isEmpty()) return
        val folderIds = settings.localFolders.mapTo(HashSet()) { it.id }
        val shareIds = settings.networkShares.mapTo(HashSet()) { it.id }
        if (_localItems.value.isEmpty()) {
            _localItems.value = cached.filter {
                it.sourceType == MediaSourceType.LOCAL && (if (folderIds.isEmpty()) it.folderId == null else it.folderId in folderIds)
            }
        }
        if (_networkItems.value.isEmpty()) {
            _networkItems.value = cached.filter { it.sourceType == MediaSourceType.NETWORK && it.shareId in shareIds }
        }
    }

    /**
     * Runs [scan], adding what it reports to [target] a few times a second — merged with what the
     * library (or the cache) already knew about each item, so fetched artwork/info is kept. Returns
     * how many items it found.
     */
    private suspend fun streamScan(
        target: MutableStateFlow<List<MediaItem>>,
        cache: Map<String, MediaItem>,
        scan: suspend (onBatch: (List<MediaItem>) -> Unit) -> Unit
    ): Int = coroutineScope {
        val buffer = ConcurrentLinkedQueue<MediaItem>()
        val count = AtomicInteger()
        val pending = AtomicInteger()
        fun flush() {
            // The "N found" counter moves with each flush, not each folder (that redrew the screen constantly).
            pending.getAndSet(0).takeIf { it > 0 }?.let { n -> _scanFound.update { it + n } }
            val batch = ArrayList<MediaItem>()
            while (true) batch += buffer.poll() ?: break
            if (batch.isEmpty()) return
            _confirmedIds.update { it + batch.map { item -> item.id } }
            target.update { list ->
                val current = list.associateBy { it.id }
                val known = batch.mapNotNull { b -> (current[b.id] ?: cache[b.id])?.let { b.id to it } }.toMap()
                val merged = itemCache.mergeWithCache(batch, known)
                val byId = merged.associateBy { it.id }
                list.map { byId[it.id] ?: it } + merged.filter { it.id !in current }
            }
        }
        val ticker = launch {
            while (true) {
                // Each flush redraws Home: a few times a second is plenty and keeps a TV box responsive.
                delay(1000)
                flush()
            }
        }
        try {
            scan { batch ->
                buffer.addAll(batch)
                count.addAndGet(batch.size)
                pending.addAndGet(batch.size)
            }
        } finally {
            ticker.cancel()
            flush()
        }
        count.get()
    }

    /**
     * Downloads the library's artwork into the on-device cache in the background (only what
     * isn't there yet), so posters show at once when browsing — on a TV box too.
     */
    private var prefetchJob: kotlinx.coroutines.Job? = null

    private fun prefetchArtwork() {
        val app = ServiceLocator.context
        val loader = coil.Coil.imageLoader(app)
        val urls = (_localItems.value + _networkItems.value).mapNotNull { it.artworkUrl }
            .filter { it.startsWith("http") }.distinct()
        // One run at a time (a new one replaces it), four downloads at once.
        prefetchJob?.cancel()
        prefetchJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val disk = loader.diskCache ?: return@launch
            val missing = urls.filter { url -> disk.openSnapshot(url)?.use { false } ?: true }
            val permits = kotlinx.coroutines.sync.Semaphore(4)
            kotlinx.coroutines.coroutineScope {
                for (url in missing) launch {
                    permits.withPermit {
                        loader.execute(
                            coil.request.ImageRequest.Builder(app).data(url)
                                .memoryCachePolicy(coil.request.CachePolicy.DISABLED)
                                .size(coil.size.Size.ORIGINAL)
                                .build()
                        )
                    }
                }
            }
        }
    }

    /** Drops [target]'s items from one folder/share that a complete scan of it didn't find. */
    private fun prune(target: MutableStateFlow<List<MediaItem>>, seenIds: Set<String>, belongs: (MediaItem) -> Boolean) {
        target.update { list -> list.filter { !belongs(it) || it.id in seenIds } }
    }

    private suspend fun saveLibraryCache() = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
        runCatching { itemCache.save(_localItems.value + _networkItems.value) }
    }

    /** Other devices found on the library's shares, most recently seen first. */
    suspend fun remoteDevices(): List<com.omniplay.app.remote.RemoteDevice> = remote.devices()

    /** Starts a download on another device; returns the message to show. */
    suspend fun sendTo(device: com.omniplay.app.remote.RemoteDevice, source: String, title: String?): String {
        val name = remote.send(device, source, title)
        return "Sent \"$name\" to ${device.name}." + if (device.isOnline()) "" else " It starts next time the app is open there."
    }

    fun thisDeviceName(): String = remote.deviceName(_settings.value)

    fun showMessage(message: String) {
        _errorMessage.value = message
    }

    /** Starts an in-app download from a magnet link, info hash, http(s) .torrent link, or .torrent file bytes. Returns true if it was added. */
    suspend fun addTorrent(source: Any): Boolean {
        _addingTorrent.value = true
        return try {
            val added = transfers.addTorrent(source)
            _errorMessage.value = "Downloading \"${added.name}\" — see Downloads."
            true
        } catch (e: Exception) {
            _errorMessage.value = e.message ?: "Couldn't add that download."
            false
        } finally {
            _addingTorrent.value = false
        }
    }

    fun pauseTorrent(id: String) = transfers.pause(id)

    fun resumeTorrent(id: String) = transfers.resume(id)

    fun removeTorrent(id: String, deleteFiles: Boolean) = transfers.remove(id, deleteFiles)

    fun retryTorrentSave(id: String) = transfers.retryDelivery(id)

    fun setTorrentTarget(target: TransferTarget) = viewModelScope.launch { settingsRepo.updateTorrentTarget(target) }

    fun copyItem(item: MediaItem, target: TransferTarget) {
        transfers.copy(item, target)
        _errorMessage.value = "Copying \"${item.name}\" to ${transferStorage.label(target, _settings.value)}…"
    }

    fun cancelCopy(jobId: String) = transfers.cancelCopy(jobId)

    fun clearFinishedCopies() = transfers.clearFinishedCopies()

    fun transferLabel(target: TransferTarget): String = transferStorage.label(target, _settings.value)

    fun canBrowse(target: TransferTarget): Boolean = transferStorage.canBrowse(target)

    suspend fun listFolders(target: TransferTarget): List<String> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { transferStorage.listFolders(target, _settings.value) }

    suspend fun createFolder(target: TransferTarget, name: String) =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { transferStorage.createFolder(target, _settings.value, name) }

    /** The app came to the front: (re)start the background service if downloads or copies are running. */
    fun onAppForeground() {
        transfers.start()
        transfers.updateService()
    }

    fun clearError() {
        _errorMessage.value = null
    }

    /**
     * Scoped to the configured folders when there are any; falls back to a whole-device
     * MediaStore scan otherwise. Every folder is read at the same time, in the background, and the
     * library fills in as items are found — merged with previously-fetched artwork/title/year
     * (keyed by each item's stable, path-derived id) so a rescan never loses what "Fetch artwork &
     * info" found. Items that are gone are only dropped once their folder was read in full, so a
     * folder that can't be read right now keeps its items. Runs at launch, from Settings' Scan
     * button ([announce]: say how many were found) and after a copy/download into a folder.
     */
    fun scanLocal(announce: Boolean = false) {
        // Check-and-set in one step: scans start from several threads (launch, a finished download…).
        if (!_isScanningLocal.compareAndSet(false, true)) {
            if (announce) showMessage("Already scanning — the Library fills in as it goes.") else rescanLocalAfter = true
            return
        }
        if (!_isScanningNetwork.value) {
            _scanFound.value = 0
            _scanTotal.value = 0
        }
        _scanTotal.update { it + _localItems.value.size }
        // Merging thousands of items is real work: keep it off the main thread so the UI never stalls.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            val folders = _settings.value.localFolders
            val errors = mutableListOf<String>()
            try {
                val cache = runCatching { itemCache.load() }.getOrDefault(emptyMap())
                val found: Int
                if (folders.isEmpty()) {
                    val fresh = runCatching { mediaStoreScanner.scan() }
                        .onFailure { errors += it.message ?: "Couldn't read this device's media." }
                        .getOrNull()
                    if (fresh != null) {
                        _localItems.update { current -> itemCache.mergeWithCache(fresh, cache + current.associateBy { it.id }) }
                        _confirmedIds.update { it + fresh.map { item -> item.id } }
                        _scanFound.update { it + fresh.size }
                    }
                    found = fresh?.size ?: 0
                } else {
                    val folderIds = folders.mapTo(HashSet()) { it.id }
                    // Items from folders since removed in Settings (or from an earlier whole-device scan).
                    _localItems.update { list -> list.filter { it.folderId in folderIds } }
                    found = streamScan(_localItems, cache) { onBatch ->
                        coroutineScope {
                            folders.map { folder ->
                                async {
                                    runCatching { localFolderScanner.scan(folder, onBatch, _settings.value.excludedFolders.toSet(), full = announce) }
                                        .onSuccess { result ->
                                            if (result.complete) prune(_localItems, result.seenIds) { it.folderId == folder.id }
                                            else synchronized(errors) { errors += "Couldn't read ${folder.label}." }
                                        }
                                        .onFailure { e -> synchronized(errors) { errors += "${folder.label}: ${e.message}" } }
                                }
                            }.awaitAll()
                        }
                    }
                }
                saveLibraryCache()
                // Always say when a share couldn't be read: its old files stay listed, which otherwise looks like success.
                if (announce || errors.isNotEmpty()) {
                    showMessage(errors.firstOrNull() ?: "Found $found item${if (found == 1) "" else "s"}. They're in the Library.")
                }
            } finally {
                _isScanningLocal.value = false
            }
            if (rescanLocalAfter) {
                rescanLocalAfter = false
                scanLocal()
            }
        }
    }

    /**
     * Fetches title/year/artwork for every not-yet-checked item (win or lose — see
     * MediaItem.infoFetched) within `itemIds`, local and network combined — via iTunes, falling
     * back to TMDb (video, needs an API key from Settings) or MusicBrainz (audio, no key needed)
     * and then (local video only) a frame pulled from the file itself when iTunes has nothing,
     * which is most of a home library's camera footage/home videos and anything outside iTunes'
     * commercial catalog. Pass null to scan the whole library; the
     * folder-scoped "Fetch" button in MediaBrowser passes just the ids of whatever
     * folder (optionally + its subfolders) the user is currently browsing. Pass `force: true` to
     * re-fetch every item in scope regardless of whether it was already checked, overriding
     * whatever artwork was found before — the user's manual override for a stuck "no match"
     * result. A title/year the item already has (a previous fetch or a manual edit) is used as
     * the search term and always kept — a re-fetch, forced or not, never overwrites it; only
     * artwork can change, and only under force. Persists results to the on-device cache (so they survive rescans and app restarts) and, for
     * network items, as a sidecar uploaded to the share itself (so any other device sees it too).
     *
     * Shows a progress dialog (scanEvents/showScanDialog) with a live, per-item log — including
     * the per-step reason an item came up with nothing (iTunes: no match, TMDb/MusicBrainz: no
     * match either, no frame to fall back to) rather than a silent pass/fail — that the user can cancel
     * mid-run (cancelFetchInfo()) or dismiss once done (dismissScanDialog()). Cancelling stops any
     * further items from starting but keeps whatever was already found for earlier ones.
     */
    fun fetchInfo(
        itemIds: Set<String>? = null,
        force: Boolean = false,
        searchAs: List<MediaItem> = emptyList(),
        sources: com.omniplay.app.model.FetchSources = com.omniplay.app.model.FetchSources()
    ) {
        val run = ++fetchRun
        // Late results of a cancelled (or older) run are ignored.
        val current = { run == fetchRun && !scanCancelled }
        fetchJob = viewModelScope.launch {
            _isFetchingArtwork.value = true
            scanCancelled = false
            _scanEvents.value = emptyList()
            _showScanDialog.value = true
            runCatching {
                val all = _localItems.value + _networkItems.value
                // [searchAs]: these items are looked up by the title/year they carry (an edit
                // dialog's typed values) instead of the library's.
                // A title typed in edit info counts as typed by hand (the fetch keeps it); none = automatic.
                for (typed in searchAs) {
                    val update: (List<MediaItem>) -> List<MediaItem> = { list ->
                        list.map { cur ->
                            if (cur.id != typed.id) cur
                            else {
                                val t = typed.title?.trim().orEmpty()
                                val both = typed.season != null && typed.episode != null
                                val next = cur.copy(
                                    title = t.ifEmpty { null },
                                    titleEdited = t.isNotEmpty() && (cur.titleEdited || t != (cur.title ?: "")),
                                    season = if (both) typed.season else null,
                                    episode = if (both) typed.episode else null
                                )
                                // Another episode now: its old name goes (the fetch finds the new one).
                                if (sameEpisode(cur, next)) next else next.copy(episodeTitle = null)
                            }
                        }
                    }
                    _localItems.update(update)
                    _networkItems.update(update)
                }
                val refreshed = (_localItems.value + _networkItems.value).associateBy { it.id }
                val overrides = searchAs.associate { it.id to (refreshed[it.id] ?: it).copy(year = it.year) }
                val scope = (if (itemIds == null) all else all.filter { it.id in itemIds }).map { overrides[it.id] ?: it }
                // Results as they come in, so Cancel (which stops the run straight away, lookups
                // under way included) still keeps everything found until then.
                val found = java.util.concurrent.ConcurrentHashMap<String, MediaMetadata>()
                try {
                // A separate job, only waited for: a cancelled wait returns at once, even while a
                // lookup is stuck in a slow network call (that one just finishes in the background).
                val work = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                artworkFetcher.fetchForLibrary(
                    scope, _settings.value.networkShares, force,
                    tmdbApiKey = _settings.value.tmdbApiKey,
                    isCancelled = { scanCancelled },
                    onResult = { id, metadata -> if (current()) found[id] = metadata },
                    sources = sources,
                    onProgress = progress@{ event ->
                        if (!current()) return@progress
                        if (event.status == "error") com.omniplay.app.log.AppLog.log("artwork", "${event.itemName}: ${event.error}")
                        event.log.filter { it.result == "error" }.forEach {
                            com.omniplay.app.log.AppLog.log("artwork", "${event.itemName}: ${it.step} failed: ${it.detail}")
                        }
                        _scanEvents.update { prev ->
                            val index = prev.indexOfFirst { it.itemId == event.itemId }
                            if (index >= 0) prev.toMutableList().also { it[index] = event } else prev + event
                        }
                    }
                )
                }
                fetchWork = work
                work.join()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // Cancelled: the items still under way are marked so, and what was found is kept below.
                    _scanEvents.update { prev -> prev.map { if (it.status == "started") it.copy(status = "error", error = "Cancelled") else it } }
                }
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                // title/year are never overwritten here — ArtworkFetcher already searches with
                // (and returns unchanged) whatever title/year the item had going in, so `it.title`/
                // `it.year` only ever differ from `item.title`/`item.year` by filling in a blank.
                fun apply(item: MediaItem) = found[item.id]?.let {
                    item.copy(
                        artworkUrl = if (force) (it.artworkUrl ?: item.artworkUrl) else (item.artworkUrl ?: it.artworkUrl),
                        // Force re-fetch: take what was found (a movie keeps its own title/year in the
                        // lookup anyway; an episode gets "Show S01E01" and the show's year).
                        // A title typed by hand is never replaced by a fetch.
                        title = if (item.titleEdited) item.title else if (force) (it.title ?: item.title) else (item.title ?: it.title),
                        year = if (force) {
                            // An episode keeps no stale year from an earlier wrong movie match.
                            if (com.omniplay.app.artwork.guessTitle(item.name).episode != null) it.year else (it.year ?: item.year)
                        } else (item.year ?: it.year),
                        tags = item.tags.ifEmpty { it.tags },
                        episodeTitle = if (force) (it.episodeTitle ?: item.episodeTitle) else (item.episodeTitle ?: it.episodeTitle),
                        infoFetched = true
                    )
                } ?: item
                _localItems.value = _localItems.value.map(::apply)
                _networkItems.value = _networkItems.value.map(::apply)
                itemCache.save(_localItems.value + _networkItems.value)
                prefetchArtwork()
                }
            }.onFailure {
                com.omniplay.app.log.AppLog.log("artwork", "fetch failed: ${com.omniplay.app.log.AppLog.stackTrace(it).take(2000)}")
                _errorMessage.value = it.message
            }
            _isFetchingArtwork.value = false
        }
    }

    private var fetchJob: kotlinx.coroutines.Job? = null
    private var fetchWork: kotlinx.coroutines.Job? = null
    @Volatile private var fetchRun = 0

    /** Stops fetchInfo() straight away (lookups under way too); whatever was already found is kept. */
    fun cancelFetchInfo() {
        scanCancelled = true
        fetchWork?.cancel()
        fetchJob?.cancel()
    }

    /** Hides the fetch-progress dialog. Only meant to be called once the run has finished (or been cancelled). */
    fun dismissScanDialog() {
        _showScanDialog.value = false
    }

    /**
     * Wipes title/year/tags/artworkUrl for one item and resets it to "not yet checked" — lets the
     * user start over on an item that got the wrong auto-fetched info, without forcing a whole
     * rescan. Persisted the same way as every other metadata change: on-device cache (both local
     * and network items) and, for a network item, cleared on its sidecar too.
     */
    fun clearItemMetadata(item: MediaItem) {
        viewModelScope.launch {
            val cleared = item.copy(title = null, year = null, tags = emptyList(), artworkUrl = null, infoFetched = false)
            if (item.sourceType == MediaSourceType.LOCAL) {
                _localItems.value = _localItems.value.map { if (it.id == item.id) cleared else it }
            } else {
                _networkItems.value = _networkItems.value.map { if (it.id == item.id) cleared else it }
                val share = item.shareId?.let { settingsRepo.shareById(it) }
                if (share != null) {
                    val relPath = item.path.removePrefix("smb://${share.id}/")
                    runCatching { SmbSidecar.write(share, relPath, MediaMetadata()) }
                }
            }
            itemCache.save(_localItems.value + _networkItems.value)
        }
    }

    fun addLocalFolder(treeUri: String, label: String) =
        viewModelScope.launch { settingsRepo.addLocalFolder(LocalFolder(treeUri = treeUri, label = label)) }

    fun updateLocalFolder(folder: LocalFolder) = viewModelScope.launch { settingsRepo.updateLocalFolder(folder) }

    fun removeLocalFolder(id: String) = viewModelScope.launch { settingsRepo.removeLocalFolder(id) }

    /**
     * Reads every share at the same time, in the background, filling the library in as items are
     * found (merged with fetched info, see scanLocal()). A share that can't be reached keeps the
     * items it had; at launch that stays quiet (away from home, say), from Settings it's reported.
     */
    fun scanNetwork(announce: Boolean = false) {
        if (!_isScanningNetwork.compareAndSet(false, true)) {
            if (announce) showMessage("Already scanning — the Library fills in as it goes.") else rescanNetworkAfter = true
            return
        }
        if (!_isScanningLocal.value) {
            _scanFound.value = 0
            _scanTotal.value = 0
        }
        _scanTotal.update { it + _networkItems.value.size }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            val shares = _settings.value.networkShares
            val errors = mutableListOf<String>()
            try {
                val cache = runCatching { itemCache.load() }.getOrDefault(emptyMap())
                val shareIds = shares.mapTo(HashSet()) { it.id }
                // Files that already have info; the others pick up a shared info file if there is one.
                val withInfo = (cache.values + _networkItems.value).filter { it.infoFetched }.mapTo(HashSet()) { it.id }
                // Items from shares since removed in Settings.
                _networkItems.update { list -> list.filter { it.shareId in shareIds } }
                val found = streamScan(_networkItems, cache) { onBatch ->
                    coroutineScope {
                        shares.map { share ->
                            async {
                                runCatching { smbBrowser.scan(share, onBatch, _settings.value.excludedFolders.toSet(), full = announce, needsInfo = { it !in withInfo }) }
                                    .onSuccess { result -> prune(_networkItems, result.seenIds) { it.shareId == share.id } }
                                    .onFailure { e ->
                                        com.omniplay.app.log.AppLog.log("share", "scan ${share.label} (${share.host}) failed: ${com.omniplay.app.network.causeChain(e)}")
                                        synchronized(errors) {
                                            errors += "${share.label}: ${com.omniplay.app.network.friendlySmbError(share, e)} (showing the files found last time)"
                                        }
                                    }
                            }
                        }.awaitAll()
                    }
                }
                saveLibraryCache()
                if (announce) showMessage(errors.firstOrNull() ?: "Found $found item${if (found == 1) "" else "s"}. They're in the Library.")
            } finally {
                _isScanningNetwork.value = false
            }
            if (rescanNetworkAfter) {
                rescanNetworkAfter = false
                scanNetwork()
            }
        }
    }

    /** Leave a folder (and everything in it) out of scans, or include it again; rescans that kind of source. */
    fun setFolderExcluded(key: String, excluded: Boolean) = viewModelScope.launch {
        settingsRepo.setFolderExcluded(key, excluded)
        _settings.value = settingsRepo.current()
        if (key.startsWith("network:")) scanNetwork() else scanLocal()
    }

    fun setShowExcludedFolders(show: Boolean) = viewModelScope.launch { settingsRepo.setShowExcludedFolders(show) }

    fun updateTmdbApiKey(tmdbApiKey: String) = viewModelScope.launch { settingsRepo.updateTmdbApiKey(tmdbApiKey) }

    fun addShare(share: NetworkShare) = viewModelScope.launch { settingsRepo.addShare(share) }

    fun updateShare(share: NetworkShare) = viewModelScope.launch { settingsRepo.updateShare(share) }

    fun removeShare(id: String) = viewModelScope.launch { settingsRepo.removeShare(id) }

    fun testShare(share: NetworkShare) {
        viewModelScope.launch {
            _shareTestResult.value = "Testing…"
            val result = smbBrowser.testConnection(share)
            _shareTestResult.value = result.fold({ "Connection OK" }, { "Failed: ${it.message}" })
        }
    }

    fun addSiteProfile(profile: SiteProfile) = viewModelScope.launch { settingsRepo.addSiteProfile(profile) }

    fun updateSiteProfile(profile: SiteProfile) = viewModelScope.launch { settingsRepo.updateSiteProfile(profile) }

    fun removeSiteProfile(id: String) = viewModelScope.launch { settingsRepo.removeSiteProfile(id) }

    private var searchJob: kotlinx.coroutines.Job? = null
    private var searchSeq = 0

    /** Searches the configured sites (all of them when [profileIds] is empty); a newer search replaces a running one. */
    fun search(query: String, profileIds: Set<String>) {
        if (query.isBlank()) return
        searchJob?.cancel()
        val seq = ++searchSeq
        searchJob = viewModelScope.launch {
            _isSearching.value = true
            _searchResults.value = emptyList()
            val all = _settings.value.siteProfiles
            val profiles = if (profileIds.isEmpty()) all else all.filter { it.id in profileIds }
            try {
                runCatching { siteSearch.searchSites(profiles, query) }
                    .onSuccess { _searchResults.value = it }
                    .onFailure { if (it !is kotlinx.coroutines.CancellationException) _errorMessage.value = it.message }
            } finally {
                if (seq == searchSeq) _isSearching.value = false
            }
        }
    }

    /** The search box was cleared: drop the search-site results. */
    fun clearSearch() {
        searchSeq++
        searchJob?.cancel()
        _searchResults.value = emptyList()
        _isSearching.value = false
    }

    /** Downloads a search result in the app (Downloads tab). */
    fun download(result: SearchResultItem) {
        viewModelScope.launch {
            _downloadingUrl.value = result.downloadUrl
            addTorrent(result.downloadUrl)
            _downloadingUrl.value = null
        }
    }

    /** Hands a search result to another installed torrent app instead. */
    fun openInOtherApp(result: SearchResultItem) {
        viewModelScope.launch {
            _downloadingUrl.value = result.downloadUrl
            runCatching { torrentHandoff.handOff(result.downloadUrl) }
                .onFailure { _errorMessage.value = it.message }
            _downloadingUrl.value = null
        }
    }

    /** Local items are opened with whatever app the OS has registered for their MIME type — instant, since it's already on-disk. */
    fun openLocalItem(context: Context, item: MediaItem) {
        val mimeType = when (item.kind) {
            MediaKind.VIDEO -> "video/*"
            MediaKind.AUDIO -> "audio/*"
            MediaKind.IMAGE -> "image/*"
            MediaKind.GAME, MediaKind.OTHER -> "*/*"
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(item.path), mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            _errorMessage.value = "No app installed can open this file."
        }
    }

    /** Network items stream live in-app (see SmbDataSource) instead of being handed off. */
    fun playNetworkItem(item: MediaItem) {
        viewModelScope.launch {
            val share = item.shareId?.let { settingsRepo.shareById(it) }
            if (share == null) {
                _errorMessage.value = "Network share for this item is no longer configured."
                return@launch
            }
            val relPath = item.path.removePrefix("smb://${share.id}/")
            val streamUrl = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { SmbContextFactory.urlFor(share, relPath) }
            val factory = SmbDataSource.Factory(SmbContextFactory.contextFor(share))
            _playback.value = PlaybackRequest(item, streamUrl, factory, isNetwork = true)
        }
    }

    /**
     * Local video/audio plays in the same in-app player as network items (full screen, with the
     * diagnostics panel) rather than being handed to another app — a TV often has no app at all
     * that opens a video file.
     */
    @OptIn(UnstableApi::class)
    fun playLocalItem(context: Context, item: MediaItem) {
        _playback.value = PlaybackRequest(item, item.path, DefaultDataSource.Factory(context.applicationContext), isNetwork = false)
    }

    /**
     * The episode after [item] in the library: the same show's next number, else the first of a
     * later season; a local copy when there are several. Null for anything that isn't an episode.
     */
    fun nextEpisode(item: MediaItem): MediaItem? {
        val ep = com.omniplay.app.ui.components.episodeInfo(item) ?: return null
        val show = com.omniplay.app.ui.components.searchKey(ep.show)
        return libraryItems.value.asSequence()
            .filter { it.kind == com.omniplay.app.model.MediaKind.VIDEO }
            .mapNotNull { i -> com.omniplay.app.ui.components.episodeInfo(i)?.let { i to it } }
            .filter { (_, e) -> com.omniplay.app.ui.components.searchKey(e.show) == show && (e.season > ep.season || (e.season == ep.season && e.episode > ep.episode)) }
            .sortedWith(compareBy({ it.second.season }, { it.second.episode }, { if (it.first.sourceType == MediaSourceType.LOCAL) 0 else 1 }))
            .firstOrNull()?.first
    }

    /** Subtitle files that go with [item] (next to it or in a "Subs" folder), for the player. */
    suspend fun findSubtitles(context: Context, item: MediaItem): List<androidx.media3.common.MediaItem.SubtitleConfiguration> {
        val settings = settingsRepo.current()
        val share = item.shareId?.let { id -> settings.networkShares.find { it.id == id } }
        val folder = item.folderId?.let { id -> settings.localFolders.find { it.id == id } }
        return com.omniplay.app.playback.SubtitleFinder.find(context.applicationContext, item, share, folder)
    }

    /** Plays any library item in the app's player (network or local). */
    fun playItem(context: Context, item: MediaItem) {
        if (item.sourceType == MediaSourceType.NETWORK) playNetworkItem(item) else playLocalItem(context, item)
    }

    fun stopPlayback() {
        _playback.value = null
    }

    /** A picture shown in the app's viewer, with the other pictures of its folder (by name). */
    data class ImageView(val images: List<MediaItem>, val start: Int)

    private val _viewingImage = MutableStateFlow<ImageView?>(null)
    val viewingImage: StateFlow<ImageView?> = _viewingImage.asStateFlow()

    fun viewImage(item: MediaItem) {
        val siblings = libraryItems.value
            .filter { it.kind == MediaKind.IMAGE && it.sourceType == item.sourceType && it.folderId == item.folderId && it.shareId == item.shareId && it.folderPath == item.folderPath }
            .sortedBy { it.name.lowercase() }
            .ifEmpty { listOf(item) }
        _viewingImage.value = ImageView(siblings, siblings.indexOfFirst { it.id == item.id }.coerceAtLeast(0))
    }

    fun closeImage() {
        _viewingImage.value = null
    }

    /** A "Share" chooser for a picture (a file on a share is copied to the phone first). */
    suspend fun shareIntent(context: Context, item: MediaItem): android.content.Intent? = runCatching {
        com.omniplay.app.library.ImageActions.shareIntent(context, item, item.shareId?.let { settingsRepo.shareById(it) })
    }.onFailure { showMessage("Couldn't share ${item.name}: ${it.message ?: it.javaClass.simpleName}") }.getOrNull()

    /**
     * Deletes a picture's file. Returns the system's confirmation to show when Android asks the user
     * itself (a gallery file); [removeDeleted] then drops it once they allow it.
     */
    suspend fun deleteFile(context: Context, item: MediaItem): android.content.IntentSender? {
        val share = item.shareId?.let { settingsRepo.shareById(it) }
        return when (val r = com.omniplay.app.library.ImageActions.delete(context, item, share)) {
            is com.omniplay.app.library.ImageActions.DeleteResult.Done -> { removeDeleted(item); null }
            is com.omniplay.app.library.ImageActions.DeleteResult.NeedsConfirmation -> r.sender
            is com.omniplay.app.library.ImageActions.DeleteResult.Failed -> { showMessage(r.message); null }
        }
    }

    /** Drops a deleted file from the library and the open picture viewer. */
    fun removeDeleted(item: MediaItem) {
        _localItems.update { list -> list.filterNot { it.id == item.id } }
        _networkItems.update { list -> list.filterNot { it.id == item.id } }
        _viewingImage.value?.let { view ->
            val i = view.images.indexOfFirst { it.id == item.id }
            val rest = view.images.filterNot { it.id == item.id }
            _viewingImage.value = if (rest.isEmpty()) null else ImageView(rest, (if (i >= 0) i else view.start).coerceAtMost(rest.size - 1))
        }
        viewModelScope.launch { saveLibraryCache() }
        showMessage("Deleted ${item.name}")
    }

    /**
     * Manually overwrites title/year/tags/artworkUrl for one item — unlike the auto fetch, these
     * values take precedence unconditionally, so this is also how you correct a wrong
     * auto-fetched title, or add artwork yourself after a failed fetch (artworkUrl is a picked
     * image's content:// URI, or null to leave whatever artwork the item already has). Also marks
     * the item as fetched, so a failed auto-fetch followed by a manual edit doesn't look like
     * "never checked" and get silently re-attempted. Persisted on-device (ItemCacheRepository,
     * both local and network items) and, for a network item, as a sidecar uploaded to the share.
     */
    fun updateItemMetadata(
        title: String, year: String, tags: List<String>, artworkUrl: String?, item: MediaItem,
        season: Int? = item.season, episode: Int? = item.episode
    ) {
        viewModelScope.launch {
            // Typed by hand unless empty (Reset title) or the fetched title left as it was.
            val manual = title.isNotBlank() && (item.titleEdited || title.trim() != (item.title ?: ""))
            // Season and episode go together: both set = an episode of a show.
            val (s, e) = if (season != null && episode != null) season to episode else null to null
            val updated = item.copy(
                season = s,
                episode = e,
                titleEdited = manual,
                title = title.ifBlank { null },
                year = year.ifBlank { null },
                tags = tags,
                artworkUrl = artworkUrl ?: item.artworkUrl,
                infoFetched = true
            ).let { if (sameEpisode(item, it)) it else it.copy(episodeTitle = null) }
            if (item.sourceType == MediaSourceType.LOCAL) {
                _localItems.value = _localItems.value.map { if (it.id == item.id) updated else it }
            } else {
                _networkItems.value = _networkItems.value.map { if (it.id == item.id) updated else it }
                val share = item.shareId?.let { settingsRepo.shareById(it) }
                if (share != null) {
                    val relPath = item.path.removePrefix("smb://${share.id}/")
                    // The descriptions are of the episode and show it was: gone once it's another one.
                    val described = if (!sameEpisode(item, updated) || !sameShow(item, updated)) null
                    else runCatching { SmbSidecar.read(share, relPath) }.getOrNull()
                    val merged = MediaMetadata(
                        overview = described?.overview,
                        stillUrl = described?.stillUrl,
                        show = described?.show,
                        season = s,
                        episode = e,
                        episodeTitle = updated.episodeTitle,
                        titleEdited = manual,
                        title = updated.title,
                        year = updated.year,
                        artworkUrl = updated.artworkUrl,
                        tags = tags,
                        infoFetched = true
                    )
                    runCatching { SmbSidecar.write(share, relPath, merged) }
                }
            }
            itemCache.save(_localItems.value + _networkItems.value)
        }
    }
}

private fun sameShow(a: MediaItem, b: MediaItem): Boolean {
    fun show(item: MediaItem) = com.omniplay.app.ui.components.episodeInfo(item)?.let { com.omniplay.app.ui.components.searchKey(it.show) }
    return show(a) == show(b)
}

/** Both are the same episode of a show (or neither is an episode): an episode name still applies. */
private fun sameEpisode(a: MediaItem, b: MediaItem): Boolean {
    val ea = com.omniplay.app.ui.components.episodeInfo(a)
    val eb = com.omniplay.app.ui.components.episodeInfo(b)
    return ea?.season == eb?.season && ea?.episode == eb?.episode
}
