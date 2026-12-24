package com.omniplay.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.omniplay.app.model.MediaItem
import com.omniplay.app.model.MediaKind
import com.omniplay.app.playback.ResumeStore

private val Coral = Color(0xFFFF5A4E)
private val EPISODE = Regex("""^(.*?)[\s._-]+S(\d{1,2})[\s._-]?E(\d{1,3})""", RegexOption.IGNORE_CASE)
/** "Show 1x05" */
private val EPISODE_X = Regex("""^(.*?)[\s._-]+(\d{1,2})x(\d{2,3})\b""", RegexOption.IGNORE_CASE)
/** Anime-style "[Group] Show - 05 [1080p]" (season 1). */
private val EPISODE_DASH = Regex("""^(.*?)\s+-\s+(\d{1,4})(?:v\d)?(?:\s*[\[(]|\s*$)""")
private val GROUP_TAG = Regex("""^\s*\[[^\]]*]\s*""")
private val QUALITY_CUT = Regex("""[(\[]?\b(19\d{2}|20\d{2}|2160p|1080p|720p|480p|x26[45]|h ?26[45]|hevc|web|webrip|web-dl|bluray|brrip|hdtv)\b""", RegexOption.IGNORE_CASE)
private val YEAR = Regex("""\b(19\d{2}|20\d{2})\b""")

data class EpisodeInfo(val show: String, val season: Int, val episode: Int)

/**
 * The episode an item is: the season/episode set in edit info (the show is its title), else what
 * its file name says ("The.Bear.S05E03", "Show 1x05", "[Group] Show - 05"); null for a movie.
 */
fun episodeInfo(item: MediaItem): EpisodeInfo? {
    if (item.season != null && item.episode != null) {
        val show = item.title?.trim()?.takeIf { it.isNotEmpty() } ?: episodeInfoOf(item.name)?.show ?: cleanTitle(item)
        return EpisodeInfo(show, item.season, item.episode)
    }
    return episodeInfoOf(item.name)
}

/**
 * Text as a search compares it: lower case, no accents, every run of dots, dashes, colons and
 * other punctuation a single space ("The.Lord.of.the.Rings - The Rings of Power" →
 * "the lord of the rings the rings of power"). Same rules as Windows.
 */
fun searchKey(text: String): String =
    java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
        .replace(ACCENTS, "")
        .lowercase()
        .replace(NOT_WORD, " ")
        .trim()
private val ACCENTS = Regex("\\p{M}+")
private val NOT_WORD = Regex("[^\\p{L}\\p{N}]+")

/** Same, from a file name only. */
fun episodeInfoOf(name: String): EpisodeInfo? {
    fun clean(raw: String) = raw.replace(GROUP_TAG, "").replace(Regex("[._]+"), " ").replace(Regex("\\s+"), " ").trim()
    EPISODE.find(name)?.let { m ->
        val show = clean(m.groupValues[1])
        return if (show.isEmpty()) null else EpisodeInfo(show, m.groupValues[2].toInt(), m.groupValues[3].toInt())
    }
    EPISODE_X.find(name)?.let { m ->
        val show = clean(m.groupValues[1])
        if (show.isNotEmpty()) return EpisodeInfo(show, m.groupValues[2].toInt(), m.groupValues[3].toInt())
    }
    EPISODE_DASH.find(name.substringBeforeLast('.'))?.let { m ->
        val show = clean(m.groupValues[1])
        if (show.isNotEmpty()) return EpisodeInfo(show, 1, m.groupValues[2].toInt())
    }
    return null
}

private fun cleanTitle(item: MediaItem): String {
    val base = item.name.substringBeforeLast('.').replace(Regex("[._]+"), " ")
    val cut = QUALITY_CUT.find(base)?.range?.first ?: -1
    val title = (if (cut > 0) base.substring(0, cut) else base).trimEnd(' ', '(', '[', '-').trim().ifEmpty { base.trim() }
    // A year at the very start ("1967 Astérix le Gaulois") is the year, not part of the title.
    return title.replace(Regex("""^(19|20)\d{2}\s+(?=\S)"""), "").ifEmpty { title }
}

