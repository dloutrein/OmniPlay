package com.omniplay.app.artwork

import android.content.Context
import com.omniplay.app.log.AppLog
import com.omniplay.app.model.MediaItem
import com.omniplay.app.model.NetworkShare
import com.omniplay.app.model.SharedShow
import com.omniplay.app.network.SmbSidecar
import com.omniplay.app.ui.components.EpisodeInfo
import com.omniplay.app.ui.components.searchKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** What TMDb says about one episode. */
@Serializable
data class EpisodeDetails(
    val season: Int,
    val episode: Int,
    val name: String? = null,
    val overview: String? = null,
    val stillUrl: String? = null
)

/** What TMDb says about a show, and about the episodes of the [seasons] asked for so far. */
@Serializable
data class ShowInfo(
    val tmdbId: Long,
    val language: String,
    val fetchedAt: Long,
    val year: String? = null,
    val genres: List<String> = emptyList(),
    val overview: String? = null,
    val backdropUrl: String? = null,
    /** Seasons asked of TMDb by this device. */
    val seasons: Set<Int> = emptySet(),
    val episodes: List<EpisodeDetails> = emptyList(),
    /** When the files next to the videos were last all read (see [ShowInfoStore.readShared]). */
    val sharedReadAt: Long = 0
) {
    fun shared() = SharedShow(tmdbId, year, genres, overview, backdropUrl)
}

@Serializable
private data class TvSearchHit(val id: Long, val name: String? = null, val original_name: String? = null)

@Serializable
private data class TvSearchHits(val results: List<TvSearchHit> = emptyList())

@Serializable
private data class TvGenre(val name: String? = null)

@Serializable
private data class TvDetails(
    val overview: String? = null,
    val genres: List<TvGenre> = emptyList(),
    val first_air_date: String? = null,
    val backdrop_path: String? = null
)

@Serializable
private data class TvSeasonEpisode(
    val episode_number: Int,
    val name: String? = null,
    val overview: String? = null,
    val still_path: String? = null
)

@Serializable
private data class TvSeason(val episodes: List<TvSeasonEpisode> = emptyList())

private const val API = "https://api.themoviedb.org/3"
private const val IMAGES = "https://image.tmdb.org/t/p"
/** Files read at the same time from a share. */
private const val SHARED_READS = 4
private const val DAY = 24 * 60 * 60_000L
private const val MAX_AGE = 30 * DAY

/** TMDb's stand-in when an episode has no name in that language: "Episode 3", "Épisode 3"... */
private val GENERIC_EPISODE_NAME = Regex("""^\p{L}+\.?\s*\d+$""")
private val TRAILING_YEAR = Regex("""^(.*\S)[\s(\[]+((?:19|20)\d{2})[)\]]?$""")

/**
 * Descriptions, genres and pictures of TV shows and their episodes, from TMDb, in the device's
 * language (English for whatever isn't translated). Kept on this device, one file per show, so a
 * show opens at once and offline. A season is a single request, however many episodes it has.
 */
class ShowInfoStore(context: Context, private val httpClient: OkHttpClient = OkHttpClient()) {
    private val json = Json { ignoreUnknownKeys = true }
    private val dir = File(context.filesDir, "shows")
    private val locks = ConcurrentHashMap<String, Mutex>()

    private val _shows = MutableStateFlow<Map<String, ShowInfo>>(emptyMap())
    /** Every show read so far, by [searchKey] of its name. */
    val shows: StateFlow<Map<String, ShowInfo>> = _shows.asStateFlow()

