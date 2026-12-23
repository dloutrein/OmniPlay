package com.omniplay.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import coil.compose.AsyncImage
import com.omniplay.app.games.GameSystem
import com.omniplay.app.games.Games
import com.omniplay.app.model.MediaItem
import com.omniplay.app.model.MediaKind
import com.omniplay.app.ui.LibraryViewModel
import kotlinx.coroutines.launch

/**
 * Games: the NES and Super Nintendo games found in your folders and shares, with box art, the ones
 * played lately first. Picking one plays it (see GameActivity).
 */
@Composable
fun GamesScreen(viewModel: LibraryViewModel, isTv: Boolean, onPickImage: (onPicked: (String) -> Unit) -> Unit = {}) {
    val context = LocalContext.current
    val items by viewModel.libraryItems.collectAsState()
    // Long press: pick the box art by hand.
    var editing by remember { mutableStateOf<MediaItem?>(null) }
    editing?.let { game ->
        BoxArtDialog(
            game,
            onPickImage = onPickImage,
            onDismiss = { editing = null },
            onSet = { url ->
                viewModel.updateItemMetadata(game.title ?: "", game.year ?: "", game.tags, url, game)
                editing = null
            }
        )
    }
    // Re-read "last played" when coming back from a game.
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        refresh++
        onPauseOrDispose { }
    }
    val games = remember(items) { items.filter { it.kind == MediaKind.GAME }.sortedBy { Games.title(it).lowercase() } }
    val recent = remember(games, refresh) {
        games.map { it to Games.lastPlayed(context, it) }.filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }.take(12)
    }
    val bySystem = remember(games) { games.groupBy { GameSystem.guess(it) } }

    if (games.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Rounded.SportsEsports, contentDescription = null, modifier = Modifier.size(56.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("No games yet", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Add a folder or share with your NES (.nes) or Super Nintendo (.sfc, .smc) games in Settings. " +
                        "Zipped games count when they're in a folder named like \"Games\", \"ROMs\", \"NES\" or \"SNES\". " +
                        "Play with a Bluetooth or USB game controller.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        return
    }

    LazyVerticalGrid(
        columns = GridCells.Adaptive(if (isTv) 150.dp else 120.dp),
        contentPadding = PaddingValues(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        fun section(title: String, list: List<MediaItem>, keyPrefix: String) {
            if (list.isEmpty()) return
            item(span = { GridItemSpan(maxLineSpan) }, key = "header-$keyPrefix") {
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
            }
            items(list, key = { "$keyPrefix-${it.id}" }) { game ->
                GameTile(game, onLongClick = { editing = game }) { Games.launch(context, game) }
            }
        }
        section("Played lately", recent, "recent")
        section("Super Nintendo", bySystem[GameSystem.SNES].orEmpty(), "snes")
        section("NES", bySystem[GameSystem.NES].orEmpty(), "nes")
        section("Other games", bySystem[null].orEmpty(), "other")
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun GameTile(game: MediaItem, onLongClick: () -> Unit, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Column(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .onFocusChanged { focused = it.isFocused }
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .then(if (focused) Modifier.border(2.dp, Color.White, RoundedCornerShape(8.dp)) else Modifier)
            .padding(4.dp)
    ) {
        BoxArt(game, Modifier.fillMaxWidth().aspectRatio(3f / 4f).clip(RoundedCornerShape(6.dp)))
        Text(
            Games.title(game),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp)
        )
    }
}

/** Box art from libretro's thumbnail collection, trying name variants; a console icon if none matches. */
@Composable
private fun BoxArt(game: MediaItem, modifier: Modifier) {
    // The picture found with a long press first, then name guesses.
    val urls = remember(game.id, game.artworkUrl) { listOfNotNull(game.artworkUrl) + Games.boxArtUrls(game) }
    var index by remember(game.id, game.artworkUrl) { mutableIntStateOf(0) }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        if (index < urls.size) {
            AsyncImage(
                model = urls[index],
                contentDescription = Games.title(game),
                contentScale = ContentScale.Fit,
                onError = { index++ },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Rounded.SportsEsports, contentDescription = null, modifier = Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(GameSystem.guess(game)?.label ?: "Game", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/**
 * Box art by hand: the closest names in libretro's collection (search by another name if needed), a
 * picture from this device, or a picture's web address.
 */
@Composable
private fun BoxArtDialog(game: MediaItem, onPickImage: (onPicked: (String) -> Unit) -> Unit, onDismiss: () -> Unit, onSet: (String) -> Unit) {
    val context = LocalContext.current
    var query by remember { mutableStateOf(Games.title(game)) }
    var results by remember { mutableStateOf<List<Games.BoxArtMatch>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var address by remember { mutableStateOf("") }
    var searchToken by remember { mutableIntStateOf(0) }
    androidx.compose.runtime.LaunchedEffect(searchToken) {
        results = null
        error = null
        runCatching { Games.searchBoxArt(context, game, query) }
            .onSuccess { results = it }
            .onFailure { error = "Couldn't search: ${it.message}" }
    }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Box art for ${Games.title(game)}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    androidx.compose.material3.OutlinedTextField(
                        value = query, onValueChange = { query = it }, singleLine = true,
                        label = { Text("Search by name") }, modifier = Modifier.weight(1f)
                    )
                    androidx.compose.material3.TextButton(onClick = { searchToken++ }) { Text("Search") }
                }
                when {
                    error != null -> Text(error!!, style = MaterialTheme.typography.bodySmall)
                    results == null -> Text("Searching…", style = MaterialTheme.typography.bodySmall)
                    results!!.isEmpty() -> Text("Nothing found. Try another name.", style = MaterialTheme.typography.bodySmall)
                    else -> androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(results!!, key = { it.url }) { match ->
                            var focused by remember { mutableStateOf(false) }
                            Column(
                                Modifier.width(96.dp).clip(RoundedCornerShape(6.dp))
                                    .onFocusChanged { focused = it.isFocused }
                                    .then(if (focused) Modifier.border(2.dp, Color.White, RoundedCornerShape(6.dp)) else Modifier)
                                    .clickable { onSet(match.url) }.padding(4.dp)
                            ) {
                                AsyncImage(
                                    model = match.url, contentDescription = match.name, contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxWidth().aspectRatio(3f / 4f).background(MaterialTheme.colorScheme.surfaceVariant)
                                )
                                Text(match.name, style = MaterialTheme.typography.labelSmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                androidx.compose.material3.OutlinedButton(onClick = { onPickImage { uri -> onSet(uri) } }, modifier = Modifier.fillMaxWidth()) {
                    Text("Pick a picture on this device…")
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    androidx.compose.material3.OutlinedTextField(
                        value = address, onValueChange = { address = it }, singleLine = true,
                        label = { Text("Or a picture's web address") }, modifier = Modifier.weight(1f)
                    )
                    androidx.compose.material3.TextButton(
                        onClick = { onSet(address.trim()) },
                        enabled = address.trim().startsWith("http")
                    ) { Text("Use") }
                }
            }
        },
        confirmButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Close") } }
    )
}
