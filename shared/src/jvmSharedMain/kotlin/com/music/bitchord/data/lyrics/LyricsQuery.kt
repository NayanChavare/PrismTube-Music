package com.music.bitchord.data.lyrics

import java.text.Normalizer
import java.util.Locale

/**
 * A YouTube title, as a lyrics database would have indexed it.
 *
 * Every source here but [SimpMusicLyrics] is asked for a name, and the name
 * this app has is YouTube's, which is not the name anyone catalogued. "Dracula
 * (feat. JENNIE)" is filed by Apple, LRCLIB and everyone else as "Dracula", and
 * asked for verbatim it misses all of them — which is exactly how a track ends
 * up answered by whichever source happened to clean the title on its own
 * regardless of the order the user put their sources in.
 *
 * ### What is taken off, and what is deliberately left on
 *
 * Only credits and packaging: who else is on the record, and how the upload was
 * labelled. Those are not part of the recording's name anywhere.
 *
 * Anything that names a *different recording* stays — "(Remix)", "(Acoustic)",
 * "(Live)", "(Remastered 2011)", "(Sped Up)". Those look like the same kind of
 * bracket and are the opposite: stripping them turns a search for one recording
 * into a search for another, and the lyrics that come back are confidently
 * wrong rather than merely missing. A miss is recoverable; the wrong words
 * scrolling in time with the right song is not.
 */
fun String.forLyricsSearch(): String {
    var name = this
    CREDITS.forEach { pattern -> name = pattern.replace(name, " ") }
    return name.replace(WHITESPACE, " ").trim().trimEnd(',', '-', '–', '—').trim()
        // A title that was *only* packaging is no title at all; better to ask
        // with what we were given than with nothing.
        .ifBlank { trim() }
}

/**
 * Trims " - Topic" off an auto-generated channel name.
 *
 * YouTube's own artist channels for licensed music are named this way, and it
 * reaches the player as the artist on anything played from one.
 */
fun String.artistForLyricsSearch(): String =
    removeSuffix(" - Topic").trim().ifBlank { trim() }

/** Lower case, accents off ("ROSÉ" is "rose"), and only letters and digits. */
internal fun lyricNormalized(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFD)
        .replace(COMBINING_MARKS, "")
        .lowercase(Locale.ROOT)
        .map { if (it.isLetterOrDigit()) it else ' ' }
        .joinToString("")
        .replace(WHITESPACE, " ")
        .trim()

/** "Song (Live) - 2011 Remaster" → "song". */
internal fun lyricCoreOf(title: String): String =
    lyricNormalized(title.replace(BRACKETED_METADATA, " ").substringBefore(" - "))
        .ifEmpty { lyricNormalized(title) }

/** The version words in the parts [lyricCoreOf] throws away. */
internal fun lyricVersionOf(title: String): Set<String> {
    val extras = BRACKETED_METADATA.findAll(title).joinToString(" ") { it.value } +
        " " + title.substringAfter(" - ", "")
    return lyricNormalized(extras).split(' ').filter { it in LYRIC_VERSION_WORDS }.toSet()
}

internal fun lyricArtistsOf(artist: String): Set<String> {
    if (artist.isBlank()) return emptySet()
    val result = LinkedHashSet<String>()
    fun addTokens(raw: String) {
        raw.split(ARTIST_SEPARATORS)
            .map(::lyricNormalized)
            .filter { it.isNotEmpty() }
            .forEach { result += it }
    }
    addTokens(artist.replace(BRACKETED_METADATA, " "))
    BRACKETED_METADATA.findAll(artist).forEach { match ->
        val inner = match.groupValues[1]
        val normInner = lyricNormalized(inner)
        if (normInner.isNotEmpty() && NON_ALIAS_BRACKET_WORDS.none { it in normInner }) {
            addTokens(inner)
        }
    }
    if (result.isEmpty()) addTokens(artist)
    return result
}

internal fun lyricArtistsMatch(wantedArtist: String, candidateArtist: String): Boolean {
    val wantedArtists = lyricArtistsOf(wantedArtist)
    if (wantedArtists.isEmpty()) return true
    val candidateArtists = lyricArtistsOf(candidateArtist)
    return candidateArtists.any { it in wantedArtists }
}

internal fun lyricsTrackMatches(
    wantedTitle: String,
    wantedArtist: String,
    candidateTitle: String?,
    candidateArtist: String?,
    requireSameVersion: Boolean = true,
    allowBlankCandidate: Boolean = false,
): Boolean {
    val candTitle = candidateTitle?.trim().orEmpty()
    if (candTitle.isEmpty()) {
        if (!allowBlankCandidate) return false
    } else {
        val wantedCore = lyricCoreOf(wantedTitle)
        val candCore = lyricCoreOf(candTitle)
        if (wantedCore.isNotEmpty() && candCore != wantedCore) return false
        if (requireSameVersion && lyricVersionOf(candTitle) != lyricVersionOf(wantedTitle)) return false
    }

    val wantedArtists = lyricArtistsOf(wantedArtist)
    if (wantedArtists.isEmpty()) return true
    val candArtist = candidateArtist?.trim().orEmpty()
    if (candArtist.isEmpty()) return allowBlankCandidate
    return lyricArtistsOf(candArtist).any { it in wantedArtists }
}

private val WHITESPACE = Regex("""\s+""")
private val COMBINING_MARKS = Regex("""\p{Mn}+""")
private val BRACKETED_METADATA = Regex("""[(（\[]([^)\]）]*)[)\]）]""")
private val ARTIST_SEPARATORS = Regex(
    """\s*(?:,|，|、|&|;|/|\s+and\s+|\s+x\s+|\s+with\s+|\s+feat\.?\s+|\s+ft\.?\s+)\s*""",
    RegexOption.IGNORE_CASE,
)
private val NON_ALIAS_BRACKET_WORDS = setOf("cover", "tribute", "karaoke", "made famous", "instrumental")

/** Bracket words that make it a different recording, not a different label. */
private val LYRIC_VERSION_WORDS = setOf(
    "live", "remix", "remixed", "mix", "acoustic", "unplugged", "instrumental",
    "karaoke", "cappella", "acapella", "demo", "edit", "version", "cover",
    "sped", "slowed", "reverb", "nightcore", "lofi", "orchestral", "extended",
)

private val CREDITS = listOf(
    // Bracketed credits: (feat. X), [ft. X], (with X).
    Regex("""\s*[(\[]\s*(feat|ft|featuring|with)\b[^)\]]*[)\]]""", RegexOption.IGNORE_CASE),
    // The same, unbracketed and running to the end of the title.
    Regex("""\s+(feat|ft|featuring)\.?\s+.*$""", RegexOption.IGNORE_CASE),
    // How the upload was labelled, not what was recorded.
    Regex(
        """\s*[(\[]\s*(official\s*)?(music\s*)?""" +
            """(video|audio|visuali[sz]er|lyrics?\s*video|lyrics?|m/?v|hd|hq|4k|full\s*song)""" +
            """\s*[)\]]""",
        RegexOption.IGNORE_CASE,
    ),
    Regex("""\s*[(\[]\s*official\s*[)\]]""", RegexOption.IGNORE_CASE),
)
