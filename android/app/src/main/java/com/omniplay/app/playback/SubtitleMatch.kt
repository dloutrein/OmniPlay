package com.omniplay.app.playback

/**
 * Which subtitle files next to a video (or in a subfolder such as "Subs/") belong to it, and what
 * to call them. Pure Kotlin (no Android), so it runs in the desktop JVM tests too; the listing and
 * reading are done by [SubtitleFinder]. Same rules as the desktop app's shared/subtitles.ts and the
 * Samsung TV app's subtitles.js.
 */
object SubtitleMatch {
    val EXTENSIONS = listOf("srt", "vtt", "ass", "ssa")
    private val VIDEO_EXTENSIONS = listOf("mp4", "mkv", "avi", "mov", "webm", "m4v", "wmv", "flv", "mpg", "mpeg", "ts", "m2ts")

    /** Subtitle files bigger than this aren't subtitles (or aren't worth loading). */
    const val MAX_BYTES = 5L * 1024 * 1024
    /** How deep below the video's folder to look ("Subs/" = 1, "Subs/Episode 1/" = 2). */
    private const val MAX_DEPTH = 2
    /** Subfolders listed at most, so a video in a big folder of other movies doesn't list them all. */
    private const val MAX_FOLDERS = 40

    data class Entry(val name: String, val isDirectory: Boolean, val size: Long? = null)

    data class Found(
        /** Path relative to the video's folder, "/"-separated ("Movie.en.srt", "Subs/2_English.srt"). */
        val relPath: String,
        val name: String,
        val extension: String,
        /** Shown in the player's subtitle menu ("English", "French (Forced)", "Subs 2"). */
        val label: String,
        /** ISO 639-1 code when the name says which language, else "". */
        val language: String
    )

    private class Language(val code: String, val name: String)

    private val LANGUAGES: Map<String, Language> = buildMap {
        fun add(code: String, name: String, vararg tokens: String) = tokens.forEach { put(it, Language(code, name)) }
        add("en", "English", "en", "eng", "english", "anglais")
        add("fr", "French", "fr", "fre", "fra", "french", "francais", "français", "vf", "vff", "vfq", "vostfr", "fr-ca", "frc")
        add("es", "Spanish", "es", "spa", "esp", "spanish", "espanol", "español", "castellano", "latino")
        add("de", "German", "de", "ger", "deu", "german", "deutsch")
        add("it", "Italian", "ita", "italian", "italiano")
        add("pt", "Portuguese", "pt", "por", "portuguese", "portugues", "português", "pt-br", "ptbr", "pob", "brazilian")
        add("nl", "Dutch", "nl", "dut", "nld", "dutch", "nederlands")
        add("ja", "Japanese", "ja", "jpn", "jap", "japanese")
        add("zh", "Chinese", "zh", "chi", "zho", "chs", "cht", "chinese")
        add("ko", "Korean", "ko", "kor", "korean")
        add("ru", "Russian", "ru", "rus", "russian")
        add("ar", "Arabic", "ar", "ara", "arabic")
        add("pl", "Polish", "pl", "pol", "polish")
        add("sv", "Swedish", "sv", "swe", "swedish")
        add("da", "Danish", "da", "dan", "danish")
        add("nb", "Norwegian", "nor", "nob", "norwegian")
        add("fi", "Finnish", "fi", "fin", "finnish")
        add("tr", "Turkish", "tr", "tur", "turkish")
        add("el", "Greek", "el", "gre", "ell", "greek")
        add("he", "Hebrew", "he", "heb", "hebrew")
        add("hu", "Hungarian", "hu", "hun", "hungarian")
        add("cs", "Czech", "cs", "cze", "ces", "czech")
        add("ro", "Romanian", "ro", "rum", "ron", "romanian")
    }

