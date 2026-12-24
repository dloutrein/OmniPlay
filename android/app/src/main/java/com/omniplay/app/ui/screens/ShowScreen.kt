package com.omniplay.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.omniplay.app.artwork.EpisodeDetails
import com.omniplay.app.artwork.guessTitle
import com.omniplay.app.di.ServiceLocator
import com.omniplay.app.model.MediaItem
import com.omniplay.app.model.MediaKind
import com.omniplay.app.model.NetworkShare
import com.omniplay.app.playback.ResumeStore
import com.omniplay.app.ui.components.EpisodeInfo
import com.omniplay.app.ui.components.distinctFiles
import com.omniplay.app.ui.components.episodeInfo
import com.omniplay.app.ui.components.episodeInfoOf
import com.omniplay.app.ui.components.episodeNameOf
import com.omniplay.app.ui.components.titleGradient
import com.omniplay.app.ui.components.searchKey
import com.omniplay.app.ui.theme.BackgroundDark
import com.omniplay.app.ui.theme.Coral
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val EDGE = 40.dp
private val CARD_WIDTH = 206.dp

private data class ShowEpisode(val item: MediaItem, val info: EpisodeInfo)

/** Every episode of [show] in the library, in order, specials (season 0) last. */
private fun episodesOf(items: List<MediaItem>, show: String): List<ShowEpisode> {
    val key = searchKey(show)
    val found = items.filter { it.kind == MediaKind.VIDEO }
        .mapNotNull { item -> episodeInfo(item)?.takeIf { searchKey(it.show) == key }?.let { ShowEpisode(item, it) } }
    val kept = distinctFiles(found.map { it.item }).mapTo(HashSet()) { it.id }
    return found.filter { it.item.id in kept }
        .sortedWith(compareBy({ if (it.info.season == 0) Int.MAX_VALUE else it.info.season }, { it.info.episode }, { it.item.name }))
}

/** Where to start: the episode under way, else the one after the last you finished, else the first. */
private fun startingEpisode(episodes: List<ShowEpisode>, resume: List<ResumeStore.Entry>, finished: List<Pair<String, Long>>): ShowEpisode? {
    val key = episodes.firstOrNull()?.let { searchKey(it.info.show) } ?: return null
    val underWay = resume.firstNotNullOfOrNull { e -> episodes.firstOrNull { it.item.id == e.itemId }?.let { it to e.at } }
    val done = finished.firstNotNullOfOrNull { (name, at) -> episodeInfoOf(name)?.takeIf { searchKey(it.show) == key }?.let { it to at } }
    if (underWay != null && (done == null || underWay.second >= done.second)) return underWay.first
    val next = done?.let { (last, _) ->
        episodes.firstOrNull { it.info.season > last.season || (it.info.season == last.season && it.info.episode > last.episode) }
    }
    return next ?: underWay?.first ?: episodes.first()
}

private fun seasonLabel(season: Int) = if (season == 0) "Specials" else "Season $season"

private fun episodeNumber(info: EpisodeInfo) =
    if (info.season == 0) "Special ${info.episode}" else "Season ${info.season}, episode ${info.episode}"

/**
 * A show on a TV, laid out like Apple TV's: its picture full screen with the title and description
 * over it, and at the bottom every episode of every season in one long row. The season names above
 * the row are shortcuts into it: moving to one scrolls the row to that season.
 */
