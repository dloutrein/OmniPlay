package com.omniplay.app.model

import kotlinx.serialization.Serializable
import java.util.UUID

enum class MediaKind { VIDEO, AUDIO, IMAGE, GAME, OTHER }

enum class MediaSourceType { LOCAL, NETWORK }

private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "avi", "mov", "webm", "m4v", "wmv", "flv", "mpg", "mpeg")
private val AUDIO_EXTENSIONS = setOf("mp3", "flac", "wav", "m4a", "ogg", "aac", "wma", "opus")
private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "tiff")
/** NES and SNES game files (the Games section's emulators). */
val NES_EXTENSIONS = setOf("nes", "unf", "unif", "fds")
val SNES_EXTENSIONS = setOf("sfc", "smc", "fig", "swc")
/** A folder whose name says it holds games: zipped games inside it count as games. */
private val GAME_FOLDER = Regex("(?i)(^|/)(roms?|games?|jeux|nes|snes|famicom|super ?famicom|(super )?nintendo)(/|$)")

fun classifyExtension(extension: String): MediaKind {
    val lower = extension.lowercase().removePrefix(".")
    return when {
        lower in VIDEO_EXTENSIONS -> MediaKind.VIDEO
        lower in AUDIO_EXTENSIONS -> MediaKind.AUDIO
        lower in IMAGE_EXTENSIONS -> MediaKind.IMAGE
        lower in NES_EXTENSIONS || lower in SNES_EXTENSIONS -> MediaKind.GAME
        else -> MediaKind.OTHER
    }
}

/** Like [classifyExtension], plus .zip files in a games folder ([relPath] = the file's path in its folder/share). */
fun classifyFile(extension: String, relPath: String): MediaKind {
    val kind = classifyExtension(extension)
    if (kind != MediaKind.OTHER) return kind
    return if (extension.lowercase() in setOf("zip", "7z") && GAME_FOLDER.containsMatchIn(relPath.substringBeforeLast('/', ""))) MediaKind.GAME else MediaKind.OTHER
}

/**
 * A scanned media file.
 *
 * [path] means different things per [sourceType]: for LOCAL it's a `content://` MediaStore URI
 * (openable directly by any app via an ACTION_VIEW intent); for NETWORK it's `smb://<shareId>/<relPath>`
 * where `<shareId>` is looked up against [NetworkShare.id] at play time to resolve real
 * host/credentials — the id, not the host, is embedded so nothing sensitive ends up in a URI
 * that might be logged.
 */
@Serializable
data class MediaItem(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val path: String,
    val kind: MediaKind,
    val extension: String,
    val sizeBytes: Long,
    val modifiedAtMillis: Long,
    val sourceType: MediaSourceType,
    /** Only meaningful when [sourceType] is NETWORK. */
    val shareId: String? = null,
    /** Only meaningful when [sourceType] is LOCAL and it came from a configured [LocalFolder] (not a whole-device MediaStore scan). Lets the browser tell two configured folders' items apart when their relative paths would otherwise collide. */
    val folderId: String? = null,
    /** Populated on demand by ArtworkFetcher; null until fetched (or if nothing suitable was found). */
    val artworkUrl: String? = null,
    /**
     * The folder this item sits in, relative to its configured local folder / network share root
     * ("" for the root itself, "Movies/Action" for a nested one) — captured at scan time by each
     * scanner, since it's cheap to track while walking and far more reliable than trying to parse
     * it back out of a content:// URI or MediaStore id after the fact.
     */
    val folderPath: String = "",
    /** The fields below are populated on demand by "Fetch"; null until fetched. */
    val title: String? = null,
    val year: String? = null,
    /** User-assigned, free-form, via the per-item edit dialog; never auto-fetched. */
    val tags: List<String> = emptyList(),
    /**
     * True once a "Fetch" attempt has completed for this item, win or lose. Distinct
     * from having a title: guessTitle() always produces *something* from the filename, so "has a
     * title" can't tell a real match from "we looked and found nothing" — without this flag, an
     * item that genuinely has no match would look identical to one never checked, and a failed item
     * would get silently retried forever (or, before this existed, a guessed title made it look
     * "done" and get skipped forever instead). This is what lets the UI show "no info found — add
     * it yourself" instead of just doing nothing.
     */
    val infoFetched: Boolean = false,
    /** The title was typed by hand: fetching keeps it (Reset title in edit info clears it). */
    val titleEdited: Boolean = false,
    /** Set in edit info: this is an episode of a show (the title is the show's name). */
    val season: Int? = null,
    val episode: Int? = null,
    /** The episode's own name (from TMDb on Fetch), shown on its card as "S01E02 · Name". */
    val episodeTitle: String? = null
)

