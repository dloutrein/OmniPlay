package com.omniplay.app.ui.screens

import kotlinx.coroutines.launch
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer

import com.omniplay.app.ui.components.ActionIcon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Delete

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import com.omniplay.app.ui.components.AppTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.omniplay.app.model.LocalFolder
import com.omniplay.app.model.NetworkShare
import com.omniplay.app.model.SiteProfile
import com.omniplay.app.ui.LibraryViewModel

@Composable
fun SettingsScreen(
    viewModel: LibraryViewModel,
    onPickFolder: () -> Unit,
    onChangeFolder: (String) -> Unit,
    /** Shown everywhere now (a TV can download a result itself or send it to another device). */
    showSearchSites: Boolean = true
) {
    val settings by viewModel.settings.collectAsState()
    val shareTestResult by viewModel.shareTestResult.collectAsState()

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        item {
            Collapsible("Local & shared folders", "folders") {
                FoldersSection(settings.localFolders, settings.networkShares, shareTestResult, onPickFolder, onChangeFolder, viewModel)
            }
        }
        item { HorizontalDivider() }
        item { Collapsible("Artwork & info", "artwork") { TmdbSection(settings.tmdbApiKey, viewModel) } }
        item { HorizontalDivider() }
        // Search sites and where downloads are saved (just the latter where there's no search).
        item {
            Collapsible(if (showSearchSites) "Search" else "Downloads", "search") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (showSearchSites) ProfilesSection(settings.siteProfiles, viewModel)
                    DownloadsSection(settings, viewModel)
                }
            }
        }
        // Logs, Update and the version: always last (settings file just before).
        item { HorizontalDivider() }
        item { SettingsFileRow() }
        item { VersionLine() }
    }
}

/**
 * A section that folds: its title row opens / closes it (closed at first; the choice is
 * remembered).
 */
@Composable
private fun Collapsible(title: String, key: String, content: @Composable () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { context.getSharedPreferences("settings_ui", android.content.Context.MODE_PRIVATE) }
    var open by remember { mutableStateOf(prefs.getBoolean("open_$key", false)) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().clickable {
                open = !open
                prefs.edit().putBoolean("open_$key", open).apply()
            }.padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            androidx.compose.material3.Icon(
                if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                contentDescription = if (open) "Close" else "Open"
            )
        }
        if (open) content()
    }
}

/** One compact line in a list (a folder, a share, a site): name, optional detail, actions. */
@Composable
private fun CompactRow(title: String, subtitle: String? = null, actions: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Row(verticalAlignment = Alignment.CenterVertically, content = actions)
    }
}