    /**
     * Takes what another device's Fetch (the PC's, say) saved next to the videos on a share, so a
     * TV without a TMDb key shows it too. [files] are the show's episodes. Only the episodes still
     * without a description are read, and once a day all of them (one may have been corrected).
     */
    suspend fun readShared(show: String, files: List<Pair<MediaItem, EpisodeInfo>>, shares: List<NetworkShare>) = withContext(Dispatchers.IO) {
        val key = searchKey(show)
        locks.getOrPut(key) { Mutex() }.withLock {
            val saved = _shows.value[key] ?: read(key)?.also { publish(key, it) }
            val now = System.currentTimeMillis()
            val all = now - (saved?.sharedReadAt ?: 0L) !in 0..DAY
            val described = saved.described()
            val permits = Semaphore(SHARED_READS)
            val found = coroutineScope {
                files.filter { (_, ep) -> all || (ep.season to ep.episode) !in described }.map { (item, ep) ->
                    async {
                        val share = shares.firstOrNull { it.id == item.shareId } ?: return@async null
                        val meta = permits.withPermit { SmbSidecar.read(share, item.path.removePrefix("smb://${share.id}/")) }
                        meta?.show?.let { it to EpisodeDetails(ep.season, ep.episode, meta.episodeTitle, meta.overview, meta.stillUrl) }
                    }
                }.awaitAll().filterNotNull()
            }
            // The files can disagree after a correction or an older fetch: the show most of them name.
            val about = found.groupingBy { it.first.tmdbId }.eachCount().maxByOrNull { it.value }
                ?.let { (id, _) -> found.first { it.first.tmdbId == id }.first }
            if (about == null) {
                if (saved != null && all) save(key, saved.copy(sharedReadAt = now))
                return@withLock
            }
            // Another show than the one saved here: start over.
            val base = saved?.takeIf { it.tmdbId == about.tmdbId } ?: ShowInfo(about.tmdbId, languages().first(), now)
            save(
                key,
                base.copy(
                    year = about.year ?: base.year,
                    genres = about.genres.ifEmpty { base.genres },
                    overview = about.overview ?: base.overview,
                    backdropUrl = about.backdropUrl ?: base.backdropUrl,
                    episodes = merge(base.episodes, found.filter { it.first.tmdbId == about.tmdbId }.map { it.second }),
                    sharedReadAt = if (all) now else base.sharedReadAt
                )
            )
        }
    }

    private fun ShowInfo?.described(): Set<Pair<Int, Int>> =
        this?.episodes.orEmpty().filter { it.overview != null }.mapTo(HashSet()) { it.season to it.episode }

    /** [newer] over [older], keeping what [newer] doesn't say. */
    private fun merge(older: List<EpisodeDetails>, newer: List<EpisodeDetails>): List<EpisodeDetails> {
        val merged = older.associateByTo(LinkedHashMap()) { it.season to it.episode }
        for (e in newer) {
            val had = merged[e.season to e.episode]
            merged[e.season to e.episode] = e.copy(
                name = e.name ?: had?.name, overview = e.overview ?: had?.overview, stillUrl = e.stillUrl ?: had?.stillUrl
            )
        }
        return merged.values.toList()
    }

    /**
     * The show called [show], with at least the [episodes] (season to number) looked up. Asks TMDb
     * only for what isn't saved yet, or is older than [maxAge]; null when TMDb doesn't know the
     * show. Throws when TMDb can't be reached and nothing is saved.
     */
    suspend fun get(
        show: String,
        year: String?,
        episodes: Set<Pair<Int, Int>>,
        apiKey: String,
        maxAge: Long = MAX_AGE
    ): ShowInfo? = withContext(Dispatchers.IO) {
        val key = searchKey(show)
        locks.getOrPut(key) { Mutex() }.withLock {
            val saved = _shows.value[key] ?: read(key)?.also { publish(key, it) }
            if (apiKey.isBlank()) return@withLock saved
            try {
                val fetched = refresh(saved, show, year, episodes, apiKey, maxAge)
                if (fetched != null && fetched != saved) save(key, fetched)
                fetched ?: saved
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.log("artwork", "show info for $show failed: ${e.message}")
                saved ?: throw e
            }
        }
    }

    private fun refresh(saved: ShowInfo?, show: String, year: String?, episodes: Set<Pair<Int, Int>>, apiKey: String, maxAge: Long): ShowInfo? {
        val languages = languages()
        val now = System.currentTimeMillis()
        val age = now - (saved?.fetchedAt ?: 0L)
        val described = saved.described()
        // A recent episode often gets its description later: look again after a day.
        val incomplete = age > DAY && episodes.any { it !in described }
        val base = saved?.takeIf { it.language == languages.first() && age in 0..maxAge && !incomplete }
            ?: fetchShow(saved?.tmdbId?.takeIf { maxAge == MAX_AGE }, show, year, apiKey, languages, now)
            ?: return null
        // A season another device already described isn't asked for again.
        val known = base.described()
        val wanted = episodes.filter { it !in known }.mapTo(sortedSetOf()) { it.first } - base.seasons
        if (wanted.isEmpty()) return base
        return base.copy(
            seasons = base.seasons + wanted,
            episodes = merge(base.episodes, wanted.flatMap { fetchSeason(base.tmdbId, it, apiKey, languages) })
        )
    }