/** Where an episode's name stops in a release name: year, quality, source, codec, audio, language... */
private val RELEASE_NOISE = Regex(
    """[(\[]?\b(19\d{2}|20\d{2}|2160p|1080p|720p|576p|480p|4k|uhd|hdr\d*|x26[45]|h ?26[45]|hevc|avc|av1|10 ?bits?|""" +
        """web|webrip|web-?dl|bluray|blu-ray|bdrip|brrip|dvdrip|hdtv|remux|repack|proper|internal|amzn|nf|dsnp|hmax|atvp|""" +
        """aac\d?|e?-?ac3|ddp?\d?|dts|atmos|truehd|multi|vff|vfq|vfi|vf2?|vostfr|subfrench|truefrench|french|english|eng)\b""",
    RegexOption.IGNORE_CASE
)
/** More episodes in the same file, right after the first: "E02", "-E02", "-02". */
private val MORE_EPISODES = Regex("""^(?:-?E\d{1,3}\b|-\d{1,3}\b)+""", RegexOption.IGNORE_CASE)

/**
 * The episode's name a file name carries after its S01E02 ("Show.S01E02.The.Pilot.1080p.mkv" →
 * "The Pilot"); null when there's none ("Show.S01E02.FRENCH.1080p.mkv").
 */
fun episodeNameOf(name: String): String? {
    val base = name.substringBeforeLast('.')
    val m = EPISODE.find(base) ?: EPISODE_X.find(base) ?: return null
    val rest = base.substring(m.range.last + 1).replace(MORE_EPISODES, "").replace(Regex("[._]+"), " ")
    val cut = RELEASE_NOISE.find(rest)?.range?.first ?: rest.length
    return rest.substring(0, cut)
        .replace(Regex("""^[\s\-–:|]+"""), "").replace(Regex("""[\s\-–:|(\[]+$"""), "")
        .replace(Regex("\\s+"), " ")
        .takeIf { it.isNotEmpty() && !it.all(Char::isDigit) }
}

/** An episode's card: "S01E02 · Its name" (TMDb's, else the file name's), or just "S01E02". */
private fun episodeLabel(item: MediaItem, ep: EpisodeInfo): String {
    val code = "S%02dE%02d".format(ep.season, ep.episode)
    val name = item.episodeTitle?.trim()?.ifEmpty { null } ?: episodeNameOf(item.name)
    return if (name != null) "$code · $name" else code
}

fun displayTitle(item: MediaItem): String {
    // Season/episode set in edit info: "S01E02 · Episode name".
    if (item.season != null && item.episode != null) episodeInfo(item)?.let { return episodeLabel(item, it) }
    if (item.titleEdited && !item.title.isNullOrBlank()) return item.title
    episodeInfo(item)?.let { return episodeLabel(item, it) }
    return item.title ?: cleanTitle(item)
}

private fun displayYear(item: MediaItem): String? =
    item.year ?: if (episodeInfo(item) != null) null else YEAR.find(item.name)?.value

private fun timeLeft(e: ResumeStore.Entry): String =
    if (e.durationMs > 0) {
        val left = ((e.durationMs - e.positionMs) / 60_000).coerceAtLeast(0)
        if (left >= 60) "${left / 60} h ${left % 60} min left" else "$left min left"
    } else "Stopped at ${e.positionMs / 60_000} min"

internal fun titleGradient(seed: String): Brush {
    val hue = ((seed.hashCode().toLong() and 0xffffffffL) % 360).toFloat()
    return Brush.verticalGradient(listOf(Color.hsl(hue, 0.32f, 0.30f), Color.hsl((hue + 30f) % 360f, 0.40f, 0.09f)))
}

/**
 * Shows, Movies, Music and Images show a random pick: shuffled once per app start (so a row
 * doesn't jump around while a scan fills the library in), different the next time.
 */
private val SESSION_SEED = kotlin.random.Random.nextLong().toString()

private fun shuffleKey(key: String): Int = "$SESSION_SEED|$key".hashCode() * -0x61c88647

private data class Rows(
    val continuing: List<Pair<ResumeStore.Entry, MediaItem>>,
    /** For each show you recently finished an episode of: the next one you have. */
    val nextUp: List<MediaItem>,
    val recent: List<MediaItem>,
    val shows: List<Triple<String, MediaItem, Int>>,
    val movies: List<MediaItem>,
    /** One tile per folder holding songs: (folder name, a song in it for the art, how many). */
    val music: List<Triple<String, MediaItem, Int>>,
    /** The newest pictures. */
    val images: List<MediaItem> = emptyList()
)

