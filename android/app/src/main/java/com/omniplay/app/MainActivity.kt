package com.omniplay.app

import kotlinx.coroutines.launch
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Home
import com.omniplay.app.update.AppUpdater
import com.omniplay.app.update.UpdateState
import android.Manifest
import android.app.UiModeManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.documentfile.provider.DocumentFile
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.LiveTv
import androidx.compose.material.icons.outlined.Headphones
import androidx.compose.material.icons.outlined.SportsEsports
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.core.content.ContextCompat
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.omniplay.app.ui.LibraryViewModel
import com.omniplay.app.ui.components.LocalIsTv
import com.omniplay.app.ui.components.PlayerOverlay
import com.omniplay.app.ui.screens.DownloadsScreen
import com.omniplay.app.ui.screens.LibraryScreen
import com.omniplay.app.ui.screens.SettingsScreen
import com.omniplay.app.ui.screens.TvScreen
import com.omniplay.app.ui.theme.OmniPlayTheme

/** A menu entry: a light outlined icon, filled (and coral) when it's the current screen. */
private data class BottomTab(val route: String, val label: String, val icon: ImageVector, val selectedIcon: ImageVector)

private val TABS = listOf(
    BottomTab("home", "Home", Icons.Outlined.Home, Icons.Rounded.Home),
    BottomTab("folders", "Folders", Icons.Outlined.Folder, Icons.Rounded.Folder),
    BottomTab("tv", "TV", Icons.Outlined.LiveTv, Icons.Rounded.LiveTv),
    BottomTab("audio", "Audio", Icons.Outlined.Headphones, Icons.Rounded.Headphones),
    BottomTab("games", "Games", Icons.Outlined.SportsEsports, Icons.Rounded.SportsEsports),
    BottomTab("downloads", "Downloads", Icons.Outlined.Download, Icons.Rounded.Download),
    BottomTab("settings", "Settings", Icons.Outlined.Settings, Icons.Rounded.Settings)
)

/** The OmniPlay mark and name, at the top of the side menu. */
@Composable
private fun MenuBrand(showName: Boolean, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(
            androidx.compose.ui.res.painterResource(R.drawable.ic_logo_mark),
            contentDescription = if (showName) null else "OmniPlay",
            tint = androidx.compose.ui.graphics.Color.Unspecified,
            modifier = Modifier.size(32.dp)
        )
        if (showName) {
            Spacer(Modifier.width(12.dp))
            Text(
                "OmniPlay",
                style = androidx.compose.material3.MaterialTheme.typography.titleLarge,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
            )
        }
    }
}

private const val NO_FOLDER_PICKER =
    "This device has no folder picker. With no folder added, OmniPlay finds the media on this device and its USB drives by itself; for other folders, add a network share."

class MainActivity : ComponentActivity() {

    private val viewModel: LibraryViewModel by viewModels()

    /** Set just before launching [pickFolder] when the picker is replacing an existing folder's
     *  URI (Settings' "Change folder…") rather than adding a new one. */
    private var pendingFolderEditId: String? = null

    /** Set just before launching [pickImage]; invoked with the picked image's URI once the photo picker returns. */
    private var pendingImagePick: ((String) -> Unit)? = null

    /** Set just before launching [pickTorrentFile]; gets the picked file's bytes. */
    private var pendingTorrentPick: ((ByteArray) -> Unit)? = null

    private val pickTorrentFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val callback = pendingTorrentPick
        pendingTorrentPick = null
        if (uri == null || callback == null) return@registerForActivityResult
        val bytes = runCatching { contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
        if (bytes != null) callback(bytes) else viewModel.showMessage("Couldn't read that file.")
    }

    private val requestPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { /* handled via re-check on scan */ }

