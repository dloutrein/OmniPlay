// Subtitle matching (SubtitleMatch.kt) on a desktop JVM: the same cases as the desktop app's
// test/subtitles.test.mjs, so the two apps pick and name the same files.
import com.omniplay.app.playback.SubtitleMatch

/** A folder tree: a String value is a file, a Map is a folder. */
private fun lister(tree: Map<String, Any>, counter: IntArray? = null): (String) -> List<SubtitleMatch.Entry>? = { rel ->
    counter?.let { it[0]++ }
    var node: Any? = tree
    for (part in rel.split('/').filter { it.isNotEmpty() }) node = (node as? Map<*, *>)?.get(part)
    (node as? Map<*, *>)?.map { (k, v) -> SubtitleMatch.Entry(k as String, v is Map<*, *>) }
}

private fun found(video: String, tree: Map<String, Any>) = SubtitleMatch.find(video, lister(tree)).map { listOf(it.relPath, it.label, it.language) }

private var failures = 0
private fun check(name: String, actual: Any?, expected: Any?) {
    if (actual == expected) println("ok   $name") else {
        failures++
        println("FAIL $name\n  expected $expected\n  actual   $actual")
    }
}

fun main() {
    check("same folder", found("Movie.2019.1080p.mkv", mapOf(
        "Movie.2019.1080p.mkv" to "", "Movie.2019.1080p.srt" to "", "Movie.2019.1080p.en.srt" to "",
        "Movie.2019.1080p.fr.forced.srt" to "", "Movie 2019 1080p.FRENCH.ass" to "",
        "Other.Movie.mkv" to "", "Other.Movie.srt" to "", "notes.txt" to ""
    )), listOf(
        listOf("Movie.2019.1080p.en.srt", "English", "en"),
        listOf("Movie 2019 1080p.FRENCH.ass", "French", "fr"),
        listOf("Movie.2019.1080p.fr.forced.srt", "French (Forced)", "fr"),
        listOf("Movie.2019.1080p.srt", "Subtitles", "")
    ))
    val odyssey = "The.Odyssey.2026.1080p.BluRay.x264.AAC5.1-[YTS.GG - YTS.BZ]"
    check("video name ending in a bracket", found("$odyssey.mp4", mapOf(
        "$odyssey.mp4" to "", "$odyssey.srt" to "", "$odyssey.en.srt" to "", "$odyssey.(Commentary).srt" to ""
    )), listOf(
        listOf("$odyssey.(Commentary).srt", "(Commentary)", ""),
        listOf("$odyssey.en.srt", "English", "en"),
        listOf("$odyssey.srt", "Subtitles", "")
    ))
    check("Subs subfolder", found("The.Film.2020.mkv", mapOf(
        "The.Film.2020.mkv" to "", "Sample.mkv" to "",
        "Subs" to mapOf("2_English.srt" to "", "3_English.srt" to "", "4_French.srt" to "", "idx.sub" to ""),
        "Extras" to mapOf("Making.of.mkv" to "", "Making.of.srt" to "")
    )), listOf(
        listOf("Subs/2_English.srt", "English", "en"),
        listOf("Subs/3_English.srt", "English 2", "en"),
        listOf("Subs/4_French.srt", "French", "fr")
    ))
    check("season folder", found("Show.S01E02.mkv", mapOf(
        "Show.S01E01.mkv" to "", "Show.S01E02.mkv" to "", "Show.S01E02.en.srt" to "", "Show.S01E01.fr.srt" to "",
        "Subs" to mapOf(
            "Show.S01E01" to mapOf("2_English.srt" to ""),
            "Show.S01E02" to mapOf("2_English.srt" to "", "5_Spanish.srt" to ""),
            "S01E02.French.srt" to "", "S01E01.French.srt" to "", "English.srt" to ""
        )
    )), listOf(
        listOf("Show.S01E02.en.srt", "English", "en"),
        listOf("Subs/S01E02.French.srt", "French", "fr"),
        listOf("Subs/Show.S01E02/2_English.srt", "English 2", "en"),
        listOf("Subs/Show.S01E02/5_Spanish.srt", "Spanish", "es")
    ))
    val big = HashMap<String, Any>(mapOf("Loose.Movie.mkv" to "", "Another.mkv" to ""))
    for (i in 0 until 100) big["Movie $i"] = mapOf("Movie.$i.mkv" to "", "Movie.$i.srt" to "")
    val listings = IntArray(1)
    check("big folder: nothing, one listing", SubtitleMatch.find("Loose.Movie.mkv", lister(big, listings)).size to listings[0], 0 to 1)
    check("decode UTF-8 BOM", SubtitleMatch.decode(byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte(), 0xc3.toByte(), 0xa9.toByte())), "é")
    check("decode UTF-8", SubtitleMatch.decode("été".toByteArray(Charsets.UTF_8)), "été")
    check("decode Windows-1252", SubtitleMatch.decode(byteArrayOf(0xe9.toByte(), 0x74, 0xe9.toByte(), 0x20, 0x80.toByte())), "été €")
    check("decode UTF-16LE BOM", SubtitleMatch.decode(byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0xe9.toByte(), 0)), "é")
    if (failures > 0) {
        println("$failures failed")
        kotlin.system.exitProcess(1)
    }
}