/**
 * One entry per file: the same file found in two places (e.g. a local folder and a share, same
 * name and size) shows once, preferring the local copy.
 */
internal fun distinctFiles(items: List<MediaItem>): List<MediaItem> =
    items.groupBy { "${it.name.lowercase()}|${it.sizeBytes}" }
        .values.map { copies -> copies.firstOrNull { it.sourceType == com.omniplay.app.model.MediaSourceType.LOCAL } ?: copies.first() }

private fun buildRows(all: List<MediaItem>, resume: List<ResumeStore.Entry>, finished: List<Pair<String, Long>>): Rows {
    val byId = all.associateBy { it.id }
    val items = distinctFiles(all)
    val continuing = resume.mapNotNull { e -> byId[e.itemId]?.let { e to it } }
        .distinctBy { (_, item) -> "${item.name.lowercase()}|${item.sizeBytes}" }
    val videos = items.filter { it.kind == MediaKind.VIDEO }
    val inProgress = continuing.mapTo(HashSet()) { "${it.second.name.lowercase()}|${it.second.sizeBytes}" }
    val episodes = videos.mapNotNull { v -> episodeInfo(v)?.let { v to it } }
    val seenShows = HashSet<String>()
    val nextUp = finished.mapNotNull { (name, _) ->
        val done = episodeInfoOf(name) ?: return@mapNotNull null
        val show = searchKey(done.show)
        if (!seenShows.add(show)) return@mapNotNull null
        episodes
            .filter { (_, e) -> searchKey(e.show) == show && (e.season > done.season || (e.season == done.season && e.episode > done.episode)) }
            .minWithOrNull(compareBy({ it.second.season }, { it.second.episode }))
            ?.first?.takeIf { "${it.name.lowercase()}|${it.sizeBytes}" !in inProgress }
    }
    val recent = videos.sortedByDescending { it.modifiedAtMillis }.take(24)
    val shows = linkedMapOf<String, Triple<String, MediaItem, Int>>()
    val movies = mutableListOf<MediaItem>()
    for (v in videos) {
        val ep = episodeInfo(v)
        if (ep == null) { movies += v; continue }
        val key = searchKey(ep.show)
        val prev = shows[key]
        shows[key] = if (prev == null) Triple(ep.show, v, 1)
        else Triple(prev.first, if (v.modifiedAtMillis > prev.second.modifiedAtMillis) v else prev.second, prev.third + 1)
    }
    return Rows(
        continuing = continuing,
        nextUp = nextUp,
        recent = recent,
        shows = shows.values.sortedBy { shuffleKey(it.first.lowercase()) },
        movies = movies.sortedBy { shuffleKey(it.id) },
        music = items.filter { it.kind == MediaKind.AUDIO }
            .groupBy { "${it.sourceType}|${it.folderId ?: it.shareId}|${it.folderPath}" }
            .values.map { songs ->
                val cover = songs.firstOrNull { it.artworkUrl != null } ?: songs.maxBy { it.modifiedAtMillis }
                Triple(cover.folderPath.substringAfterLast('/').ifEmpty { "Music" }, cover, songs.size)
            }
            .sortedBy { (_, cover, _) -> shuffleKey("${cover.sourceType}|${cover.folderId ?: cover.shareId}|${cover.folderPath}") }
            .take(24),
        images = items.filter { it.kind == MediaKind.IMAGE }.sortedBy { shuffleKey(it.id) }.take(24)
    )
}

/**
 * The Library's home in the Cinema style: rows — On now (TV), Continue watching, Next up, Recently
 * added, Shows, Movies, Music. A poster plays (or, for a show, lists its episodes); on a TV the
 * focused poster grows with a coral outline.
 */