    /** A folder that only holds subtitles: "Subs", "Subtitles", "Sous-titres", "ST", "VOSTFR"… */
    private val SUBS_FOLDER = Regex("^(subs?|subtitles?|subtitulos|sous[ ._-]?titres?|st|srt|vostfr|captions?)$", RegexOption.IGNORE_CASE)
    private val EPISODE = Regex("(?:^|[^a-z0-9])s(\\d{1,2})[ ._-]?e(\\d{1,3})(?![0-9])|(?:^|[^a-z0-9])(\\d{1,2})x(\\d{2,3})(?![0-9])", RegexOption.IGNORE_CASE)
    private val SEPARATORS = Regex("[._\\-()\\[\\]{}]+")
    private val SAMPLE = Regex("\\b(sample|trailer)\\b")

    fun extensionOf(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(dot + 1).lowercase() else ""
    }

    private fun baseOf(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }

    /** Lowercase, with dots/underscores/dashes/brackets as single spaces, for comparing names. */
    private fun norm(s: String) = s.lowercase().replace(SEPARATORS, " ").replace(Regex("\\s+"), " ").trim()

    private fun episodeTag(s: String): String? {
        val m = EPISODE.find(s) ?: return null
        val season = (m.groups[1] ?: m.groups[3])!!.value.toInt()
        val episode = (m.groups[2] ?: m.groups[4])!!.value.toInt()
        return "${season}x$episode"
    }

    fun isSubtitleName(name: String) = !name.startsWith(".") && extensionOf(name) in EXTENSIONS
    private fun isVideoName(name: String) = extensionOf(name) in VIDEO_EXTENSIONS

    private class Candidate(val relPath: String, val name: String, val dirs: List<String>)

    /**
     * The subtitle files that go with [videoName], given a way to list a folder relative to the
     * video's folder ("" = the video's folder itself, "Subs" = its subfolder; null when it can't be
     * read). Looks in the video's folder and up to two levels of subfolders, skipping subfolders
     * that hold videos of their own (another movie's folder). A file goes with the video when its
     * name starts with the video's name, it sits in a folder named after the video, it has the same
     * episode number (S01E02 / 1x02), or the video is the only one in its folder.
     */
    fun find(videoName: String, list: (String) -> List<Entry>?): List<Found> {
        val root = list("") ?: return emptyList()
        val videoBase = norm(baseOf(videoName))
        val videoEpisode = episodeTag(videoName)
        // Torrent "sample" / "trailer" clips don't count as other videos.
        val onlyVideo = root.count { !it.isDirectory && isVideoName(it.name) && !SAMPLE.containsMatchIn(norm(it.name)) } <= 1
        val candidates = mutableListOf<Candidate>()
        var listed = 0

        fun relatesToVideo(folder: String): Boolean =
            norm(folder).startsWith(videoBase) || (videoEpisode != null && episodeTag(folder) == videoEpisode)

        fun visit(entries: List<Entry>, dirs: List<String>, insideSubs: Boolean) {
            val prefix = if (dirs.isEmpty()) "" else dirs.joinToString("/") + "/"
            for (e in entries) {
                if (!e.isDirectory && isSubtitleName(e.name) && (e.size == null || e.size <= MAX_BYTES)) {
                    candidates += Candidate(prefix + e.name, e.name, dirs)
                }
            }
            if (dirs.size >= MAX_DEPTH) return
            val folders = entries.filter { it.isDirectory && !it.name.startsWith(".") }
            for (f in folders) {
                // Subtitle folders, folders named after this video, and, when this is the only video
                // around (or already inside a subtitle folder), any of them.
                val worth = SUBS_FOLDER.matches(f.name.trim()) || relatesToVideo(f.name) || insideSubs || (onlyVideo && folders.size <= 10)
                if (!worth || listed >= MAX_FOLDERS) continue
                listed++
                val children = list(prefix + f.name) ?: continue
                if (children.any { !it.isDirectory && isVideoName(it.name) }) continue // another title's folder
                visit(children, dirs + f.name, insideSubs || SUBS_FOLDER.matches(f.name.trim()))
            }
        }
        visit(root, emptyList(), false)

        val matches = candidates.filter { c ->
            val fileBase = norm(baseOf(c.name))
            val tags = (listOf(episodeTag(c.name)) + c.dirs.map { episodeTag(it) }).filterNotNull()
            when {
                videoEpisode != null && tags.isNotEmpty() && videoEpisode !in tags -> false
                fileBase.startsWith(videoBase) -> true
                c.dirs.any { norm(it).startsWith(videoBase) } -> true
                videoEpisode != null && videoEpisode in tags -> true
                else -> onlyVideo
            }
        }
        val collator = java.text.Collator.getInstance().apply { strength = java.text.Collator.SECONDARY }
        val sorted = matches.map { describe(it, videoName) }.sortedWith(
            compareBy<Found> { it.relPath.split("/").size }
                .thenComparator { a, b -> compareNatural(a.label, b.label, collator) }
                .thenComparator { a, b -> compareNatural(a.relPath, b.relPath, collator) }
        )
        val seen = HashMap<String, Int>()
        return sorted.map { f ->
            val n = (seen[f.label] ?: 0) + 1
            seen[f.label] = n
            if (n > 1) f.copy(label = "${f.label} $n") else f
        }
    }

