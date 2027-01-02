package com.music.bitchord.data.lyrics

import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.Test

class LyricsPickTest {

    private fun result(source: LyricsSource, timeMs: Long) =
        LyricsRepository.Result(source, listOf(LyricLine(timeMs = timeMs, text = "line")))

    @Test
    fun `plain lyrics found first do not shadow line-synced ones when syllable sync is preferred`() = runBlocking {
        val picked = LyricsRepository.pick(
            listOf(
                LyricsSource.YOUTUBE_MUSIC to suspend { result(LyricsSource.YOUTUBE_MUSIC, 0L) },
                LyricsSource.LRCLIB to suspend { result(LyricsSource.LRCLIB, 1_000L) },
            ),
            prioritizeSyllableSync = true,
        )

        assertEquals(LyricsSource.LRCLIB, picked?.source)
    }

    @Test
    fun `plain lyrics are still the answer when nothing is timed`() = runBlocking {
        val picked = LyricsRepository.pick(
            listOf(LyricsSource.YOUTUBE_MUSIC to suspend { result(LyricsSource.YOUTUBE_MUSIC, 0L) }),
            prioritizeSyllableSync = true,
        )

        assertEquals(LyricsSource.YOUTUBE_MUSIC, picked?.source)
    }

    @Test
    fun `credit-only lyrics are rejected so fallback providers can answer`() {
        val creditsOnly = listOf(
            LyricLine(0L, "作词 : Max Martin"),
            LyricLine(1_000L, "作曲 : Taylor Swift"),
            LyricLine(2_000L, "Produced by: Jack Antonoff"),
            LyricLine(3_000L, "© 2026 Republic Records"),
        )
        assertEquals(null, LyricsRepository.cleanAndValidateLyrics(creditsOnly))
    }

    @Test
    fun `leading and trailing credits are stripped while sung lines with colons stay`() {
        val mixed = listOf(
            LyricLine(0L, "Written by: Someone"),
            LyricLine(1_000L, "She said: don't leave tonight"),
            LyricLine(2_000L, "Hold me in the dark"),
            LyricLine(3_000L, "Mixed by: Engineer"),
        )
        val cleaned = LyricsRepository.cleanAndValidateLyrics(mixed)
        assertEquals(listOf("She said: don't leave tonight", "Hold me in the dark"), cleaned?.map { it.text })
    }

    @Test
    fun `qq style title header and credits block are stripped`() {
        val lines = listOf(
            LyricLine(0L, "Side To Side - Ariana Grande (爱莉安娜·格兰德)/Nicki Minaj"),
            LyricLine(1_000L, "Lyrics by： Max Martin/Onika Maraj/Savan Kotecha/Ariana Grande/Alexander Kronlund/Ilya"),
            LyricLine(2_000L, "Composed by： Max Martin/Onika Maraj/Savan Kotecha/Ariana Grande/Alexander Kronlund/Ilya"),
            LyricLine(3_000L, "Produced by： Max Martin/Ilya"),
            LyricLine(10_000L, "I've been here all night Ariana"),
            LyricLine(13_000L, "I've been here all day Nicki"),
        )
        val cleaned = LyricsRepository.cleanAndValidateLyrics(lines, "Side To Side (feat. Nicki Minaj)", "Ariana Grande")
        assertEquals(
            listOf("I've been here all night Ariana", "I've been here all day Nicki"),
            cleaned?.map { it.text },
        )
    }

    @Test
    fun `title artist header without credits is stripped only when matching song`() {
        val matching = listOf(
            LyricLine(0L, "Hello - Adele"),
            LyricLine(5_000L, "Hello it's me"),
        )
        assertEquals(
            listOf("Hello it's me"),
            LyricsRepository.cleanAndValidateLyrics(matching, "Hello", "Adele")?.map { it.text },
        )
        val unrelated = listOf(
            LyricLine(0L, "Tonight - we run free"),
            LyricLine(5_000L, "Under the stars"),
        )
        assertEquals(
            listOf("Tonight - we run free", "Under the stars"),
            LyricsRepository.cleanAndValidateLyrics(unrelated, "Different Song", "Other Artist")?.map { it.text },
        )
    }

    @Test
    fun `mixed english and non-latin song reports non-latin letters`() {
        val lines = List(8) { i -> LyricLine(i * 1_000L, "English opening line $i") } +
            LyricLine(9_000L, "사랑해 너를")
        assertEquals(true, LyricsTranslation.hasNonLatinLetters(lines))
    }
}
