package com.music.bitchord.data.lyrics

import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LyricsProviderCacheTest {

    @BeforeTest
    @AfterTest
    fun resetRepositoryState() {
        LyricsRepository.clearSyncedCache()
    }

    @Test
    fun `persisted cache hit returns lyrics immediately without calling any remote provider`() = runBlocking {
        val cacheJson = """
            {
              "version": 5,
              "entries": [
                {
                  "key": "vid123",
                  "source": "LRCLIB",
                  "lines": [
                    { "timeMs": 1200, "text": "hello world" }
                  ],
                  "savedAtMs": 1000
                }
              ]
            }
        """.trimIndent()
        LyricsRepository.importProviderCache(providerJson = null, lyricsCacheJson = cacheJson)

        val started = mutableListOf<LyricsSource>()
        val result = LyricsRepository.lyrics(
            videoId = "vid123",
            title = "Song",
            artist = "Artist",
            durationMs = 180_000L,
            album = null,
            sources = setOf(LyricsSource.LRC_RED, LyricsSource.LRCLIB),
            order = listOf(LyricsSource.LRC_RED, LyricsSource.LRCLIB),
            prioritizeSyllableSync = false,
            onSourceStarted = { started += it },
        )

        assertNotNull(result)
        assertEquals(LyricsSource.LRCLIB, result.source)
        assertEquals("hello world", result.lines.single().text)
        assertTrue(started.isEmpty(), "Expected cached lookup not to start remote providers, but started=$started")
    }

    @Test
    fun `synced provider preference puts Apple word-synced tier ahead of fallback sticky cache`() {
        val providerJson = """
            {
              "version": 5,
              "preferredApple": "BETTER_LYRICS",
              "appleArtists": {
                "ariana grande": "BETTER_LYRICS_PORTATO"
              },
              "preferredFallback": "KUGOU",
              "fallbackArtists": {
                "some artist": "LRCLIB"
              },
              "tracks": {
                "petalVid": "YOUTUBE_MUSIC"
              }
            }
        """.trimIndent()
        LyricsRepository.importProviderCache(providerJson = providerJson, lyricsCacheJson = null)

        val defaultOrder = listOf(
            LyricsSource.LRC_RED,
            LyricsSource.BINI_LYRICS,
            LyricsSource.BETTER_LYRICS,
            LyricsSource.BETTER_LYRICS_PORTATO,
            LyricsSource.KUGOU,
            LyricsSource.LRCLIB,
            LyricsSource.YOUTUBE_MUSIC,
        )

        // Exact track cache is resolved by trackStickySource so known non-Apple tracks short-circuit in runLookup.
        assertEquals(
            LyricsSource.YOUTUBE_MUSIC,
            LyricsRepository.trackStickySource(defaultOrder, "petalVid", "Petal", "Ariana Grande"),
        )
        // Within orderForLookup, the Apple word-synced tier still stays ahead of the fallback tier,
        // and fallback sticky puts YOUTUBE_MUSIC first inside the fallback tier.
        val byTrack = LyricsRepository.orderForLookup(defaultOrder, "petalVid", "Petal", "Ariana Grande")
        assertEquals(LyricsSource.YOUTUBE_MUSIC, byTrack.first { !it.wordSynced })

        // Known artist in Apple tier uses Apple artist sticky first.
        val byAppleArtist = LyricsRepository.orderForLookup(defaultOrder, "otherVid", "Other", "Ariana Grande")
        assertEquals(LyricsSource.BETTER_LYRICS_PORTATO, byAppleArtist.first())

        // Even when artist has a fallback sticky (LRCLIB), Apple tier runs before all fallback providers.
        val appleBeforeFallbackArtist = LyricsRepository.orderForLookup(defaultOrder, "newVid", "Track", "Some Artist")
        assertEquals(LyricsSource.BETTER_LYRICS, appleBeforeFallbackArtist.first())
        val firstFallbackIdx = appleBeforeFallbackArtist.indexOfFirst { it == LyricsSource.LRCLIB }
        val lastAppleIdx = appleBeforeFallbackArtist.indexOfLast {
            it in setOf(
                LyricsSource.LRC_RED,
                LyricsSource.BINI_LYRICS,
                LyricsSource.BETTER_LYRICS,
                LyricsSource.BETTER_LYRICS_PORTATO,
            )
        }
        assertTrue(lastAppleIdx < firstFallbackIdx, "Expected entire Apple tier before fallback LRCLIB: $appleBeforeFallbackArtist")

        // Fallback artist sticky still leads the fallback tier (ahead of global fallback KUGOU).
        assertTrue(
            appleBeforeFallbackArtist.indexOf(LyricsSource.LRCLIB) <
                appleBeforeFallbackArtist.indexOf(LyricsSource.KUGOU),
        )
    }

    @Test
    fun `default Apple order prioritizes BETTER_LYRICS ahead of LRC_RED and BINI_LYRICS`() {
        val providerJson = """{"version":5,"preferredFallback":"YOUTUBE_MUSIC"}"""
        LyricsRepository.importProviderCache(providerJson = providerJson, lyricsCacheJson = null)

        val defaultOrder = listOf(
            LyricsSource.LRC_RED,
            LyricsSource.BINI_LYRICS,
            LyricsSource.BETTER_LYRICS,
            LyricsSource.BETTER_LYRICS_PORTATO,
            LyricsSource.LRCLIB,
            LyricsSource.YOUTUBE_MUSIC,
        )

        val ordered = LyricsRepository.orderForLookup(defaultOrder, "freshVid", "Fresh Track", "Fresh Artist")
        assertEquals(LyricsSource.BETTER_LYRICS, ordered.first())
        assertTrue(ordered.indexOf(LyricsSource.BETTER_LYRICS) < ordered.indexOf(LyricsSource.LRC_RED))
        assertTrue(ordered.indexOf(LyricsSource.BETTER_LYRICS_PORTATO) < ordered.indexOf(LyricsSource.BINI_LYRICS))
        assertTrue(ordered.indexOf(LyricsSource.BINI_LYRICS) < ordered.indexOf(LyricsSource.YOUTUBE_MUSIC))
    }

    @Test
    fun `legacy version 1 cache payloads are discarded on import so Apple timing can be re-evaluated`() {
        val legacyProviderJson = """{"preferred":"YOUTUBE_MUSIC","artists":{"billie eilish":"KUGOU"},"tracks":{"v1":"YOUTUBE_MUSIC"}}"""
        val legacyLyricsJson = """{"entries":[{"key":"v1","source":"YOUTUBE_MUSIC","lines":[{"timeMs":500,"text":"line 1"}],"savedAtMs":42}]}"""

        LyricsRepository.importProviderCache(legacyProviderJson, legacyLyricsJson)

        val ordered = LyricsRepository.orderForLookup(
            listOf(LyricsSource.LRC_RED, LyricsSource.BETTER_LYRICS, LyricsSource.YOUTUBE_MUSIC),
            videoId = "v1",
            title = "THE GREATEST",
            artist = "Billie Eilish",
        )
        assertEquals(LyricsSource.BETTER_LYRICS, ordered.first())
    }

    @Test
    fun `pre-v5 persisted lyrics cache payloads are discarded on import`() {
        val oldProviderJson = """{"version":4,"tracks":{"Q3TWR-Rs4A8":"KUGOU"}}"""
        val oldCacheJson = """
            {
              "version": 4,
              "entries": [
                {
                  "key": "Q3TWR-Rs4A8",
                  "source": "KUGOU",
                  "lines": [
                    { "timeMs": 860, "text": "머릿속 스위치를" }
                  ],
                  "savedAtMs": 1000
                }
              ]
            }
        """.trimIndent()
        LyricsRepository.importProviderCache(providerJson = oldProviderJson, lyricsCacheJson = oldCacheJson)

        val seq = listOf(LyricsSource.LRC_RED, LyricsSource.KUGOU)
        assertEquals(
            null,
            LyricsRepository.trackStickySource(seq, "Q3TWR-Rs4A8", "Noise Cancelling Headphones (Calm Version)", "Sylvia Daley"),
        )
        val exported = LyricsRepository.exportCachedLyricsJson()
        assertTrue("Q3TWR-Rs4A8" !in exported && "머릿속" !in exported)
    }

    @Test
    fun `provider cache and cached lyrics round-trip through export and import`() {
        val providerJson = """
            {
              "version": 5,
              "preferredApple": "BETTER_LYRICS",
              "appleArtists": { "billie eilish": "BETTER_LYRICS_PORTATO" },
              "preferredFallback": "LRCLIB",
              "fallbackArtists": { "other artist": "KUGOU" },
              "tracks": { "v1": "UNISON" }
            }
        """.trimIndent()
        val lyricsJson = """{"version":5,"entries":[{"key":"v1","source":"UNISON","lines":[{"timeMs":500,"text":"line 1"}],"savedAtMs":42}]}"""

        LyricsRepository.importProviderCache(providerJson, lyricsJson)
        val exportedProvider = LyricsRepository.exportProviderCacheJson()
        val exportedLyrics = LyricsRepository.exportCachedLyricsJson()

        LyricsRepository.clearSyncedCache()
        LyricsRepository.importProviderCache(exportedProvider, exportedLyrics)

        val seq = listOf(LyricsSource.LRC_RED, LyricsSource.BETTER_LYRICS, LyricsSource.BETTER_LYRICS_PORTATO, LyricsSource.LRCLIB, LyricsSource.KUGOU, LyricsSource.UNISON)
        assertEquals(
            LyricsSource.UNISON,
            LyricsRepository.trackStickySource(seq, videoId = "v1", title = "T", artist = "Billie Eilish"),
        )
        val ordered = LyricsRepository.orderForLookup(seq, videoId = "v1", title = "T", artist = "Billie Eilish")
        assertEquals(LyricsSource.UNISON, ordered.first())

        val artistOrdered = LyricsRepository.orderForLookup(
            listOf(LyricsSource.LRC_RED, LyricsSource.BETTER_LYRICS, LyricsSource.BETTER_LYRICS_PORTATO, LyricsSource.LRCLIB, LyricsSource.KUGOU, LyricsSource.UNISON),
            videoId = "v2",
            title = "Other",
            artist = "Billie Eilish",
        )
        assertEquals(LyricsSource.BETTER_LYRICS_PORTATO, artistOrdered.first())
    }

    @Test
    fun `cached track url and isrc survive provider cache round-trip`() {
        val providerJson = """
            {
              "version": 5,
              "preferredApple": "LRC_RED",
              "tracks": { "vidUrl": "LRC_RED" },
              "trackUrls": { "vidUrl": "https://lrc.red/s/USUM72600001.ttml" },
              "trackIsrcs": { "vidUrl": "USUM72600001" }
            }
        """.trimIndent()
        LyricsRepository.importProviderCache(providerJson = providerJson, lyricsCacheJson = null)
        val exported = LyricsRepository.exportProviderCacheJson()
        LyricsRepository.clearSyncedCache()
        LyricsRepository.importProviderCache(providerJson = exported, lyricsCacheJson = null)

        assertEquals(
            "https://lrc.red/s/USUM72600001.ttml",
            LyricsRepository.persistedUrlFor("vidUrl", "Track", "Artist"),
        )
        assertEquals(
            "USUM72600001",
            LyricsRepository.persistedIsrcFor("vidUrl", "Track", "Artist"),
        )
    }

    @Test
    fun `pick notifies candidate callback for line-synced hits even when word-synced search continues`() = runBlocking {
        val seen = mutableListOf<LyricsRepository.Result>()
        val result = LyricsRepository.pick(
            racing = listOf(
                LyricsSource.UNISON to suspend { LyricsRepository.Result(LyricsSource.UNISON, listOf(LyricLine(500L, "line"))) },
                LyricsSource.LRC_RED to suspend { null },
            ),
            prioritizeSyllableSync = true,
            onCandidate = { seen += it },
        )
        assertNotNull(result)
        assertEquals(1, seen.size)
        assertEquals(LyricsSource.UNISON, seen.single().source)
    }
}