@Composable
fun CinemaHome(
    items: List<MediaItem>,
    resume: List<ResumeStore.Entry>,
    isTv: Boolean,
    /** Finished items (file name, when), newest first, for "Next up". */
    finished: List<Pair<String, Long>> = emptyList(),
    onPlay: (MediaItem) -> Unit,
    /** A show's poster: its screen on a TV, a search for its episodes on a phone. */
    onOpenShow: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** What's on now on the last channels you watched ("On now", the first row). */
    nowOn: List<com.omniplay.app.tv.TvGuideController.NowOn> = emptyList(),
    tuningChannel: Int? = null,
    onWatchChannel: (com.omniplay.app.tv.TvChannel) -> Unit = {},
    onOpenGuide: () -> Unit = {},
    /** Long press on a file: edit its info. */
    onEdit: (MediaItem) -> Unit = {},
    /** A music folder tile: open the folder this song is in. */
    onOpenFolderOf: (MediaItem) -> Unit = {},
    /** A picture: show it in the app. */
    onViewImage: (MediaItem) -> Unit = {},
    /** What to load to draw a picture file itself (see imageModel). */
    imageModel: (MediaItem) -> Any? = { null },
    /** Podcast episodes started and not finished (Audio), and the saved radio stations. */
    audioContinue: List<com.omniplay.app.audio.EpisodeProgress> = emptyList(),
    savedStations: List<com.omniplay.app.audio.RadioStation> = emptyList(),
    /** Back from this show's screen: its poster takes the focus again. */
    returnToShow: String? = null,
    onReturned: () -> Unit = {}
) {
    val audioPlayer = com.omniplay.app.di.ServiceLocator.audioPlayer
    // Grouping a big library takes a moment: done off the main thread so scrolling never stutters.
    val rows by androidx.compose.runtime.produceState<Rows?>(initialValue = null, items, resume, finished) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { buildRows(items, resume, finished) }
    }
    val ready = rows ?: run {
        if (items.isNotEmpty()) {
            Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { androidx.compose.material3.CircularProgressIndicator() }
            return
        }
        Rows(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
    }
    if (nowOn.isEmpty() && ready.recent.isEmpty() && ready.continuing.isEmpty() && ready.music.isEmpty() && ready.images.isEmpty() &&
        audioContinue.isEmpty() && savedStations.isEmpty() && items.none { it.kind == MediaKind.GAME }) {
        Text(
            "No videos yet. Add a folder or a network share in Settings; it's scanned automatically.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier.padding(24.dp)
        )
        return
    }
    val posterWidth = if (isTv) 150.dp else 112.dp
    val context = androidx.compose.ui.platform.LocalContext.current
    // Re-read the last game / station when coming back to Home.
    var resumed by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        resumed++
        onPauseOrDispose { }
    }
    val lastGame = remember(items, resumed) {
        items.filter { it.kind == MediaKind.GAME }
            .map { it to com.omniplay.app.games.Games.lastPlayed(context, it) }
            .filter { it.second > 0 }.maxByOrNull { it.second }?.first
    }
    val lastStation = remember(resumed, savedStations) { audioPlayer.lastStation() }
    val continueCards = buildList {
        nowOn.firstOrNull()?.let { on ->
            val program = on.program
            val now = System.currentTimeMillis()
            add(
                ContinueCard(
                    "tv", if (tuningChannel == on.channel.id) "Opening…" else "● LIVE",
                    program?.title ?: on.channel.name,
                    listOfNotNull(on.channel.number?.toString(), on.channel.name).joinToString(" · "),
                    listOfNotNull(program?.imageUrl, on.channel.logoUrl),
                    crop = program?.imageUrl != null,
                    progress = program?.let { ((now - it.start).toFloat() / (it.end - it.start).coerceAtLeast(1)).coerceIn(0f, 1f) }
                ) { onWatchChannel(on.channel) }
            )
        }
        ready.continuing.firstOrNull()?.let { (entry, item) ->
            add(
                ContinueCard(
                    "video", "VIDEO", displayTitle(item), timeLeft(entry) ?: "", listOfNotNull(item.artworkUrl),
                    progress = if (entry.durationMs > 0) entry.positionMs.toFloat() / entry.durationMs else null,
                    onLongClick = { onEdit(item) }
                ) { onPlay(item) }
            )
        }
        audioContinue.firstOrNull()?.let { p ->
            val left = ((p.durationMs - p.positionMs).coerceAtLeast(0) / 60_000).toInt()
            add(
                ContinueCard(
                    "podcast", "PODCAST", p.episode.title, if (p.durationMs > 0) "$left min left · ${p.episode.podcastTitle}" else p.episode.podcastTitle,
                    listOfNotNull(p.episode.artwork), crop = false,
                    progress = if (p.durationMs > 0) p.positionMs.toFloat() / p.durationMs else null
                ) { audioPlayer.playEpisode(p.episode) }
            )
        }
        lastStation?.let { st ->
            add(ContinueCard("radio", "RADIO", st.name, st.country ?: "Radio", listOfNotNull(st.favicon), crop = false) { audioPlayer.playStation(st) })
        }
        lastGame?.let { game ->
            add(
                ContinueCard(
                    "game", "GAME", com.omniplay.app.games.Games.title(game),
                    com.omniplay.app.games.GameSystem.guess(game)?.label ?: "Game",
                    listOfNotNull(game.artworkUrl) + com.omniplay.app.games.Games.boxArtUrls(game), crop = false
                ) { com.omniplay.app.games.Games.launch(context, game) }
            )
        }
    }

    val showFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(returnToShow) {
        if (returnToShow == null) return@LaunchedEffect
        repeat(10) {
            androidx.compose.runtime.withFrameNanos { }
            if (runCatching { showFocus.requestFocus() }.isSuccess) return@repeat
        }
        onReturned()
    }

    LazyColumn(modifier, verticalArrangement = Arrangement.spacedBy(18.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        // One "Continue" row first: the last of each kind — live TV, a video, a podcast, radio, a game.
        if (continueCards.isNotEmpty()) item(key = "continue") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Continue", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(vertical = 6.dp, horizontal = 4.dp)) {
                    items(continueCards, key = { it.key }) { card -> ContinueCardView(card, width = if (isTv) 280.dp else 220.dp) }
                }
            }
        }
        if (ready.nextUp.isNotEmpty()) item(key = "nextup") {
            PosterRow("Next up") {
                items(ready.nextUp, key = { it.id }) { item ->
                    Poster(item, displayTitle(item), "Next episode", width = posterWidth, onLongClick = { onEdit(item) }) { onPlay(item) }
                }
            }
        }
        if (ready.recent.isNotEmpty()) item(key = "recent") {
            PosterRow("Recently added") {
                items(ready.recent, key = { it.id }) { item -> Poster(item, displayTitle(item), displayYear(item), width = posterWidth, onLongClick = { onEdit(item) }) { onPlay(item) } }
            }
        }
        if (ready.shows.isNotEmpty()) item(key = "shows") {
            PosterRow("Shows") {
                items(ready.shows, key = { it.first }) { (show, item, count) ->
                    Poster(item, show, "Show · $count episode${if (count == 1) "" else "s"}", width = posterWidth, group = count, focusRequester = showFocus.takeIf { show == returnToShow }) { onOpenShow(show) }
                }
            }
        }
        if (ready.movies.isNotEmpty()) item(key = "movies") {
            PosterRow("Movies") {
                items(ready.movies, key = { it.id }) { item -> Poster(item, displayTitle(item), displayYear(item), width = posterWidth, onLongClick = { onEdit(item) }) { onPlay(item) } }
            }
        }
        if (ready.music.isNotEmpty()) item(key = "music") {
            PosterRow("Music") {
                items(ready.music, key = { "${it.second.sourceType}|${it.second.folderId ?: it.second.shareId}|${it.second.folderPath}" }) { (name, cover, count) ->
                    // A folder of songs: opens it in Folders.
                    Poster(cover, name, "$count song${if (count == 1) "" else "s"}", width = posterWidth, group = count) { onOpenFolderOf(cover) }
                }
            }
        }
        if (savedStations.isNotEmpty()) item(key = "radio") {
            PosterRow("Radio") {
                // A random pick each start, like the other rows below Recently added.
                items(savedStations.distinctBy { it.id }.sortedBy { shuffleKey("radio|" + it.id) }, key = { "st:" + it.id }) { st ->
                    AudioTile(st.name, st.country ?: "Radio", st.favicon, progress = null, width = posterWidth) { audioPlayer.playStation(st) }
                }
            }
        }
        if (ready.images.isNotEmpty()) item(key = "images") {
            PosterRow("Images") {
                items(ready.images, key = { it.id }) { item ->
                    // The picture itself as the tile; opens in the app's viewer.
                    Poster(
                        item, item.title ?: item.name.substringBeforeLast('.'), null, width = posterWidth,
                        model = item.artworkUrl ?: imageModel(item), badge = null,
                        onLongClick = { onEdit(item) }
                    ) { onViewImage(item) }
                }
            }
        }
    }
}