/** Which lookups a Fetch may use (chosen in its options popup). */
@Serializable
data class FetchSources(
    val itunes: Boolean = true,
    val tmdb: Boolean = true,
    val musicbrainz: Boolean = true,
    val frame: Boolean = true,
    /** Seconds into the video for Frame (a clip shorter than that uses 10% in). */
    val frameAt: Double = DEFAULT_FRAME_AT,
    /** The order they're tried in (set in Settings → Artwork and info). */
    val order: List<String> = DEFAULT_ORDER
) {
    fun enabled(key: String): Boolean = when (key) {
        "itunes" -> itunes
        "tmdb" -> tmdb
        "musicbrainz" -> musicbrainz
        "frame" -> frame
        else -> false
    }

    /** The switched-on sources, in order. */
    fun ordered(): List<String> = (order + DEFAULT_ORDER).distinct().filter(::enabled)

    companion object {
        val DEFAULT_ORDER = listOf("itunes", "tmdb", "musicbrainz", "frame")
        val LABELS = mapOf("itunes" to "iTunes", "tmdb" to "TMDb", "musicbrainz" to "MusicBrainz", "frame" to "Frame")
        const val DEFAULT_FRAME_AT = 10.0
    }
}

/** The subset of MediaItem's on-demand fields that "Fetch" produces, and that an SMB sidecar persists. */
@Serializable
data class MediaMetadata(
    val title: String? = null,
    val year: String? = null,
    val artworkUrl: String? = null,
    val tags: List<String> = emptyList(),
    val infoFetched: Boolean = false,
    /** The title was typed by hand (kept by fetches on every device). */
    val titleEdited: Boolean = false,
    /** Season / episode set in edit info (shared with the other devices). */
    val season: Int? = null,
    val episode: Int? = null,
    /** The episode's own name (from TMDb), for an episode. */
    val episodeTitle: String? = null,
    /** Where playback was left off (ms) — shared with the other apps through the sidecar file. */
    val resumePositionMs: Long? = null,
    /** When [resumePositionMs] was saved (ms since epoch); the newest wins. */
    val resumeUpdatedAt: Long? = null,
    /** The episode's description and picture, and its show's info (from TMDb), for the TV show screen. */
    val overview: String? = null,
    val stillUrl: String? = null,
    val show: SharedShow? = null
)

/** What TMDb says about a show, kept in each of its episodes' sidecar files. */
@Serializable
data class SharedShow(
    val tmdbId: Long,
    val year: String? = null,
    val genres: List<String> = emptyList(),
    val overview: String? = null,
    val backdropUrl: String? = null
)

/** A user-picked device folder (SAF tree URI) to scope the local scan to. */
@Serializable
data class LocalFolder(
    val id: String = UUID.randomUUID().toString(),
    val treeUri: String,
    val label: String
)

@Serializable
data class NetworkShare(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val host: String,
    val share: String,
    val subPath: String = "",
    val domain: String = "WORKGROUP",
    val username: String = "",
    val password: String = "",
    /** Another address for the same computer, e.g. its ZeroTier IP — used when [host] can't be reached (away from home). */
    val backupHost: String = ""
)

/**
 * Describes how to search a single user-provided site and parse its results page.
 * Selectors are plain CSS selectors evaluated with Jsoup against the fetched HTML.
 */