    /** Compares with runs of digits as numbers ("2_English" before "10_English"). */
    private fun compareNatural(a: String, b: String, collator: java.text.Collator): Int {
        val digits = Regex("\\d+")
        val pad = { s: String -> digits.replace(s) { it.value.padStart(10, '0') } }
        return collator.compare(pad(a), pad(b))
    }

    /** Label and language for one file, from what its name adds to the video's name. */
    private fun describe(c: Candidate, videoName: String): Found {
        val extension = extensionOf(c.name)
        var rest = baseOf(c.name)
        val videoBase = baseOf(videoName)
        if (norm(rest).startsWith(norm(videoBase))) {
            // "Movie.2019.en.forced" -> "en.forced": drop as many characters as the video's name
            // has, not counting separators (they may differ).
            var need = norm(videoBase).replace(" ", "").length
            var i = 0
            while (i < rest.length && need > 0) {
                if (!(rest[i] in "._-()[]{}" || rest[i].isWhitespace())) need--
                i++
            }
            rest = rest.substring(i)
        }
        // Separators, and a bracket the video's name closed ("Movie-[GROUP].srt" leaves "]"), go too.
        rest = rest.replace(Regex("^[\\s._\\-)\\]}]+"), "").replace(Regex("^\\d{1,2}_"), "") // "2_English" (common in Subs folders)
        val tokens = norm(rest).split(" ").filter { it.isNotEmpty() }
        val language = tokens.firstNotNullOfOrNull { LANGUAGES[it] }
            ?: rest.lowercase().split(Regex("[\\s._()\\[\\]]+")).firstNotNullOfOrNull { LANGUAGES[it] }
        val flags = buildList {
            if (tokens.any { it == "forced" || it == "force" || it == "forces" }) add("Forced")
            if (tokens.any { it == "sdh" || it == "hi" || it == "cc" }) add("SDH")
        }
        var label = when {
            language != null -> language.name
            rest.isNotBlank() -> rest.replace(Regex("[._]+"), " ").replace(Regex("\\s+"), " ").trim()
            else -> "Subtitles"
        }
        if (flags.isNotEmpty()) label += " (${flags.joinToString(", ")})"
        return Found(c.relPath, c.name, extension, label, language?.code ?: "")
    }

    /**
     * Subtitle bytes as text: UTF-8 / UTF-16 when they are (BOM or valid UTF-8), else
     * Windows-1252 — most older .srt files, French ones especially, aren't UTF-8.
     */
    fun decode(bytes: ByteArray): String {
        fun b(i: Int) = bytes[i].toInt() and 0xff
        if (bytes.size >= 2 && b(0) == 0xff && b(1) == 0xfe) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        if (bytes.size >= 2 && b(0) == 0xfe && b(1) == 0xff) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        if (bytes.size >= 3 && b(0) == 0xef && b(1) == 0xbb && b(2) == 0xbf) return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        return try {
            decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            String(bytes, charset("windows-1252"))
        }
    }
}