/** A podcast episode or radio station on Home: square art, title, a line under it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AudioTile(title: String, sub: String, art: String?, progress: Float?, width: androidx.compose.ui.unit.Dp, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Column(Modifier.width(width).onFocusChanged { focused = it.isFocused }.combinedClickable(onClick = onClick)) {
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier.fillMaxWidth().aspectRatio(1f)
                .scale(if (focused) 1.06f else 1f)
                .clip(RoundedCornerShape(10.dp))
                .background(titleGradient(title))
                .then(if (focused) Modifier.border(3.dp, Coral, RoundedCornerShape(10.dp)) else Modifier)
        ) {
            if (!art.isNullOrBlank()) AsyncImage(model = art, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            Text(
                "♪", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).clip(RoundedCornerShape(50)).background(Color(0x99000000)).padding(horizontal = 7.dp, vertical = 3.dp)
            )
            progress?.let { p ->
                Box(
                    Modifier.align(Alignment.BottomCenter).padding(8.dp).fillMaxWidth().height(4.dp)
                        .clip(RoundedCornerShape(2.dp)).background(Color(0x47FFFFFF))
                ) { Box(Modifier.fillMaxWidth(p.coerceIn(0.03f, 1f)).height(4.dp).background(Coral)) }
            }
        }
        Text(title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
        Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun PosterRow(title: String, content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(vertical = 6.dp, horizontal = 4.dp), content = content)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Poster(
    item: MediaItem,
    label: String,
    sub: String?,
    progress: Float? = null,
    width: androidx.compose.ui.unit.Dp,
    /** A show (opens a list of episodes) rather than a file (plays): drawn as a stack with a badge. */
    group: Int? = null,
    /** Long press (or long OK on a remote): edit this file's info. */
    onLongClick: (() -> Unit)? = null,
    /** What to draw on the poster (its artwork by default; a picture shows itself). */
    model: Any? = item.artworkUrl,
    /** Top-right badge (none for a picture). */
    badge: String? = if (group != null) "📂 $group" else "▶",
    focusRequester: androidx.compose.ui.focus.FocusRequester? = null,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    Column(
        Modifier.width(width)
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .onFocusChanged { focused = it.isFocused }
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        if (group == null) Spacer(Modifier.height(8.dp))
        if (group != null) {
            // Two card edges peeking above: "there's more than one in here".
            Box(Modifier.padding(horizontal = 12.dp).fillMaxWidth().height(4.dp).clip(RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp)).background(Color(0x33FFFFFF)))
            Box(Modifier.padding(horizontal = 6.dp).fillMaxWidth().height(4.dp).clip(RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp)).background(Color(0x55FFFFFF)))
        }
        Box(
            Modifier.fillMaxWidth().aspectRatio(2f / 3f)
                .scale(if (focused) 1.06f else 1f)
                .clip(RoundedCornerShape(10.dp))
                .background(titleGradient(label))
                .then(if (focused) Modifier.border(3.dp, Coral, RoundedCornerShape(10.dp)) else Modifier)
        ) {
            if (model != null) {
                AsyncImage(model = model, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            } else {
                Text(
                    label, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 16.sp,
                    maxLines = 4, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.BottomStart).padding(start = 8.dp, end = 8.dp, bottom = 18.dp)
                )
            }
            // Top-right badge: ▶ plays this file; 📂 n opens a show's episodes.
            if (badge != null) Text(
                badge,
                color = Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)
                    .clip(RoundedCornerShape(50)).background(Color(0x99000000)).padding(horizontal = 7.dp, vertical = 3.dp)
            )
            progress?.let { p ->
                Box(
                    Modifier.align(Alignment.BottomCenter).padding(horizontal = 8.dp, vertical = 8.dp)
                        .fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x47FFFFFF))
                ) {
                    Box(Modifier.fillMaxWidth(p.coerceIn(0.03f, 1f)).height(4.dp).background(Coral))
                }
            }
        }
        if (model != null) {
            Text(
                label, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp)
            )
        }
        sub?.let {
            Text(
                it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, modifier = Modifier.padding(top = 2.dp)
            )
        }
        Spacer(Modifier.height(0.dp))
    }
}