@Composable
fun ShowScreen(
    show: String,
    items: List<MediaItem>,
    resume: List<ResumeStore.Entry>,
    finished: List<Pair<String, Long>>,
    tmdbApiKey: String,
    shares: List<NetworkShare>,
    /** False while the player covers this screen; focus returns to the episode afterwards. */
    active: Boolean,
    onPlay: (MediaItem) -> Unit,
    onEdit: (MediaItem) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(enabled = active, onBack = onBack)
    // Reading every file name takes a moment in a big library: off the main thread.
    val loaded by produceState<List<ShowEpisode>?>(null, items, show) {
        value = withContext(Dispatchers.Default) { episodesOf(items, show) }
    }
    val episodes = loaded
    if (episodes == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    if (episodes.isEmpty()) {
        // Its last episode was removed, or edited into another show.
        LaunchedEffect(Unit) { onBack() }
        return
    }

    val store = remember { ServiceLocator.showInfo }
    val shows by store.shows.collectAsState()
    val info = shows[searchKey(show)]
    var problem by remember(show) { mutableStateOf<String?>(null) }
    val wanted = remember(episodes) { episodes.mapTo(LinkedHashSet<Pair<Int, Int>>()) { it.info.season to it.info.episode } }
    LaunchedEffect(show, wanted, tmdbApiKey, shares) {
        problem = try {
            store.readShared(show, episodes.map { it.item to it.info }, shares)
            val found = store.get(show, guessTitle(episodes.first().item.name).year, wanted, tmdbApiKey)
            when {
                found != null -> null
                tmdbApiKey.isBlank() -> "No description yet. Fetch this show's info in OmniPlay on your PC, or add a free TMDb key in Settings."
                else -> "No description found on TMDb."
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "Couldn't get the description from TMDb."
        }
    }
    val details = remember(info) { info?.episodes.orEmpty().associateBy { it.season to it.episode } }
    val progress = remember(resume) { resume.filter { it.durationMs > 0 }.associate { it.itemId to it.positionMs.toFloat() / it.durationMs } }

    // The episode that has the focus, or gets it when going down from the seasons.
    var targetId by remember(show) { mutableStateOf((startingEpisode(episodes, resume, finished) ?: episodes.first()).item.id) }
    val target = episodes.indexOfFirst { it.item.id == targetId }.coerceAtLeast(0)
    val season = episodes[target].info.season
    val seasons = remember(episodes) { episodes.map { it.info.season }.distinct() }
    val row = rememberLazyListState(initialFirstVisibleItemIndex = target)
    val scope = rememberCoroutineScope()
    val episodeFocus = remember { FocusRequester() }
    val seasonFocus = remember(seasons) { seasons.associateWith { FocusRequester() } }

    suspend fun focusEpisode(index: Int) {
        // It has to be on screen before it can take the focus.
        if (row.layoutInfo.visibleItemsInfo.none { it.index == index }) row.scrollToItem(index)
        repeat(5) {
            withFrameNanos { }
            if (runCatching { episodeFocus.requestFocus() }.isSuccess) return
        }
    }
    LaunchedEffect(active) { if (active) focusEpisode(target) }

    Box(Modifier.fillMaxSize().background(BackgroundDark)) {
        info?.backdropUrl?.let {
            AsyncImage(model = it, contentDescription = null, contentScale = ContentScale.Crop, alignment = Alignment.TopCenter, modifier = Modifier.fillMaxSize())
        }
        // Darker on the left and at the bottom, where the text is.
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to BackgroundDark.copy(alpha = 0.88f), 0.75f to BackgroundDark.copy(alpha = 0.15f))))
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.25f to Color.Transparent, 0.7f to BackgroundDark.copy(alpha = 0.92f))))

        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).padding(start = EDGE, top = 32.dp, end = EDGE)) {
                Text(show, color = Color.White, fontSize = 34.sp, lineHeight = 40.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val facts = info?.let { it.genres.take(3) + listOfNotNull(it.year) }.orEmpty()
                if (facts.isNotEmpty()) {
                    Text(
                        facts.joinToString(" · "), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, modifier = Modifier.padding(top = 6.dp)
                    )
                }
                (info?.overview ?: problem)?.let {
                    Text(
                        it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 5, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 10.dp).width(520.dp)
                    )
                }
            }

            Row(
                Modifier.fillMaxWidth()
                    .onPreviewKeyEvent { e ->
                        if (e.key != Key.DirectionDown) return@onPreviewKeyEvent false
                        if (e.type == KeyEventType.KeyDown) scope.launch { focusEpisode(target) }
                        true
                    }
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = EDGE),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                seasons.forEach { s ->
                    SeasonTab(
                        label = seasonLabel(s),
                        current = s == season,
                        modifier = Modifier.focusRequester(seasonFocus.getValue(s)),
                        onFocused = {
                            // Coming up from an episode of this season leaves the row where it is.
                            if (s != season) {
                                val first = episodes.indexOfFirst { it.info.season == s }
                                targetId = episodes[first].item.id
                                scope.launch { row.animateScrollToItem(first) }
                            }
                        },
                        onClick = { scope.launch { focusEpisode(target) } }
                    )
                }
            }

            LazyRow(
                state = row,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                contentPadding = PaddingValues(start = EDGE, end = EDGE, top = 14.dp, bottom = 20.dp),
                modifier = Modifier.fillMaxWidth().onPreviewKeyEvent { e ->
                    if (e.key != Key.DirectionUp) return@onPreviewKeyEvent false
                    if (e.type == KeyEventType.KeyDown) runCatching { seasonFocus.getValue(season).requestFocus() }
                    true
                }
            ) {
                itemsIndexed(episodes, key = { _, e -> e.item.id }) { index, episode ->
                    EpisodeCard(
                        episode = episode,
                        details = details[episode.info.season to episode.info.episode],
                        progress = progress[episode.item.id],
                        modifier = if (index == target) Modifier.focusRequester(episodeFocus) else Modifier,
                        onFocused = { targetId = episode.item.id },
                        onLongClick = { onEdit(episode.item) },
                        onClick = { onPlay(episode.item) }
                    )
                }
            }
        }
    }
}

