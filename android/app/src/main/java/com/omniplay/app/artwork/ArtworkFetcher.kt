package com.omniplay.app.artwork

import android.content.Context
import android.net.Uri
import com.omniplay.app.model.FetchSources
import com.omniplay.app.model.MediaItem
import com.omniplay.app.model.MediaKind
import com.omniplay.app.model.MediaMetadata
import com.omniplay.app.model.MediaSourceType
import com.omniplay.app.model.NetworkShare
import com.omniplay.app.model.ScanLogEntry
import com.omniplay.app.model.ScanProgressEvent
import com.omniplay.app.network.SmbSidecar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder

private const val CONCURRENCY = 4

private val NOISE_MARKERS = Regex(
    "\\b(1080p|2160p|720p|480p|4k|uhd|hdr|bluray|blu-ray|bdrip|brrip|webrip|web-dl|webdl|hdtv|dvdrip|remux|repack|proper|x264|x265|h264|h265|hevc|aac|dts|ac3|5\\.1)\\b",
    RegexOption.IGNORE_CASE
)
private val YEAR_MARKER = Regex("\\b(19|20)\\d{2}\\b")

/** [episode] is "S01E01" when the file is a TV episode; [title] is then the show's name. */
data class GuessedTitle(val title: String, val year: String?, val episode: String? = null)

private val EPISODE_MARKER = Regex("""\b(?:S(\d{1,2})[\s._-]?E(\d{1,3})|(\d{1,2})x(\d{2,3}))\b""", RegexOption.IGNORE_CASE)

/** A plausible release year: 1900 up to next year ("Blade Runner 2099" is a title, not a year). */
private fun plausibleYear(text: String): MatchResult? {
    val max = java.time.Year.now().value + 1
    return YEAR_MARKER.findAll(text).lastOrNull { it.value.toInt() in 1900..max }
}

/**
 * Guesses a clean search title from a scene-style filename — a Kotlin port of the desktop
 * app's guessTitle, e.g. "The.Movie.Name.2019.1080p.BluRay.x264-GROUP.mkv" -> "The Movie Name" / "2019".
 */
fun guessTitle(filename: String): GuessedTitle {
    val withoutExt = filename.substringBeforeLast('.', filename)
    var cleaned = withoutExt.replace(Regex("[._]+"), " ").replace(Regex("\\s+"), " ").trim()

    // A TV episode: search for the show (the part before S01E01), not a movie.
    EPISODE_MARKER.find(cleaned)?.let { m ->
        var show = cleaned.substring(0, m.range.first).replace(Regex("[\\s\\-(\\[]+$"), "").trim()
        val season = (m.groupValues[1].ifEmpty { m.groupValues[3] }).toInt()
        val ep = (m.groupValues[2].ifEmpty { m.groupValues[4] }).toInt()
        var year: String? = null
        plausibleYear(show)?.takeIf { it.range.last == show.length - 1 && it.range.first > 0 }?.let {
            year = it.value
            show = show.substring(0, it.range.first).replace(Regex("[\\s(\\[]+$"), "").trim()
        }
        if (show.isNotBlank()) return GuessedTitle(show, year, "S%02dE%02d".format(season, ep))
    }

    val noiseMatch = NOISE_MARKERS.find(cleaned)
    if (noiseMatch != null) cleaned = cleaned.substring(0, noiseMatch.range.first).trim()

    val yearMatch = plausibleYear(cleaned)
    var year: String? = null
    if (yearMatch != null) {
        year = yearMatch.value
        cleaned = cleaned.substring(0, yearMatch.range.first).trim()
    }

    // Unlike JS, Kotlin/Java regex treats an unescaped '[' inside a character class as starting a
    // nested class, so the '[' here must be escaped to be matched literally alongside -, (, {.
    cleaned = cleaned.replace(Regex("[-(\\[{].*$"), "").trim()
    return GuessedTitle(cleaned.ifBlank { withoutExt }, year)
}

@Serializable
private data class ITunesResult(
    val artworkUrl100: String? = null,
    val trackName: String? = null,
    val collectionName: String? = null,
    val releaseDate: String? = null
)

@Serializable
private data class ITunesResponse(val results: List<ITunesResult> = emptyList())