@Serializable
data class SiteProfile(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    /** Use {query} as the placeholder for the URL-encoded search term. */
    val searchUrlTemplate: String,
    val resultItemSelector: String,
    val titleSelector: String,
    /** Selector (relative to the result item) for the <a> whose href is the magnet/.torrent link, or a detail-page link. */
    val linkSelector: String,
    val sizeSelector: String = "",
    val seedersSelector: String = "",
    /** If linkSelector points to a detail page rather than the download link directly, the selector to find it there. */
    val detailPageLinkSelector: String = "",
    /**
     * Set this when the site renders its results with JavaScript (check "View Page Source" vs.
     * the Layout Inspector — if your selectors only match there, this is why). Fetches for this
     * profile go through an off-screen WebView instead of a plain HTTP request, so the page
     * actually executes its JS before scraping. Slower; leave off for ordinary server-rendered
     * sites.
     */
    val useHeadlessBrowser: Boolean = false
)

data class SearchResultItem(
    val title: String,
    val downloadUrl: String,
    val size: String,
    val seeders: String,
    val sourceProfileId: String,
    val sourceProfileLabel: String
)

/**
 * A folder somewhere the app can write to: this device's Downloads/OmniPlay folder, a
 * folder inside one of the configured local folders, or a folder on one of the configured network
 * shares. Used by "Copy to…" and as where finished torrent downloads are saved.
 */
@Serializable
data class TransferTarget(
    val type: String = DEVICE_DOWNLOADS,
    /** The LocalFolder / NetworkShare id; unused for DEVICE_DOWNLOADS. */
    val id: String = "",
    /** Folder inside it, "" for its top level, "Movies/Action" for a nested one. */
    val relPath: String = ""
) {
    fun encode(): String = listOf(type, id, relPath).joinToString("\u0000")

    fun child(name: String) = copy(relPath = if (relPath.isEmpty()) name else "$relPath/$name")

    fun parent() = copy(relPath = relPath.substringBeforeLast('/', ""))

    companion object {
        const val DEVICE_DOWNLOADS = "downloads"
        const val FOLDER = "folder"
        const val SHARE = "share"

        fun decode(value: String): TransferTarget {
            val parts = value.split("\u0000")
            return if (parts.size == 3) TransferTarget(parts[0], parts[1], parts[2]) else TransferTarget()
        }
    }
}

@Serializable
data class AppSettings(
    val localFolders: List<LocalFolder> = emptyList(),
    val networkShares: List<NetworkShare> = emptyList(),
    val siteProfiles: List<SiteProfile> = emptyList(),
    /** Free key from themoviedb.org/settings/api — used for the TMDb artwork/year fallback (movies & TV) when iTunes has nothing. Empty means that fallback is skipped. */
    val tmdbApiKey: String = "",
    /** Where finished torrent downloads are saved. */
    val torrentTarget: TransferTarget = TransferTarget(),
    /** This device's id for "Send to another device" (made up once, then kept). */
    val deviceId: String = "",
    /** How this device shows up on other devices ("" = its model name). */
    val deviceName: String = "",
    /** The network share used as the mailbox for "Send to another device"; "" = off. */
    val remoteShareId: String = "",
    /** Folders left out of scans (with everything inside): "local:<folderId>:<rel/path>" or "network:<shareId>:<rel/path>". */
    val excludedFolders: List<String> = emptyList(),
    /** Show excluded folders (greyed) in the Folders view, so they can be included again. */
    val showExcludedFolders: Boolean = false
)

/** One lookup step's outcome for a single item during "Fetch" — what the progress dialog's log is built from. */
data class ScanLogEntry(
    val step: String, // "iTunes" | "TMDb" | "Album art" | "Video frame"
    val result: String, // "found" | "not-found" | "error"
    val detail: String? = null
)

/** A live progress event for one item during a "Fetch" run — not persisted, UI-only. */
data class ScanProgressEvent(
    val itemId: String,
    val itemName: String,
    val status: String, // "started" | "done" | "cached" | "error"
    val log: List<ScanLogEntry> = emptyList(),
    /** Set when status is "error" — an unexpected failure outside the normal found/not-found steps. */
    val error: String? = null
)
