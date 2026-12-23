package com.omniplay.app.games

import android.content.Context
import android.net.Uri
import com.omniplay.app.di.ServiceLocator
import com.omniplay.app.model.MediaItem
import com.omniplay.app.model.MediaSourceType
import com.omniplay.app.model.NES_EXTENSIONS
import com.omniplay.app.model.SNES_EXTENSIONS
import com.omniplay.app.network.SmbContextFactory
import jcifs.smb.SmbFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** A console the Games section plays, and the libretro emulator (core) bundled for it. */
enum class GameSystem(val label: String, val core: String, val thumbnails: String) {
    NES("NES", "fceumm", "Nintendo - Nintendo Entertainment System"),
    SNES("Super Nintendo", "snes9x", "Nintendo - Super Nintendo Entertainment System");

    /** The emulator library, as packaged in the APK. */
    fun coreFile(context: Context) = File(context.applicationInfo.nativeLibraryDir, "lib${core}_libretro_android.so")

    companion object {
        fun forExtension(extension: String): GameSystem? = when (extension.lowercase()) {
            in NES_EXTENSIONS -> NES
            in SNES_EXTENSIONS -> SNES
            else -> null
        }

        /** The console a library item is for: its extension, or for a .zip its folder's name. */
        fun guess(item: MediaItem): GameSystem? = forExtension(item.extension) ?: run {
            val folder = item.folderPath.lowercase()
            when {
                Regex("snes|super ?(nintendo|famicom)|sfc").containsMatchIn(folder) -> SNES
                Regex("(^|[^s])nes|famicom").containsMatchIn(folder) -> NES
                else -> null
            }
        }
    }
}

/** A game file read into memory (a .zip already unpacked), ready for the emulator. */
class LoadedGame(val system: GameSystem, val bytes: ByteArray, val fileName: String)

object Games {
    /** The game's name without the file extension ("Super Mario Bros. (World)"). */
    fun title(item: MediaItem): String = item.title ?: item.name.substringBeforeLast('.')

    /**
     * Box art from libretro's free thumbnail collection, matched by name: the file's own name first
     * (game sets usually use the same names), then with the usual region added.
     */
    fun boxArtUrls(item: MediaItem): List<String> {
        val system = GameSystem.guess(item) ?: return emptyList()
        val stem = item.name.substringBeforeLast('.')
        // The collection replaces these characters with "_" in file names.
        val clean = stem.replace(Regex("[&*/:`<>?\\\\|\"]"), "_")
        val base = clean.replace(Regex("\\s*[\\[(].*$"), "").trim()
        val names = linkedSetOf(clean, "$base (USA)", "$base (World)", "$base (Europe)", "$base (Japan)", "$base (USA, Europe)")
        return names.map { name ->
            "https://thumbnails.libretro.com/" + enc(system.thumbnails) + "/Named_Boxarts/" + enc(name) + ".png"
        }
    }

    /**
     * Looks the game up in libretro's whole box art list for its console (fetched once a month from
     * the collection's GitHub repository) and returns the closest name's picture, or null.
     */
    suspend fun findBoxArt(context: Context, item: MediaItem): String? = withContext(Dispatchers.IO) {
        val system = GameSystem.guess(item) ?: return@withContext null
        val names = boxArtIndex(context, system)
        val query = normalize(item.title ?: item.name.substringBeforeLast('.'))
        if (query.isEmpty()) return@withContext null
        val queryTokens = query.split(' ').toSet()
        var best: String? = null
        var bestScore = 0
        for (name in names) {
            val n = normalize(name)
            val score = if (n == query) 1000 + regionBonus(name) else {
                val tokens = n.split(' ').toSet()
                val overlap = (queryTokens intersect tokens).size.toDouble() / (queryTokens union tokens).size
                if (overlap < 0.5) continue
                (overlap * 100).toInt() + regionBonus(name)
            }
            if (score > bestScore) {
                bestScore = score
                best = name
            }
        }
        best?.let { "https://thumbnails.libretro.com/" + enc(system.thumbnails) + "/Named_Boxarts/" + enc(it) + ".png" }
    }

    /** A box art picture in libretro's collection. */
    class BoxArtMatch(val name: String, val url: String)