private fun upsizeArtwork(url: String): String = url.replace(Regex("\\d+x\\d+bb(\\.\\w+)$"), "600x600bb$1")

private const val TMDB_IMAGE_BASE = "https://image.tmdb.org/t/p/w500"

@Serializable
private data class TmdbMovieResult(val poster_path: String? = null, val release_date: String? = null)

@Serializable
private data class TmdbTvResult(val id: Long? = null, val poster_path: String? = null, val first_air_date: String? = null)

@Serializable
private data class TmdbMovieSearchResponse(val results: List<TmdbMovieResult> = emptyList())

@Serializable
private data class TmdbTvSearchResponse(val results: List<TmdbTvResult> = emptyList())

@Serializable
private data class TmdbEpisodeResult(val name: String? = null)

/** TMDb's stand-in when an episode has no name in that language: "Episode 3", "Épisode 3"... */
private val GENERIC_EPISODE_NAME = Regex("""^\p{L}+\.?\s*\d+$""")

/** [tvId]: the show's TMDb id, for a TV lookup. */
data class TmdbMetadata(val artworkUrl: String? = null, val year: String? = null, val tvId: Long? = null)

// MusicBrainz's usage etiquette asks for an app name + contact/homepage in the User-Agent, not a
// browser-impersonating one — unlike TMDb or iTunes, it has no API key to identify the caller by.
private const val MUSICBRAINZ_USER_AGENT = "OmniPlay/1.0 (+https://github.com/antoinedt/OmniPlay)"

@Serializable
private data class MusicBrainzRelease(val id: String)

@Serializable
private data class MusicBrainzSearchResponse(val releases: List<MusicBrainzRelease> = emptyList())

data class AlbumArtMetadata(val artworkUrl: String? = null)

/** One result of a search, offered in Fetch's results (Edit info). */
data class FetchCandidate(val source: String, val title: String?, val year: String?, val artworkUrl: String?)

/** One search and what it found ([error] when the search itself failed). */
data class SearchGroup(val source: String, val query: String, val results: List<FetchCandidate>, val error: String? = null)

private const val PER_SEARCH = 6

@Serializable
private data class TmdbNamedMovie(val title: String? = null, val poster_path: String? = null, val release_date: String? = null)

@Serializable
private data class TmdbNamedMovieResponse(val results: List<TmdbNamedMovie> = emptyList())

@Serializable
private data class TmdbNamedTv(val name: String? = null, val poster_path: String? = null, val first_air_date: String? = null)

@Serializable
private data class TmdbNamedTvResponse(val results: List<TmdbNamedTv> = emptyList())

@Serializable
private data class MusicBrainzNamedRelease(val id: String, val title: String? = null, val date: String? = null)

@Serializable
private data class MusicBrainzNamedResponse(val releases: List<MusicBrainzNamedRelease> = emptyList())

/**
 * Looks up title/year/artwork via the iTunes Search API (keyless, no scraping), falling back to
 * a frame pulled from the video itself — via VideoThumbnailExtractor, local items only — when
 * iTunes has nothing, which covers most of a home library (camera footage, home videos) that no
 * commercial catalog would ever know about.
 *
 * Persists results two ways: every item's fetched metadata is merged into ItemCacheRepository by
 * the caller (so it survives app restarts and rescans on this device), and for network items this
 * also checks for / writes a ".metadata.json" sidecar on the share itself via SmbSidecar, so any
 * other device browsing the same share sees it too, without re-fetching.
 */