@Composable
private fun SeasonTab(label: String, current: Boolean, modifier: Modifier, onFocused: () -> Unit, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    Text(
        label,
        color = when {
            focused -> BackgroundDark
            current -> Color.White
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        },
        fontSize = 14.sp,
        fontWeight = if (current || focused) FontWeight.SemiBold else FontWeight.Normal,
        modifier = modifier
            .onFocusChanged {
                if (it.isFocused && !focused) onFocused()
                focused = it.isFocused
            }
            .clip(shape)
            .background(if (focused) Color.White else if (current) Color(0x33FFFFFF) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp)
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EpisodeCard(
    episode: ShowEpisode,
    details: EpisodeDetails?,
    progress: Float?,
    modifier: Modifier,
    onFocused: () -> Unit,
    onLongClick: () -> Unit,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val item = episode.item
    val shape = RoundedCornerShape(10.dp)
    val title = item.episodeTitle?.trim()?.ifEmpty { null } ?: details?.name ?: episodeNameOf(item.name) ?: "Episode ${episode.info.episode}"
    Column(
        modifier.width(CARD_WIDTH)
            .onFocusChanged {
                if (it.isFocused && !focused) onFocused()
                focused = it.isFocused
            }
            // The outline below shows the focus; no grey veil over the text.
            .combinedClickable(interactionSource = null, indication = null, onLongClick = onLongClick, onClick = onClick)
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                .scale(if (focused) 1.05f else 1f)
                .clip(shape)
                .background(titleGradient(item.name))
                .then(if (focused) Modifier.border(3.dp, Coral, shape) else Modifier)
        ) {
            (details?.stillUrl ?: item.artworkUrl)?.let {
                AsyncImage(model = it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            }
            progress?.let {
                Box(
                    Modifier.align(Alignment.BottomCenter).padding(8.dp).fillMaxWidth().height(4.dp)
                        .clip(RoundedCornerShape(2.dp)).background(Color(0x47FFFFFF))
                ) { Box(Modifier.fillMaxWidth(it.coerceIn(0.03f, 1f)).fillMaxHeight().background(Coral)) }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(episodeNumber(episode.info), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        Text(
            title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = Color.White,
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        // Always three lines tall, so the row keeps its height from one episode to the next.
        Text(
            details?.overview.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            minLines = 3, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp)
        )
    }
}