    /**
     * Box art in libretro's list for the game's console whose names are closest to [query] (the game's
     * name by default), best first — to pick from by hand.
     */
    suspend fun searchBoxArt(context: Context, item: MediaItem, query: String? = null, limit: Int = 24): List<BoxArtMatch> = withContext(Dispatchers.IO) {
        val system = GameSystem.guess(item) ?: return@withContext emptyList()
        val q = normalize(query?.takeIf { it.isNotBlank() } ?: item.title ?: item.name.substringBeforeLast('.'))
        if (q.isEmpty()) return@withContext emptyList()
        val qTokens = q.split(' ').toSet()
        boxArtIndex(context, system).mapNotNull { name ->
            val n = normalize(name)
            val tokens = n.split(' ').toSet()
            val overlap = (qTokens intersect tokens).size.toDouble() / (qTokens union tokens).size
            val score = when {
                n == q -> 1000
                n.startsWith(q) || q.startsWith(n) -> 500 + (overlap * 100).toInt()
                overlap >= 0.3 || (qTokens.size == 1 && tokens.containsAll(qTokens)) -> (overlap * 100).toInt()
                else -> return@mapNotNull null
            } + regionBonus(name)
            score to name
        }.sortedByDescending { it.first }.take(limit).map { (_, name) ->
            BoxArtMatch(name, "https://thumbnails.libretro.com/" + enc(system.thumbnails) + "/Named_Boxarts/" + enc(name) + ".png")
        }
    }

    private fun normalize(s: String) = s.lowercase()
        .replace(Regex("\\(.*?\\)|\\[.*?]"), " ")
        .replace("&", " and ")
        .replace(Regex("\\bthe\\b"), " ")
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
        .replace(Regex("\\s+"), " ")

    private fun regionBonus(name: String) = when {
        Regex("\\((Beta|Proto|Demo|Sample|Unl|Pirate)", RegexOption.IGNORE_CASE).containsMatchIn(name) -> -5
        name.contains("(USA") -> 5
        name.contains("(World") -> 4
        name.contains("(Europe") -> 3
        name.contains("(Japan") -> 1
        else -> 0
    }