@Composable
private fun FoldersSection(
    folders: List<LocalFolder>,
    shares: List<NetworkShare>,
    testResult: String?,
    onPickFolder: () -> Unit,
    onChangeFolder: (String) -> Unit,
    viewModel: LibraryViewModel
) {
    var editingId by remember { mutableStateOf<String?>(null) }
    var label by remember { mutableStateOf("") }
    // Share popup: null = none; "" = adding a new share; otherwise the id of the share being edited.
    var dialogFor by remember { mutableStateOf<String?>(null) }

    // Folders on this device and shares on the network in one list (a share has a Test button).
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column {
        folders.forEach { folder ->
            if (editingId == folder.id) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    AppTextField(
                        label, { label = it },
                        label = { Text("Label") }, singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        folder.treeUri,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { onChangeFolder(folder.id) }) { Text("Change folder…") }
                        TextButton(onClick = {
                            viewModel.updateLocalFolder(folder.copy(label = label))
                            editingId = null
                        }) { Text("Save") }
                        TextButton(onClick = { editingId = null }) { Text("Cancel") }
                    }
                }
            } else {
                CompactRow(folder.label) {
                    ActionIcon(Icons.Filled.Edit, "Edit", { editingId = folder.id; label = folder.label })
                    ActionIcon(Icons.Filled.Delete, "Remove", { viewModel.removeLocalFolder(folder.id) }, tint = MaterialTheme.colorScheme.error)
                }
            }
        }
        shares.forEach { sh ->
            CompactRow(sh.label.ifBlank { "${sh.host}/${sh.share}" }) {
                TextButton(onClick = { viewModel.testShare(sh) }) { Text("Test") }
                ActionIcon(Icons.Filled.Edit, "Edit", { dialogFor = sh.id })
                ActionIcon(Icons.Filled.Delete, "Remove", { viewModel.removeShare(sh.id) }, tint = MaterialTheme.colorScheme.error)
            }
        }
        }
        testResult?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        // Excluded folders (left out of scans) are hidden in Folders unless this is on.
        val showExcluded by viewModel.settings.collectAsState()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = showExcluded.showExcludedFolders, onCheckedChange = { viewModel.setShowExcludedFolders(it) })
            Text("Show excluded folders")
        }
        val compact = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Button(onClick = onPickFolder, contentPadding = compact) { Text("+ Folder") }
            Button(onClick = { dialogFor = "" }, contentPadding = compact) { Text("+ Share") }
            // Scans both: this device's folders and the shares.
            val scanningLocal by viewModel.isScanningLocal.collectAsState()
            val scanningNetwork by viewModel.isScanningNetwork.collectAsState()
            ScanButton("Scan", scanningLocal || scanningNetwork) {
                viewModel.scanLocal(announce = true)
                if (shares.isNotEmpty()) viewModel.scanNetwork(announce = true)
            }
        }
    }

    dialogFor?.let { id ->
        ShareDialog(
            existing = shares.find { it.id == id },
            testResult = testResult,
            onTest = { viewModel.testShare(it) },
            onSave = { share ->
                if (shares.any { it.id == share.id }) viewModel.updateShare(share) else viewModel.addShare(share)
                dialogFor = null
            },
            onDismiss = { dialogFor = null }
        )
    }
}

/** Scans for media (moved here from the Library screen); the Library updates when it's done. */
@Composable
private fun ScanButton(label: String, scanning: Boolean, onClick: () -> Unit) {
    androidx.compose.material3.FilledTonalButton(onClick = onClick, enabled = !scanning, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
        if (scanning) {
            androidx.compose.material3.CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        } else {
            androidx.compose.material3.Icon(Icons.Filled.Refresh, contentDescription = null)
        }
        Spacer(Modifier.width(6.dp))
        Text(if (scanning) "Scanning…" else label)
    }
}