/** One tile of Home's Continue row (any kind: live TV, video, podcast, radio, game). */
private class ContinueCard(
    val key: String,
    val badge: String,
    val title: String,
    val sub: String,
    /** Pictures to try in order (the next one when one doesn't load). */
    val pictures: List<String>,
    val crop: Boolean = true,
    val progress: Float? = null,
    val onLongClick: (() -> Unit)? = null,
    val onClick: () -> Unit
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ContinueCardView(card: ContinueCard, width: androidx.compose.ui.unit.Dp) {
    var focused by remember { mutableStateOf(false) }
    var picture by remember(card.key, card.pictures) { androidx.compose.runtime.mutableIntStateOf(0) }
    Column(Modifier.width(width).onFocusChanged { focused = it.isFocused }.combinedClickable(onClick = card.onClick, onLongClick = card.onLongClick)) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                .scale(if (focused) 1.04f else 1f)
                .clip(RoundedCornerShape(10.dp))
                .background(titleGradient(card.title))
                .then(if (focused) Modifier.border(3.dp, Coral, RoundedCornerShape(10.dp)) else Modifier)
        ) {
            card.pictures.getOrNull(picture)?.let { url ->
                AsyncImage(
                    model = url, contentDescription = null,
                    contentScale = if (card.crop) ContentScale.Crop else ContentScale.Fit,
                    onError = { picture++ },
                    modifier = Modifier.fillMaxSize().padding(if (card.crop) 0.dp else 14.dp)
                )
            }
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE60B0D12)))))
            Text(
                card.badge,
                color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopStart).padding(8.dp)
                    .clip(RoundedCornerShape(50)).background(Coral).padding(horizontal = 7.dp, vertical = 2.dp)
            )
            Column(Modifier.align(Alignment.BottomStart).padding(10.dp)) {
                Text(card.title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                card.progress?.let { p ->
                    Box(Modifier.padding(top = 6.dp).fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x47FFFFFF))) {
                        Box(Modifier.fillMaxWidth(p.coerceIn(0.03f, 1f)).height(3.dp).background(Coral))
                    }
                }
            }
        }
        Text(
            card.sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp)
        )
    }
}