class ArtworkFetcher(
    private val appContext: Context,
    private val httpClient: OkHttpClient = OkHttpClient()
) {
    private val json = Json { ignoreUnknownKeys = true }

    // Real failures (network error, bad HTTP status, unparseable body) are thrown rather than
    // swallowed here, so the caller can tell "looked and found nothing" (a null return — a
    // legitimate, logged "not-found") apart from "the lookup itself broke" (a logged "error" with
    // the real reason) — this is the "why" behind the fetch-progress dialog's per-item log.
    private suspend fun lookupItunes(term: String, entity: String): ITunesResult? = withContext(Dispatchers.IO) {
        val url = "https://itunes.apple.com/search?term=${URLEncoder.encode(term, "UTF-8")}&entity=$entity&limit=1"
        val request = Request.Builder().url(url).build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body?.string() ?: throw IOException("Empty response body")
            json.decodeFromString<ITunesResponse>(body).results.firstOrNull()
        }
    }

    /**
     * Falls back to TMDb (The Movie Database) — a free, official, keyless-to-browse-but-key-to-
     * query API for movie/TV posters and release years, for whatever iTunes' commercial catalog
     * has nothing for (less common movies, most TV, home videos iTunes will never know). Requires
     * a free API key from themoviedb.org/settings/api, set in Settings; returns an empty result
     * (not an error) when no key is configured, so this fallback is simply skipped rather than
     * failing every item. Searches movies first, then TV (a scene-style filename doesn't say
     * which it is).
     */
    /**
     * A TV episode: look up its show (iTunes TV seasons, then TMDb TV) and title it "Show S01E01",
     * so episodes stay told apart while sharing the show's poster.
     */
    private suspend fun fetchEpisodeMetadata(
        item: MediaItem,
        show: String,
        year: String?,
        season: Int,
        episode: Int,
        tmdbApiKey: String,
        log: MutableList<ScanLogEntry>,
        sources: FetchSources = FetchSources(),
        share: NetworkShare? = null
    ): MediaMetadata {
        val code = "S%02dE%02d".format(season, episode)
        // Most precise first: "Show S01E02", then "Show Season 1", then just "Show".
        val queries = listOf("$show $code", "$show Season $season", show)
        var artworkUrl: String? = null
        var foundYear: String? = year
        // The show on TMDb (for the episode's name), when a TMDb search below finds it.
        var tvId: Long? = null
        // Each source in the order set in Settings, while artwork is still missing.
        for (source in sources.ordered()) {
            if (artworkUrl != null) break
            when (source) {
                "itunes" -> for ((i, q) in queries.withIndex()) {
                    if (artworkUrl != null) break
                    try {
                        val r = lookupItunes(q, if (i == 0) "tvEpisode" else "tvSeason")
                        log += ScanLogEntry("iTunes", if (r != null) "found" else "not-found", "\"$q\"")
                        artworkUrl = r?.artworkUrl100?.let(::upsizeArtwork)
                        if (foundYear == null) foundYear = r?.releaseDate?.take(4)
                    } catch (e: Exception) {
                        log += ScanLogEntry("iTunes", "error", e.message)
                    }
                }
                "tmdb" -> if (tmdbApiKey.isNotBlank()) {
                    for (q in queries) {
                        if (artworkUrl != null) break
                        try {
                            val tv = fetchTvFromTmdb(tmdbApiKey, q, year)
                            log += ScanLogEntry("TMDb", if (tv.artworkUrl != null) "found" else "not-found", "\"$q\"")
                            artworkUrl = tv.artworkUrl
                            if (tvId == null && tv.artworkUrl != null) tvId = tv.tvId
                            if (foundYear == null) foundYear = tv.year
                        } catch (e: Exception) {
                            log += ScanLogEntry("TMDb", "error", e.message)
                        }
                    }
                } else {
                    log += ScanLogEntry("TMDb", "not-found", "no API key configured in Settings")
                }
                "frame" -> artworkUrl = grabFrame(item, share, log, sources.frameAt)
            }
        }
        // The episode's own name, from TMDb (looked up even when another source gave the artwork).
        var episodeTitle: String? = null
        if (tmdbApiKey.isNotBlank() && sources.tmdb) {
            try {
                val id = tvId ?: fetchTvFromTmdb(tmdbApiKey, show, year).tvId
                episodeTitle = id?.let { fetchTmdbEpisodeName(tmdbApiKey, it, season, episode) }
                log += ScanLogEntry("TMDb", if (episodeTitle != null) "found" else "not-found", "episode name $code")
            } catch (e: Exception) {
                log += ScanLogEntry("TMDb", "error", "episode name: ${e.message}")
            }
        }
        return MediaMetadata(title = "$show $code", year = foundYear, artworkUrl = artworkUrl, infoFetched = true, episodeTitle = episodeTitle)
    }

    // ---- Fetch from Edit info: every search's results, for the user to pick from ----

    private fun <T> getJson(url: String, userAgent: String? = null, parse: (String) -> T): T {
        val req = Request.Builder().url(url).apply { if (userAgent != null) header("User-Agent", userAgent) }.build()
        return httpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            parse(response.body?.string() ?: throw IOException("Empty response body"))
        }
    }

    private suspend fun itunesCandidates(term: String, entity: String): List<FetchCandidate> = withContext(Dispatchers.IO) {
        val url = "https://itunes.apple.com/search?term=${URLEncoder.encode(term, "UTF-8")}&entity=$entity&limit=$PER_SEARCH"
        getJson(url) { json.decodeFromString<ITunesResponse>(it).results }.map { r ->
            FetchCandidate(
                "iTunes", (r.trackName ?: r.collectionName)?.ifBlank { null }, r.releaseDate?.take(4),
                r.artworkUrl100?.let(::upsizeArtwork)
            )
        }
    }

    private suspend fun tmdbCandidates(apiKey: String, kind: String, query: String, year: String?): List<FetchCandidate> = withContext(Dispatchers.IO) {
        val yearParam = year?.takeIf { it.isNotBlank() }?.let { (if (kind == "tv") "&first_air_date_year=" else "&year=") + URLEncoder.encode(it, "UTF-8") } ?: ""
        val url = "https://api.themoviedb.org/3/search/$kind?api_key=${URLEncoder.encode(apiKey, "UTF-8")}&query=${URLEncoder.encode(query, "UTF-8")}$yearParam"
        if (kind == "tv") {
            getJson(url) { json.decodeFromString<TmdbNamedTvResponse>(it).results }.take(PER_SEARCH).map { r ->
                FetchCandidate("TMDb", r.name, r.first_air_date?.take(4), r.poster_path?.let { "$TMDB_IMAGE_BASE$it" })
            }
        } else {
            getJson(url) { json.decodeFromString<TmdbNamedMovieResponse>(it).results }.take(PER_SEARCH).map { r ->
                FetchCandidate("TMDb", r.title, r.release_date?.take(4), r.poster_path?.let { "$TMDB_IMAGE_BASE$it" })
            }
        }
    }

    private suspend fun musicBrainzCandidates(query: String): List<FetchCandidate> = withContext(Dispatchers.IO) {
        val url = "https://musicbrainz.org/ws/2/release/?query=${URLEncoder.encode(query, "UTF-8")}&fmt=json&limit=$PER_SEARCH"
        getJson(url, MUSICBRAINZ_USER_AGENT) { json.decodeFromString<MusicBrainzNamedResponse>(it).releases }.map { r ->
            // The Cover Art Archive's front cover (a release without one just shows no image).
            FetchCandidate("MusicBrainz", r.title, r.date?.take(4), "https://coverartarchive.org/release/${r.id}/front-500")
        }
    }

    /**
     * Fetch from Edit info: runs every search the automatic Fetch would try (each source switched
     * on, in order; for an episode "Show S01E02", "Show Season 1" and "Show"), and returns all of
     * their results, so the user picks the right one instead of the first hit being taken.
     */
    suspend fun searchCandidates(
        item: MediaItem,
        title: String,
        year: String,
        season: Int?,
        episode: Int?,
        tmdbApiKey: String,
        share: NetworkShare?,
        sources: FetchSources
    ): List<SearchGroup> {
        val guessed = guessTitle(item.name)
        val manualEp = if (season != null && episode != null) season to episode else null
        val fileEp = if (manualEp == null && item.kind == MediaKind.VIDEO) com.omniplay.app.ui.components.episodeInfoOf(item.name) else null
        val show = title.trim().ifEmpty { fileEp?.show ?: guessed.title }
        val ep = manualEp ?: fileEp?.let { it.season to it.episode }
        val searchYear = year.trim().ifEmpty { guessed.year.orEmpty() }
        val groups = mutableListOf<SearchGroup>()
        suspend fun run(source: String, query: String, block: suspend () -> List<FetchCandidate>) {
            groups += try {
                SearchGroup(source, query, block())
            } catch (e: Exception) {
                SearchGroup(source, query, emptyList(), e.message ?: "failed")
            }
        }
        val queries = if (ep != null) {
            val code = "S%02dE%02d".format(ep.first, ep.second)
            listOf("$show $code", "$show Season ${ep.first}", show)
        } else listOf(if (searchYear.isNotEmpty() && item.kind == MediaKind.VIDEO) "$show $searchYear" else show)
        for (source in sources.ordered()) {
            when (source) {
                "itunes" -> if (item.kind == MediaKind.VIDEO || item.kind == MediaKind.AUDIO) {
                    queries.forEachIndexed { i, q ->
                        val entity = when {
                            item.kind == MediaKind.AUDIO -> "song"
                            ep == null -> "movie"
                            i == 0 -> "tvEpisode"
                            else -> "tvSeason"
                        }
                        run("iTunes", q) { itunesCandidates(q, entity) }
                    }
                }
                "tmdb" -> if (item.kind == MediaKind.VIDEO) {
                    if (tmdbApiKey.isBlank()) groups += SearchGroup("TMDb", show, emptyList(), "no API key in Settings")
                    else if (ep != null) queries.forEach { q -> run("TMDb", q) { tmdbCandidates(tmdbApiKey, "tv", q, null) } }
                    else {
                        run("TMDb", "$show (movie)") { tmdbCandidates(tmdbApiKey, "movie", show, searchYear) }
                        run("TMDb", "$show (TV)") { tmdbCandidates(tmdbApiKey, "tv", show, null) }
                    }
                }
                "musicbrainz" -> if (item.kind == MediaKind.AUDIO) run("MusicBrainz", show) { musicBrainzCandidates(show) }
                "frame" -> if (item.kind == MediaKind.VIDEO) {
                    run("Frame", "at ${sources.frameAt.let { if (it % 1.0 == 0.0) it.toLong().toString() else it.toString() }} s") {
                        listOfNotNull(grabFrame(item, share, mutableListOf(), sources.frameAt)?.let { FetchCandidate("Frame", null, null, it) })
                    }
                }
            }
        }
        return groups
    }

    /** A frame from the video itself (local, or read over the share); null if none. */
    private suspend fun grabFrame(item: MediaItem, share: NetworkShare?, log: MutableList<ScanLogEntry>, atSeconds: Double): String? {
        if (item.kind != MediaKind.VIDEO) return null
        return try {
            val thumb = if (item.sourceType == MediaSourceType.LOCAL) {
                VideoThumbnailExtractor.extract(appContext, Uri.parse(item.path), atSeconds)
            } else if (share != null) {
                VideoThumbnailExtractor.extractFromShare(share, item.path.removePrefix("smb://${share.id}/"), atSeconds)
            } else {
                log += ScanLogEntry("Video frame", "not-found", "share not configured")
                return null
            }
            log += ScanLogEntry("Video frame", if (thumb != null) "found" else "not-found")
            thumb
        } catch (e: Exception) {
            log += ScanLogEntry("Video frame", "error", e.message)
            null
        }
    }

    private suspend fun fetchTvFromTmdb(apiKey: String, query: String, year: String?): TmdbMetadata = withContext(Dispatchers.IO) {
        val yearParam = year?.let { "&first_air_date_year=${URLEncoder.encode(it, "UTF-8")}" } ?: ""
        val url = "https://api.themoviedb.org/3/search/tv?api_key=${URLEncoder.encode(apiKey, "UTF-8")}" +
            "&query=${URLEncoder.encode(query, "UTF-8")}$yearParam"
        val tv = httpClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body?.string() ?: throw IOException("Empty response body")
            json.decodeFromString<TmdbTvSearchResponse>(body).results.firstOrNull()
        }
        TmdbMetadata(artworkUrl = tv?.poster_path?.let { "$TMDB_IMAGE_BASE$it" }, year = tv?.first_air_date?.take(4), tvId = tv?.id)
    }

    /**
     * An episode's own name on TMDb, in the device's language, else in English; null when TMDb
     * only has a stand-in like "Episode 3" (or doesn't know the episode).
     */
    private suspend fun fetchTmdbEpisodeName(apiKey: String, tvId: Long, season: Int, episode: Int): String? = withContext(Dispatchers.IO) {
        fun nameIn(language: String?): String? {
            val lang = language?.let { "&language=${URLEncoder.encode(it, "UTF-8")}" } ?: ""
            val url = "https://api.themoviedb.org/3/tv/$tvId/season/$season/episode/$episode" +
                "?api_key=${URLEncoder.encode(apiKey, "UTF-8")}$lang"
            return httpClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (response.code == 404) return null
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val body = response.body?.string() ?: throw IOException("Empty response body")
                json.decodeFromString<TmdbEpisodeResult>(body).name?.trim()?.takeIf { it.isNotEmpty() && !GENERIC_EPISODE_NAME.matches(it) }
            }
        }
        val locale = java.util.Locale.getDefault()
        val local = locale.toLanguageTag()
        nameIn(local) ?: if (locale.language == "en") null else nameIn("en-US")
    }

    private suspend fun fetchArtworkFromTmdb(apiKey: String, query: String, year: String?): TmdbMetadata {
        if (apiKey.isBlank()) return TmdbMetadata()
        val yearParam = year?.let { "&year=${URLEncoder.encode(it, "UTF-8")}" } ?: ""
        val movie = withContext(Dispatchers.IO) {
            val url = "https://api.themoviedb.org/3/search/movie?api_key=${URLEncoder.encode(apiKey, "UTF-8")}" +
                "&query=${URLEncoder.encode(query, "UTF-8")}$yearParam"
            httpClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val body = response.body?.string() ?: throw IOException("Empty response body")
                json.decodeFromString<TmdbMovieSearchResponse>(body).results.firstOrNull()
            }
        }
        if (movie != null) {
            return TmdbMetadata(
                artworkUrl = movie.poster_path?.let { "$TMDB_IMAGE_BASE$it" },
                year = movie.release_date?.take(4)
            )
        }

        val tvYearParam = year?.let { "&first_air_date_year=${URLEncoder.encode(it, "UTF-8")}" } ?: ""
        val tv = withContext(Dispatchers.IO) {
            val url = "https://api.themoviedb.org/3/search/tv?api_key=${URLEncoder.encode(apiKey, "UTF-8")}" +
                "&query=${URLEncoder.encode(query, "UTF-8")}$tvYearParam"
            httpClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val body = response.body?.string() ?: throw IOException("Empty response body")
                json.decodeFromString<TmdbTvSearchResponse>(body).results.firstOrNull()
            }
        }
        return if (tv != null) {
            TmdbMetadata(artworkUrl = tv.poster_path?.let { "$TMDB_IMAGE_BASE$it" }, year = tv.first_air_date?.take(4))
        } else {
            TmdbMetadata()
        }
    }

    /**
     * Falls back to MusicBrainz (release search) + the Cover Art Archive (front-cover image) for
     * audio items iTunes has nothing for — both free, official, keyless APIs, no API key or
     * scraping involved. Confirms the Cover Art Archive actually has an image for the matched
     * release before handing back its URL, since plenty of MusicBrainz releases have no cover art
     * uploaded.
     */
    private suspend fun fetchAlbumArtFromMusicBrainz(query: String): AlbumArtMetadata = withContext(Dispatchers.IO) {
        val searchUrl = "https://musicbrainz.org/ws/2/release/?query=${URLEncoder.encode(query, "UTF-8")}&fmt=json&limit=1"
        val searchRequest = Request.Builder().url(searchUrl).header("User-Agent", MUSICBRAINZ_USER_AGENT).build()
        val release = httpClient.newCall(searchRequest).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body?.string() ?: throw IOException("Empty response body")
            json.decodeFromString<MusicBrainzSearchResponse>(body).releases.firstOrNull()
        } ?: return@withContext AlbumArtMetadata()

        val artUrl = "https://coverartarchive.org/release/${release.id}/front"
        val artRequest = Request.Builder().url(artUrl).head().header("User-Agent", MUSICBRAINZ_USER_AGENT).build()
        httpClient.newCall(artRequest).execute().use { response ->
            if (!response.isSuccessful) AlbumArtMetadata() else AlbumArtMetadata(artworkUrl = artUrl)
        }
    }

    private suspend fun fetchMetadata(
        item: MediaItem,
        tmdbApiKey: String,
        log: MutableList<ScanLogEntry>,
        share: NetworkShare? = null,
        sources: FetchSources = FetchSources()
    ): MediaMetadata {
        val (guessedTitle, guessedYear, _) = guessTitle(item.name)
        // An episode (season/episode set in edit info, or in the file name): looked up as a show.
        val ep = if (item.kind == MediaKind.VIDEO) com.omniplay.app.ui.components.episodeInfo(item) else null
        if (ep != null) {
            val manual = item.season != null && item.episode != null
            val found = fetchEpisodeMetadata(item, ep.show, guessedYear, ep.season, ep.episode, tmdbApiKey, log, sources, share)
            // Set in edit info: the title stays the show's name (shown as "Show · S01E02").
            return if (manual) found.copy(title = item.title?.trim()?.ifEmpty { null } ?: ep.show, season = item.season, episode = item.episode) else found
        }
        // A title/year the item already has — from a previous fetch or a manual edit — is a
        // better search term than re-guessing from the filename every time, and must survive a
        // re-fetch unchanged.
        val existingTitle = item.title?.trim()?.ifBlank { null }
        val existingYear = item.year?.trim()?.ifBlank { null }
        val searchTitle = existingTitle ?: guessedTitle
        val searchYear = existingYear ?: guessedYear
        val term = if (searchYear != null) "$searchTitle $searchYear" else searchTitle

        var artworkUrl: String? = null
        var title: String? = existingTitle
        var year: String? = existingYear

        // Each source in the order set in Settings (and switched on there / in Fetch's popup),
        // while something is still missing: iTunes (video and music), TMDb (video, needs a free
        // API key), MusicBrainz + the Cover Art Archive (music), a frame from the video itself.
        for (source in sources.ordered()) {
            if (artworkUrl != null && year != null) break
            when (source) {
                "itunes" -> try {
                    val result = when (item.kind) {
                        MediaKind.VIDEO -> lookupItunes(term, "movie")
                        MediaKind.AUDIO -> lookupItunes(searchTitle, "song")
                        else -> null
                    }
                    log += ScanLogEntry("iTunes", if (result != null) "found" else "not-found")
                    if (result != null) {
                        if (artworkUrl == null) artworkUrl = result.artworkUrl100?.let(::upsizeArtwork)
                        if (title == null) title = (result.trackName ?: result.collectionName)?.ifBlank { null }
                        if (year == null) year = result.releaseDate?.take(4)
                    }
                } catch (e: Exception) {
                    log += ScanLogEntry("iTunes", "error", e.message)
                }
                "tmdb" -> if (item.kind == MediaKind.VIDEO) {
                    if (tmdbApiKey.isNotBlank()) {
                        try {
                            val tmdb = fetchArtworkFromTmdb(tmdbApiKey, title ?: guessedTitle, year ?: guessedYear)
                            log += ScanLogEntry("TMDb", if (tmdb.artworkUrl != null || tmdb.year != null) "found" else "not-found")
                            if (artworkUrl == null) artworkUrl = tmdb.artworkUrl
                            if (year == null) year = tmdb.year
                        } catch (e: Exception) {
                            log += ScanLogEntry("TMDb", "error", e.message)
                        }
                    } else {
                        log += ScanLogEntry("TMDb", "not-found", "no API key configured in Settings")
                    }
                }
                "musicbrainz" -> if (item.kind == MediaKind.AUDIO && artworkUrl == null) {
                    try {
                        val albumArt = fetchAlbumArtFromMusicBrainz(title ?: guessedTitle)
                        log += ScanLogEntry("Album art", if (albumArt.artworkUrl != null) "found" else "not-found")
                        artworkUrl = albumArt.artworkUrl
                    } catch (e: Exception) {
                        log += ScanLogEntry("Album art", "error", e.message)
                    }
                }
                "frame" -> if (artworkUrl == null) artworkUrl = grabFrame(item, share, log, sources.frameAt)
            }
        }

        return MediaMetadata(
            title = title ?: guessedTitle.ifBlank { null },
            year = year ?: guessedYear,
            artworkUrl = artworkUrl,
            infoFetched = true
        )
    }

    /**
     * Fetches title/year/artwork for every video/audio item not yet checked (win or lose — see
     * MediaItem.infoFetched) in `items` — the caller decides the scope, e.g. just the folder the
     * user is currently browsing. Network items check for an existing sidecar on the share before
     * fetching; every attempt, success or total failure, is written back as one (marked
     * infoFetched) so it's there next time and a failed item isn't silently retried forever. Pass
     * `force: true` to re-fetch every item in `items` regardless of infoFetched or any cached
     * sidecar, overriding whatever was found before — the user's manual override for a stuck "no
     * match" result. `isCancelled`, if given, is checked before starting each new item — once it
     * returns true (the user's Cancel button), no further items are started, but whatever was
     * already found for earlier ones is kept, not thrown away (bounded by CONCURRENCY, so at most
     * that many items already in flight finish naturally). `onProgress`, if given, is called with
     * a live event per item (started, then done/cached/error) — this is what drives the progress
     * dialog's log, including the per-step reason an item came up with nothing. Returns id ->
     * metadata for everything attempted.
     */
    suspend fun fetchForLibrary(
        items: List<MediaItem>,
        networkShares: List<NetworkShare>,
        force: Boolean = false,
        tmdbApiKey: String = "",
        isCancelled: () -> Boolean = { false },
        onProgress: ((ScanProgressEvent) -> Unit)? = null,
        /** Each item's result as soon as it's known (so a cancelled run keeps what it found). */
        onResult: ((String, MediaMetadata) -> Unit)? = null,
        sources: FetchSources = FetchSources()
    ): Map<String, MediaMetadata> =
        coroutineScope {
            val candidates = items.filter {
                (force || !it.infoFetched) && (it.kind == MediaKind.VIDEO || it.kind == MediaKind.AUDIO)
            }
            val semaphore = Semaphore(CONCURRENCY)
            candidates
                .map { item ->
                    async {
                        semaphore.withPermit {
                            if (isCancelled()) return@withPermit null
                            onProgress?.invoke(ScanProgressEvent(item.id, item.name, "started"))
                            runCatching { item.id to resolve(item, networkShares, force, tmdbApiKey, onProgress, sources) }
                                .onSuccess { (id, metadata) -> onResult?.invoke(id, metadata) }
                                .onFailure {
                                    if (it is kotlinx.coroutines.CancellationException) throw it
                                    onProgress?.invoke(ScanProgressEvent(item.id, item.name, "error", error = it.message))
                                }
                                .getOrNull()
                        }
                    }
                }
                .mapNotNull { it.await() }
                .toMap()
        }

    private suspend fun resolve(
        item: MediaItem,
        networkShares: List<NetworkShare>,
        force: Boolean,
        tmdbApiKey: String,
        onProgress: ((ScanProgressEvent) -> Unit)?,
        sources: FetchSources = FetchSources()
    ): MediaMetadata {
        val share = if (item.sourceType == MediaSourceType.NETWORK) {
            item.shareId?.let { shareId -> networkShares.find { it.id == shareId } }
        } else {
            null
        }
        val relPath = share?.let { item.path.removePrefix("smb://${it.id}/") }

        // A sidecar already marked infoFetched is a fully-resolved result from a previous attempt
        // (on this device or another) — use it as-is, success or not, unless the caller asked to
        // force a fresh fetch anyway. One with only tags (e.g. the user tagged this item before
        // ever running a fetch on it) isn't resolved: fall through to a real fetch below, carrying
        // the existing tags forward so they aren't lost.
        val cached = if (share != null && relPath != null) SmbSidecar.read(share, relPath) else null
        if (!force && cached?.infoFetched == true) {
            onProgress?.invoke(ScanProgressEvent(item.id, item.name, "cached"))
            return cached
        }

        val log = mutableListOf<ScanLogEntry>()
        // A title typed by hand stays, episodes included (the lookup only adds artwork and the rest).
        val fetched = fetchMetadata(item, tmdbApiKey, log, share, sources).let {
            if (item.titleEdited && !item.title.isNullOrBlank()) it.copy(title = item.title.trim(), titleEdited = true) else it
        }
        val metadata = if (!cached?.tags.isNullOrEmpty()) fetched.copy(tags = cached!!.tags) else fetched
        if (share != null && relPath != null) {
            runCatching { SmbSidecar.write(share, relPath, metadata) }
        }
        onProgress?.invoke(ScanProgressEvent(item.id, item.name, "done", log = log))
        return metadata
    }
}