/** Add / edit a share, in a popup. */
@Composable
private fun ShareDialog(
    existing: NetworkShare?,
    testResult: String?,
    onTest: (NetworkShare) -> Unit,
    onSave: (NetworkShare) -> Unit,
    onDismiss: () -> Unit
) {
    var label by remember { mutableStateOf(existing?.label ?: "") }
    var host by remember { mutableStateOf(existing?.host ?: "") }
    var backupHost by remember { mutableStateOf(existing?.backupHost ?: "") }
    var share by remember { mutableStateOf(existing?.share ?: "") }
    var subPath by remember { mutableStateOf(existing?.subPath ?: "") }
    var domain by remember { mutableStateOf(existing?.domain?.takeIf { it != "WORKGROUP" } ?: "") }
    var username by remember { mutableStateOf(existing?.username ?: "") }
    var password by remember { mutableStateOf(existing?.password ?: "") }
    var tested by remember { mutableStateOf(false) }

    fun build() = NetworkShare(
        id = existing?.id ?: java.util.UUID.randomUUID().toString(),
        label = label, host = host.trim(), share = share.trim(), subPath = subPath.trim(),
        domain = domain.ifBlank { "WORKGROUP" }, username = username, password = password,
        backupHost = backupHost.trim()
    )

    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing != null) "Edit \"${existing.label.ifBlank { existing.host }}\"" else "Add a network share") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())
            ) {
                AppTextField(label, { label = it }, label = { Text("Label") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                AppTextField(host, { host = it }, label = { Text("Host / IP (e.g. 192.168.1.28)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                AppTextField(
                    backupHost, { backupHost = it },
                    label = { Text("Away address (optional, e.g. ZeroTier IP)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                AppTextField(share, { share = it }, label = { Text("Share name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                AppTextField(subPath, { subPath = it }, label = { Text("Sub-path (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                AppTextField(domain, { domain = it }, label = { Text("Domain (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                AppTextField(username, { username = it }, label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                AppTextField(
                    password,
                    { password = it },
                    label = { Text("Password") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                if (tested) testResult?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = { tested = true; onTest(build()) }, enabled = host.isNotBlank() && share.isNotBlank()) { Text("Test") }
                TextButton(onClick = { onSave(build()) }, enabled = host.isNotBlank() && share.isNotBlank()) {
                    Text(if (existing != null) "Save" else "Add")
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}


@Composable
private fun DownloadsSection(settings: com.omniplay.app.model.AppSettings, viewModel: LibraryViewModel) {
    var picking by remember { mutableStateOf(false) }
    if (picking) {
        com.omniplay.app.ui.components.FolderPickerDialog(
            title = "Save finished downloads to…",
            confirmLabel = "Save here",
            settings = settings,
            viewModel = viewModel,
            onPick = {
                viewModel.setTorrentTarget(it)
                picking = false
            },
            onDismiss = { picking = false }
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Download location", style = MaterialTheme.typography.labelLarge)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(viewModel.transferLabel(settings.torrentTarget), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = { picking = true }) { Text("Change…") }
        }
    }
}

@Composable
private fun TmdbSection(tmdbApiKey: String, viewModel: LibraryViewModel) {
    var key by remember(tmdbApiKey) { mutableStateOf(tmdbApiKey) }
    var saved by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Tried in this order; each can be switched off. (Fetch's popup starts from these.)
        val context = androidx.compose.ui.platform.LocalContext.current
        var sources by remember { mutableStateOf(com.omniplay.app.ui.components.FetchPrefs.sources(context)) }
        fun update(next: com.omniplay.app.model.FetchSources) {
            sources = next
            com.omniplay.app.ui.components.FetchPrefs.saveSources(context, next)
        }
        Column {
            sources.order.forEachIndexed { i, key ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = sources.enabled(key),
                        onCheckedChange = { update(com.omniplay.app.ui.components.FetchPrefs.toggled(sources, key, it)) }
                    )
                    Text("${i + 1}. ${com.omniplay.app.model.FetchSources.LABELS[key] ?: key}", modifier = Modifier.weight(1f))
                    ActionIcon(Icons.Filled.KeyboardArrowUp, "Move up", {
                        if (i > 0) update(sources.copy(order = sources.order.toMutableList().also { it.add(i - 1, it.removeAt(i)) }))
                    })
                    ActionIcon(Icons.Filled.KeyboardArrowDown, "Move down", {
                        if (i < sources.order.size - 1) update(sources.copy(order = sources.order.toMutableList().also { it.add(i + 1, it.removeAt(i)) }))
                    })
                }
            }
        }
        AppTextField(
            key,
            { key = it; saved = false },
            label = { Text("TMDb API key") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { viewModel.updateTmdbApiKey(key); saved = true }, enabled = key != tmdbApiKey) {
                Text("Save")
            }
            if (saved) Text("Saved.", style = MaterialTheme.typography.bodySmall)
        }
        // Fetching for a folder of the library (was its own "Fetch" section).
        com.omniplay.app.ui.components.ArtworkFetchSection(viewModel, showTitle = false)
    }
}

@Composable
private fun ProfilesSection(profiles: List<SiteProfile>, viewModel: LibraryViewModel) {
    // null = no popup; "" = adding a new site; otherwise the id of the site being edited.
    var dialogFor by remember { mutableStateOf<String?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column {
            profiles.forEach { p ->
                CompactRow(p.label) {
                    ActionIcon(Icons.Filled.Edit, "Edit", { dialogFor = p.id })
                    ActionIcon(Icons.Filled.Delete, "Remove", { viewModel.removeSiteProfile(p.id) }, tint = MaterialTheme.colorScheme.error)
                }
            }
        }
        Button(onClick = { dialogFor = "" }) { Text("Add site…") }
    }

    dialogFor?.let { id ->
        SiteDialog(
            existing = profiles.find { it.id == id },
            onSave = { profile ->
                if (profiles.any { it.id == profile.id }) viewModel.updateSiteProfile(profile) else viewModel.addSiteProfile(profile)
                dialogFor = null
            },
            onDismiss = { dialogFor = null }
        )
    }
}

/** Add / edit a search site, in a popup. */
@Composable
private fun SiteDialog(existing: SiteProfile?, onSave: (SiteProfile) -> Unit, onDismiss: () -> Unit) {
    var label by remember { mutableStateOf(existing?.label ?: "") }
    var searchUrlTemplate by remember { mutableStateOf(existing?.searchUrlTemplate ?: "") }
    var resultItemSelector by remember { mutableStateOf(existing?.resultItemSelector ?: "") }
    var titleSelector by remember { mutableStateOf(existing?.titleSelector ?: "") }
    var linkSelector by remember { mutableStateOf(existing?.linkSelector ?: "") }
    var sizeSelector by remember { mutableStateOf(existing?.sizeSelector ?: "") }
    var seedersSelector by remember { mutableStateOf(existing?.seedersSelector ?: "") }
    var detailPageLinkSelector by remember { mutableStateOf(existing?.detailPageLinkSelector ?: "") }
    var useHeadlessBrowser by remember { mutableStateOf(existing?.useHeadlessBrowser ?: false) }
    val canSave = label.isNotBlank() && searchUrlTemplate.isNotBlank() && resultItemSelector.isNotBlank()

    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing != null) "Edit \"${existing.label}\"" else "Add a search site") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())
            ) {
                AppTextField(label, { label = it }, label = { Text("Label") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                AppTextField(
                    searchUrlTemplate, { searchUrlTemplate = it },
                    label = { Text("Search URL template ({query})") }, singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                AppTextField(resultItemSelector, { resultItemSelector = it }, label = { Text("Result item selector") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                AppTextField(titleSelector, { titleSelector = it }, label = { Text("Title selector") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                AppTextField(linkSelector, { linkSelector = it }, label = { Text("Link selector") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                AppTextField(sizeSelector, { sizeSelector = it }, label = { Text("Size selector (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                AppTextField(seedersSelector, { seedersSelector = it }, label = { Text("Seeders selector (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                AppTextField(
                    detailPageLinkSelector, { detailPageLinkSelector = it },
                    label = { Text("Detail-page link selector (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = useHeadlessBrowser, onCheckedChange = { useHeadlessBrowser = it })
                    Text(
                        "Site renders results with JavaScript (slower; only if \"View Page Source\" doesn't show the results)",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        SiteProfile(
                            id = existing?.id ?: java.util.UUID.randomUUID().toString(),
                            label = label,
                            searchUrlTemplate = searchUrlTemplate.trim(),
                            resultItemSelector = resultItemSelector.trim(),
                            titleSelector = titleSelector.trim(),
                            linkSelector = linkSelector.trim(),
                            sizeSelector = sizeSelector.trim(),
                            seedersSelector = seedersSelector.trim(),
                            detailPageLinkSelector = detailPageLinkSelector.trim(),
                            useHeadlessBrowser = useHeadlessBrowser
                        )
                    )
                },
                enabled = canSave
            ) { Text(if (existing != null) "Save" else "Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

/**
 * Export everything set up in the app to a file (to move to a new install or another device), or
 * import such a file. Import restarts the app so every screen picks the settings up.
 */
@Composable
private fun SettingsFileRow() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    var imported by remember { mutableStateOf<String?>(null) }
    val exporter = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) scope.launch {
            message = runCatching { com.omniplay.app.data.SettingsTransfer.export(context, uri) }
                .fold({ "Settings exported. The file includes share passwords: keep it private." }, { "Export failed: ${it.message}" })
        }
    }
    val importer = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) scope.launch {
            runCatching { com.omniplay.app.data.SettingsTransfer.import(context, uri) }
                .onSuccess { imported = it.message }
                .onFailure { message = "Import failed: ${it.message}" }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Settings", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        OutlinedButton(onClick = { exporter.launch("OmniPlay settings.json") }) { Text("Export…") }
        OutlinedButton(onClick = { importer.launch(arrayOf("application/json", "text/plain", "*/*")) }) { Text("Import…") }
    }
    message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    imported?.let { text ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = {},
            title = { Text("Settings imported") },
            text = { Text("$text\n\nOmniPlay restarts to load them.") },
            confirmButton = { TextButton(onClick = { com.omniplay.app.data.SettingsTransfer.restart(context) }) { Text("Restart") } }
        )
    }
}

/** At the very bottom: Share / Clear log, Update (only when there's a newer build), the version. */
@Composable
private fun VersionLine() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val version = remember { com.omniplay.app.update.AppUpdater.currentVersion(context) }
    val update by com.omniplay.app.update.AppUpdater.state.collectAsState()
    // Know whether there's something to update to as soon as Settings opens.
    LaunchedEffect(Unit) { com.omniplay.app.update.AppUpdater.checkAtLaunch(context) }
    val available by com.omniplay.app.update.AppUpdater.available.collectAsState()
    // Only what needs saying: progress or a problem (not "you have the latest version").
    val status = when (val s = update) {
        is com.omniplay.app.update.UpdateState.Downloading -> "Downloading ${s.version}…"
        is com.omniplay.app.update.UpdateState.NeedsPermission -> "Allow installs from OmniPlay to update."
        is com.omniplay.app.update.UpdateState.Installing -> "Installing ${s.version}…"
        is com.omniplay.app.update.UpdateState.Failed -> s.message
        else -> ""
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        var logSaved by remember { mutableStateOf<String?>(null) }
        // Save log…: a file on this device (Downloads, or wherever is picked).
        val saveLog = androidx.activity.compose.rememberLauncherForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/plain")
        ) { uri ->
            if (uri != null) logSaved = runCatching { com.omniplay.app.log.AppLog.saveTo(context, uri) }
                .fold({ "Log saved." }, { "Couldn't save the log: ${it.message}" })
        }
        // Log: same layout as the Settings (export/import) row.
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Log", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = { com.omniplay.app.log.AppLog.share(context) }) { Text("Share") }
            OutlinedButton(onClick = {
                saveLog.launch("omniplay-log-${java.text.SimpleDateFormat("yyyy-MM-dd-HHmm", java.util.Locale.US).format(java.util.Date())}.txt")
            }) { Text("Save") }
            OutlinedButton(onClick = { com.omniplay.app.log.AppLog.clear(); logSaved = "Log cleared." }) { Text("Clear") }
        }
        logSaved?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        var inspectStatus by remember { mutableStateOf<String?>(null) }
        // Diagnostic: what another app (e.g. the TV provider's own app) is casting to the picked TV.
        androidx.compose.material3.TextButton(onClick = { inspectStatus = com.omniplay.app.di.ServiceLocator.castManager.inspectTarget() }) {
            Text("Inspect what's casting on the TV")
        }
        inspectStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "OmniPlay version $version",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            Button(onClick = { com.omniplay.app.update.AppUpdater.update(context) }, enabled = available != null) {
                Text("Update")
            }
        }
        if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall)
    }
}

/** Folders left out of scans: list them, include one again, or show them in the Folders view. */