/** A live channel: the show's picture (or the channel logo), "LIVE", what's on and how far into it. */
@Composable
private fun ChannelNowCard(
    on: com.omniplay.app.tv.TvGuideController.NowOn,
    width: androidx.compose.ui.unit.Dp,
    tuning: Boolean,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val program = on.program
    val now = System.currentTimeMillis()
    val progress = program?.let { ((now - it.start).toFloat() / (it.end - it.start).coerceAtLeast(1)).coerceIn(0f, 1f) }
    Column(Modifier.width(width).onFocusChanged { focused = it.isFocused }.clickable(onClick = onClick)) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                .scale(if (focused) 1.04f else 1f)
                .clip(RoundedCornerShape(10.dp))
                .background(titleGradient(on.channel.name))
                .then(if (focused) Modifier.border(3.dp, Coral, RoundedCornerShape(10.dp)) else Modifier)
        ) {
            val picture = program?.imageUrl ?: on.channel.logoUrl
            if (picture != null) {
                AsyncImage(
                    model = picture, contentDescription = null,
                    contentScale = if (program?.imageUrl != null) ContentScale.Crop else ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().padding(if (program?.imageUrl != null) 0.dp else 24.dp)
                )
            }
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE60B0D12)))))
            Text(
                if (tuning) "Opening…" else "● LIVE",
                color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopStart).padding(8.dp)
                    .clip(RoundedCornerShape(50)).background(Coral).padding(horizontal = 7.dp, vertical = 2.dp)
            )
            Column(Modifier.align(Alignment.BottomStart).padding(10.dp)) {
                Text(
                    program?.title ?: on.channel.name, color = Color.White, fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                progress?.let { p ->
                    Box(Modifier.padding(top = 6.dp).fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x47FFFFFF))) {
                        Box(Modifier.fillMaxWidth(p.coerceAtLeast(0.03f)).height(3.dp).background(Coral))
                    }
                }
            }
        }
        Text(
            listOfNotNull(on.channel.number?.toString(), on.channel.name).joinToString(" · "),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, modifier = Modifier.padding(top = 4.dp)
        )
    }
}