    /** The console's box art names (without ".png"), cached for a month. */
    private fun boxArtIndex(context: Context, system: GameSystem): List<String> {
        val cache = File(File(context.cacheDir, "games").apply { mkdirs() }, "boxart-${system.core}.txt")
        if (cache.exists() && System.currentTimeMillis() - cache.lastModified() < 30L * 24 * 3_600_000) {
            return cache.readLines().filter { it.isNotBlank() }
        }
        val repo = system.thumbnails.replace(' ', '_')
        val conn = java.net.URL("https://api.github.com/repos/libretro-thumbnails/$repo/git/trees/master?recursive=1").openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        val body = try {
            if (conn.responseCode != 200) error("The box art list didn't load (HTTP ${conn.responseCode}).")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
        val tree = org.json.JSONObject(body).optJSONArray("tree") ?: org.json.JSONArray()
        val names = (0 until tree.length()).mapNotNull { i ->
            val path = tree.optJSONObject(i)?.optString("path").orEmpty()
            if (path.startsWith("Named_Boxarts/") && path.endsWith(".png")) path.removePrefix("Named_Boxarts/").removeSuffix(".png") else null
        }
        if (names.isNotEmpty()) cache.writeText(names.joinToString("\n"))
        return names
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** Reads the game (from this device or a share) and unpacks it if it's zipped. */
    suspend fun load(context: Context, item: MediaItem): LoadedGame = withContext(Dispatchers.IO) {
        val raw = if (item.sourceType == MediaSourceType.NETWORK) {
            val share = ServiceLocator.settingsRepository.shareById(item.shareId ?: "")
                ?: error("The network share for this game is no longer set up.")
            val url = SmbContextFactory.urlFor(share, item.path.removePrefix("smb://${share.id}/"))
            SmbFile(url, SmbContextFactory.contextFor(share)).openInputStream().use { it.readBytes() }
        } else {
            context.contentResolver.openInputStream(Uri.parse(item.path))?.use { it.readBytes() }
                ?: error("Couldn't open ${item.name}.")
        }
        GameSystem.forExtension(item.extension)?.let { return@withContext LoadedGame(it, raw, item.name) }
        if (item.extension.lowercase() == "zip") {
            ZipInputStream(raw.inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val system = GameSystem.forExtension(entry.name.substringAfterLast('.', ""))
                    if (system != null) return@withContext LoadedGame(system, zip.readBytes(), entry.name.substringAfterLast('/'))
                }
            }
            error("No NES or Super Nintendo game in ${item.name}.")
        }
        error("${item.name} isn't a game this app can play (NES or Super Nintendo, possibly zipped).")
    }

    /** A game ready to play: its console and a copy of its file on this device. */
    class PreparedGame(val system: GameSystem, val file: File, val downloaded: Boolean)

    /**
     * Copies the game to this device (unzipped) before playing, so it plays from a local file even
     * when it's on a share. Only the last game played is kept: playing it again uses the copy
     * (unless the original changed); another game replaces it.
     */
    suspend fun prepare(context: Context, item: MediaItem): PreparedGame = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "games/last").apply { mkdirs() }
        val key = key(item)
        // What the copy was made from: the original's size and date, and the console.
        val stamp = "${item.sizeBytes}|${item.modifiedAtMillis}"
        val meta = File(dir, "$key.meta")
        val lines = runCatching { meta.readLines() }.getOrNull()
        if (lines != null && lines.size >= 3 && lines[0] == stamp) {
            val system = GameSystem.entries.firstOrNull { it.name == lines[1] }
            val file = File(dir, lines[2])
            if (system != null && file.exists() && file.length() > 0) return@withContext PreparedGame(system, file, downloaded = false)
        }
        val game = load(context, item)
        dir.listFiles()?.forEach { it.delete() }
        val ext = game.fileName.substringAfterLast('.', game.system.name.lowercase()).lowercase()
        val file = File(dir, "$key.$ext")
        file.writeBytes(game.bytes)
        meta.writeText(listOf(stamp, game.system.name, file.name).joinToString("\n"))
        PreparedGame(game.system, file, downloaded = true)
    }

    // ---- Saves, resume points, last played, picture look ----

    private fun key(item: MediaItem): String =
        MessageDigest.getInstance("SHA-1").digest(item.id.toByteArray()).joinToString("") { "%02x".format(it) }.take(24)

    private fun dir(context: Context, name: String) = File(context.filesDir, "games/$name").apply { mkdirs() }

    /** The game's own battery save (what it saves itself, like a Zelda save file). */
    fun sramFile(context: Context, item: MediaItem) = File(dir(context, "saves"), key(item) + ".srm")
    /** The save state made from the menu. */
    fun stateFile(context: Context, item: MediaItem) = File(dir(context, "states"), key(item) + ".state")
    /** Where you left off (saved when leaving the game, picked up next time). */
    fun resumeFile(context: Context, item: MediaItem) = File(dir(context, "states"), key(item) + ".resume")
    fun systemDir(context: Context) = dir(context, "system")
    fun savesDir(context: Context) = dir(context, "saves")

    private fun prefs(context: Context) = context.getSharedPreferences("games", Context.MODE_PRIVATE)

    fun markPlayed(context: Context, item: MediaItem) {
        prefs(context).edit().putLong("played:" + item.id, System.currentTimeMillis()).apply()
    }

    fun lastPlayed(context: Context, item: MediaItem): Long = prefs(context).getLong("played:" + item.id, 0L)

    enum class Look(val label: String) { ORIGINAL("Original"), CRT("Old CRT TV"), LCD("Handheld LCD"), SHARP("Sharp pixels"), SMOOTH("Smooth") }

    fun look(context: Context): Look =
        Look.entries.firstOrNull { it.name == prefs(context).getString("look", null) } ?: Look.ORIGINAL

    fun setLook(context: Context, look: Look) {
        prefs(context).edit().putString("look", look.name).apply()
    }

    /** The game picked to play (handed to [GameActivity]; one at a time). */
    @Volatile var pending: MediaItem? = null

    fun launch(context: Context, item: MediaItem) {
        pending = item
        context.startActivity(android.content.Intent(context, GameActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