    private fun fetchShow(knownId: Long?, show: String, year: String?, apiKey: String, languages: List<String>, now: Long): ShowInfo? {
        val id = knownId ?: findShow(show, year, apiKey) ?: return null
        var info = ShowInfo(tmdbId = id, language = languages.first(), fetchedAt = now)
        for (language in languages) {
            val d = request<TvDetails>("/tv/$id", apiKey, "language" to language) ?: break
            info = info.copy(
                year = info.year ?: d.first_air_date?.take(4)?.ifBlank { null },
                genres = info.genres.ifEmpty { d.genres.mapNotNull { it.name?.ifBlank { null } } },
                overview = info.overview ?: d.overview?.trim()?.ifEmpty { null },
                backdropUrl = info.backdropUrl ?: d.backdrop_path?.let { "$IMAGES/w1280$it" }
            )
            if (info.overview != null && info.genres.isNotEmpty()) break
        }
        return info
    }

    /** The show's TMDb id: the result with exactly this name, else the first one. */
    private fun findShow(show: String, year: String?, apiKey: String): Long? {
        // "Doctor Who 2005": the year narrows the search, it isn't part of the name.
        val dated = TRAILING_YEAR.find(show.trim())
        val name = dated?.groupValues?.get(1) ?: show.trim()
        val from = dated?.groupValues?.get(2) ?: year
        fun search(query: String, vararg more: Pair<String, String>) =
            request<TvSearchHits>("/search/tv", apiKey, "query" to query, *more)?.results.orEmpty()
        val hits = (if (from != null) search(name, "first_air_date_year" to from) else emptyList())
            .ifEmpty { search(name) }
            .ifEmpty { if (dated != null) search(show.trim()) else emptyList() }
        val wanted = searchKey(name)
        return (hits.firstOrNull { h -> listOfNotNull(h.name, h.original_name).any { searchKey(it) == wanted } } ?: hits.firstOrNull())?.id
    }

    private fun fetchSeason(id: Long, season: Int, apiKey: String, languages: List<String>): List<EpisodeDetails> {
        val found = sortedMapOf<Int, EpisodeDetails>()
        for (language in languages) {
            val s = request<TvSeason>("/tv/$id/season/$season", apiKey, "language" to language) ?: break
            for (e in s.episodes) {
                val had = found[e.episode_number]
                found[e.episode_number] = EpisodeDetails(
                    season, e.episode_number,
                    name = had?.name ?: e.name?.trim()?.takeIf { it.isNotEmpty() && !GENERIC_EPISODE_NAME.matches(it) },
                    overview = had?.overview ?: e.overview?.trim()?.ifEmpty { null },
                    stillUrl = had?.stillUrl ?: e.still_path?.let { "$IMAGES/w500$it" }
                )
            }
            if (found.values.all { it.name != null && it.overview != null }) break
        }
        return found.values.toList()
    }

    /** The device's language as "fr-CA", then "fr", then English. */
    private fun languages(): List<String> {
        val locale = Locale.getDefault()
        val regional = if (locale.country.isEmpty()) locale.language else "${locale.language}-${locale.country}"
        return listOf(regional, locale.language, "en-US").filter { it.isNotEmpty() && it != "en" }.distinct()
    }

    /** Null when TMDb has no such page (404). */
    private inline fun <reified T> request(path: String, apiKey: String, vararg params: Pair<String, String>): T? {
        val query = (listOf("api_key" to apiKey) + params).joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
        return httpClient.newCall(Request.Builder().url("$API$path?$query").build()).execute().use { response ->
            if (response.code == 404) return null
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            json.decodeFromString<T>(response.body?.string() ?: throw IOException("Empty response body"))
        }
    }

    private fun save(key: String, info: ShowInfo) {
        publish(key, info)
        write(key, info)
    }

    private fun publish(key: String, info: ShowInfo) = _shows.update { it + (key to info) }

    private fun file(key: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, "$hash.json")
    }

    private fun read(key: String): ShowInfo? =
        runCatching { file(key).takeIf { it.exists() }?.let { json.decodeFromString<ShowInfo>(it.readText()) } }.getOrNull()

    private fun write(key: String, info: ShowInfo) {
        runCatching {
            dir.mkdirs()
            file(key).writeText(json.encodeToString(info))
        }.onFailure { AppLog.log("artwork", "couldn't save show info: ${it.message}") }
    }
}