    /** Android's built-in photo picker for manually assigning cover art — grants read access to
     *  the returned content:// URI without needing any extra permission. */
    private val pickImage = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val callback = pendingImagePick
        pendingImagePick = null
        if (uri != null) callback?.invoke(uri.toString())
    }

    /** SAF folder picker backing "which folders are considered" in Settings. */
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) {
            pendingFolderEditId = null
            return@registerForActivityResult
        }
        // Read for scanning, write for "Copy to…" and saving downloads into it. Some providers only
        // grant read; that's still fine for browsing.
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }.onFailure {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val editId = pendingFolderEditId
        pendingFolderEditId = null
        if (editId != null) {
            val existing = viewModel.settings.value.localFolders.find { it.id == editId }
            if (existing != null) {
                viewModel.updateLocalFolder(existing.copy(treeUri = uri.toString()))
                return@registerForActivityResult
            }
        }
        val label = DocumentFile.fromTreeUri(this, uri)?.name ?: uri.lastPathSegment ?: "Folder"
        viewModel.addLocalFolder(uri.toString(), label)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val missing = requiredMediaPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) requestPermissions.launch(missing.toTypedArray())
        val isTv = isTelevision()
        // Newer build on GitHub? Ask once per start.
        AppUpdater.checkAtLaunch(this)
        // TV guide: saved listings on screen at once, fresh ones fetched in the background.
        com.omniplay.app.di.ServiceLocator.tvGuide.prewarm()

        setContent {
            OmniPlayTheme {
                Surface {
                    CompositionLocalProvider(LocalIsTv provides isTv) {
                        OmniPlayApp(
                            viewModel = viewModel,
                            isTv = isTv,
                            onPickFolder = { launchPicker(NO_FOLDER_PICKER) { pickFolder.launch(null) } },
                            onChangeFolder = { id ->
                                pendingFolderEditId = id
                                launchPicker(NO_FOLDER_PICKER, onMissing = { pendingFolderEditId = null }) { pickFolder.launch(null) }
                            },
                            onOpenTorrentFile = { onPicked ->
                                pendingTorrentPick = onPicked
                                launchPicker("This device has no file picker, so a .torrent file can't be opened here. Paste a magnet link instead.", onMissing = { pendingTorrentPick = null }) {
                                    pickTorrentFile.launch(arrayOf("application/x-bittorrent", "application/octet-stream"))
                                }
                            },
                            onPickImage = { onPicked ->
                                pendingImagePick = onPicked
                                launchPicker("This device has no image picker.", onMissing = { pendingImagePick = null }) {
                                    pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.onAppForeground()
        // Back from allowing "Install unknown apps": carry on with the update.
        if (AppUpdater.state.value is UpdateState.NeedsPermission && packageManager.canRequestPackageInstalls()) {
            AppUpdater.update(this)
        }
    }

    /** Opens a system picker. Some TVs (e.g. Hisense Google TV) ship without any document picker,
     *  so the launch throws: say so instead of crashing. */
    private fun launchPicker(missingMessage: String, onMissing: () -> Unit = {}, launch: () -> Unit) {
        try {
            launch()
        } catch (e: ActivityNotFoundException) {
            onMissing()
            viewModel.showMessage(missingMessage)
        }
    }

    /** Google TV / Android TV. Checks the leanback feature too, since some TV boxes don't report the TV UI mode. */
    private fun isTelevision(): Boolean {
        val uiMode = getSystemService(UiModeManager::class.java)?.currentModeType
        return uiMode == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    private fun requiredMediaPermissions(): Array<String> {
        val readPermissions = if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO, Manifest.permission.READ_MEDIA_IMAGES)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        // Needed to save a network item's download pre-scoped-storage; API 29+ writes to
        // MediaStore.Downloads instead, which needs no extra permission.
        // Progress / "download finished" notifications (Android 13+ asks for this).
        val notify = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
        return if (Build.VERSION.SDK_INT < 29) {
            readPermissions + Manifest.permission.WRITE_EXTERNAL_STORAGE + notify
        } else {
            readPermissions + notify
        }
    }
}

@Composable
private fun OmniPlayApp(
    viewModel: LibraryViewModel,
    isTv: Boolean,
    onPickFolder: () -> Unit,
    onChangeFolder: (String) -> Unit,
    onOpenTorrentFile: (onPicked: (ByteArray) -> Unit) -> Unit,
    onPickImage: (onPicked: (String) -> Unit) -> Unit
) {
    val navController = rememberNavController()
    val playback by viewModel.playback.collectAsState()
    val errorMessage by viewModel.errorMessage.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = androidx.compose.ui.platform.LocalContext.current

    com.omniplay.app.ui.components.UpdateDialog()

    LaunchedEffect(errorMessage) {
        errorMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearError()
        }
    }

    // Site search lives in the Library (its Search button, on phones and TVs). On a TV the tabs sit in a side rail
    // instead of a bottom bar so the media grid gets most of the screen's height.
    val tabs = TABS
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val goTo: (String) -> Unit = { route ->
        navController.navigate(route) {
            popUpTo(navController.graph.startDestinationId) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    // On a TV, Back at Home (nothing left to go back to) asks before leaving the app. Registered
    // before the screens, so anything they do with Back comes first.
    var confirmExit by remember { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(enabled = isTv && currentRoute == "home") { confirmExit = true }
    if (confirmExit) {
        val activity = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmExit = false },
            title = { Text("Exit OmniPlay?") },
            confirmButton = { androidx.compose.material3.TextButton(onClick = { confirmExit = false; activity?.finish() }) { Text("Exit") } },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { confirmExit = false }) { Text("Cancel") } }
        )
    }

    val drawerState = androidx.compose.material3.rememberDrawerState(androidx.compose.material3.DrawerValue.Closed)
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val current = tabs.firstOrNull { it.route == currentRoute } ?: tabs.first()
    val isLibrary = current.route == "home" || current.route == "folders"

    val content: @Composable (Modifier) -> Unit = { modifier ->
      // The audio bar (radio / podcast playing) sits under every screen.
      androidx.compose.foundation.layout.Column(modifier) {
        NavHost(navController = navController, startDestination = "home", modifier = Modifier.weight(1f).fillMaxWidth()) {
            composable("home") { LibraryScreen(viewModel, isTv, onPickImage, showFolders = false, onOpenTv = { goTo("tv") }, onOpenFolders = { goTo("folders") }) }
            composable("folders") { LibraryScreen(viewModel, isTv, onPickImage, showFolders = true, onOpenTv = { goTo("tv") }) }
            composable("tv") { TvScreen(isTv) }
            composable("audio") { com.omniplay.app.ui.screens.AudioScreen(isTv) }
            composable("games") { com.omniplay.app.ui.screens.GamesScreen(viewModel, isTv, onPickImage) }
            composable("downloads") { DownloadsScreen(viewModel, onOpenTorrentFile) }
            composable("settings") { SettingsScreen(viewModel, onPickFolder, onChangeFolder) }
        }
        com.omniplay.app.ui.components.AudioBar()
      }
    }

    if (isTv) {
        // TV: the menu is a labelled rail on the left; each screen keeps its own controls.
        Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }) { padding ->
            Row(Modifier.padding(padding).fillMaxSize()) {
                // A show's screen covers the menu too (Back returns to Home).
                val openShow by viewModel.openShow.collectAsState()
                if (openShow == null || currentRoute != "home") NavigationRail(
                    containerColor = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerLow,
                    header = { MenuBrand(showName = false, modifier = Modifier.padding(top = 16.dp, bottom = 20.dp)) }
                ) {
                    tabs.forEach { tab ->
                        val selected = currentRoute == tab.route
                        NavigationRailItem(
                            selected = selected,
                            onClick = { goTo(tab.route) },
                            // Icons only; the name is still read out by TalkBack.
                            icon = { Icon(if (selected) tab.selectedIcon else tab.icon, contentDescription = tab.label) },
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    }
                }
                content(Modifier.weight(1f).fillMaxHeight())
            }
        }
    } else {
        // Phone: a side menu (≡ or swipe from the left) and the same top bar on every screen:
        // ≡, the screen's name, then Search (where there's something to search) and Cast.
        androidx.compose.material3.ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                androidx.compose.material3.ModalDrawerSheet(
                    Modifier.width(272.dp),
                    drawerContainerColor = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerLow,
                    drawerShape = androidx.compose.foundation.shape.RoundedCornerShape(topEnd = 24.dp, bottomEnd = 24.dp)
                ) {
                    MenuBrand(showName = true, modifier = Modifier.padding(start = 24.dp, top = 28.dp, bottom = 24.dp))
                    tabs.forEach { tab ->
                        val selected = currentRoute == tab.route
                        androidx.compose.material3.NavigationDrawerItem(
                            label = {
                                Text(
                                    tab.label,
                                    fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal
                                )
                            },
                            icon = { Icon(if (selected) tab.selectedIcon else tab.icon, contentDescription = null) },
                            selected = selected,
                            onClick = {
                                goTo(tab.route)
                                scope.launch { drawerState.close() }
                            },
                            shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
                            colors = androidx.compose.material3.NavigationDrawerItemDefaults.colors(
                                unselectedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                                unselectedIconColor = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                                unselectedTextColor = androidx.compose.material3.MaterialTheme.colorScheme.onSurface
                            ),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    val version = remember {
                        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
                    }
                    version?.let {
                        Text(
                            "Version $it",
                            style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
                            color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 24.dp, bottom = 20.dp)
                        )
                    }
                }
            }
        ) {
            Scaffold(
                snackbarHost = { SnackbarHost(snackbarHostState) },
                topBar = {
                    Row(
                        Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 4.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { scope.launch { drawerState.open() } }) {
                            Icon(Icons.Filled.Menu, contentDescription = "Menu")
                        }
                        Text(
                            current.label,
                            style = androidx.compose.material3.MaterialTheme.typography.titleLarge,
                            modifier = Modifier.weight(1f)
                        )
                        if (isLibrary) {
                            IconButton(onClick = { viewModel.toggleLibrarySearch() }) {
                                Icon(Icons.Filled.Search, contentDescription = "Search")
                            }
                        }
                        com.omniplay.app.ui.components.CastButton(viewModel)
                    }
                }
            ) { padding ->
                content(Modifier.padding(padding).fillMaxSize())
            }
        }
    }

    // Live TV plays over any screen (it can be started from Home's "On now" row too).
    val tvController = remember { com.omniplay.app.di.ServiceLocator.tvGuide }
    val tvPlaying by tvController.playing.collectAsState()
    tvPlaying?.let { com.omniplay.app.ui.components.TvPlayerOverlay(it.stream, it.channelName, tvController::closePlayer) }

    val viewingImage by viewModel.viewingImage.collectAsState()
    // Android's own "Allow deletion?" for a gallery picture; the file is gone once it's allowed.
    var pendingDelete by remember { androidx.compose.runtime.mutableStateOf<com.omniplay.app.model.MediaItem?>(null) }
    val confirmSystemDelete = androidx.activity.compose.rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val item = pendingDelete
        pendingDelete = null
        if (result.resultCode == android.app.Activity.RESULT_OK && item != null) viewModel.removeDeleted(item)
    }
    viewingImage?.let { view ->
        val shares = viewModel.settings.collectAsState().value.networkShares
        com.omniplay.app.ui.components.ImageViewerOverlay(
            images = view.images,
            start = view.start,
            model = { com.omniplay.app.artwork.imageModel(it, shares) },
            onClose = { viewModel.closeImage() },
            onShare = { item ->
                scope.launch { viewModel.shareIntent(context, item)?.let { runCatching { context.startActivity(it) } } }
            },
            onDelete = { item ->
                scope.launch {
                    viewModel.deleteFile(context, item)?.let { sender ->
                        pendingDelete = item
                        confirmSystemDelete.launch(androidx.activity.result.IntentSenderRequest.Builder(sender).build())
                    }
                }
            }
        )
    }

    playback?.let { request ->
        // A new player for each item (the next episode replaces this one).
        androidx.compose.runtime.key(request.item.id) {
            val next = remember(request.item.id) { viewModel.nextEpisode(request.item) }
            PlayerOverlay(
                item = request.item,
                streamUrl = request.streamUrl,
                dataSourceFactory = request.dataSourceFactory,
                isNetwork = request.isNetwork,
                onClose = { viewModel.stopPlayback() },
                findSubtitles = { viewModel.findSubtitles(context, request.item) },
                nextItem = next,
                onPlayNext = { viewModel.playItem(context, it) }
            )
        }
    }
}
