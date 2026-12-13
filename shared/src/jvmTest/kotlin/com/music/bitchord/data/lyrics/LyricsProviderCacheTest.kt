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
    fun `synced provider preference orders cached track, artist, and global sticky provider first`() {
        val providerJson = """
            {
              "preferred": "KUGOU",
              "artists": {
                "ariana grande": "BETTER_LYRICS"
              },
              "tracks": {
                "petalVid": "YOUTUBE_MUSIC"
              }
            }
        """.trimIndent()
        LyricsRepository.importProviderCache(providerJson = providerJson, lyricsCacheJson = null)

        val defaultOrder = listOf(
            LyricsSource.LRC_RED,
            LyricsSource.BETTER_LYRICS,
            LyricsSource.KUGOU,
            LyricsSource.YOUTUBE_MUSIC,
        )

        val byTrack = LyricsRepository.orderForLookup(defaultOrder, "petalVid", "Petal", "Ariana Grande")
        assertEquals(LyricsSource.YOUTUBE_MUSIC, byTrack.first())

        val byArtist = LyricsRepository.orderForLookup(defaultOrder, "otherVid", "Other", "Ariana Grande")
        assertEquals(LyricsSource.BETTER_LYRICS, byArtist.first())

        val byPreferred = LyricsRepository.orderForLookup(defaultOrder, "newVid", "Track", "New Artist")
        assertEquals(LyricsSource.KUGOU, byPreferred.first())
    }

    @Test
    fun `provider cache and cached lyrics round-trip through export and import`() {
        val providerJson = """{"preferred":"LRCLIB","artists":{"billie eilish":"KUGOU"},"tracks":{"v1":"UNISON"}}"""
        val lyricsJson = """{"entries":[{"key":"v1","source":"UNISON","lines":[{"timeMs":500,"text":"line 1"}],"savedAtMs":42}]}"""

        LyricsRepository.importProviderCache(providerJson, lyricsJson)
        val exportedProvider = LyricsRepository.exportProviderCacheJson()
        val exportedLyrics = LyricsRepository.exportCachedLyricsJson()

        LyricsRepository.clearSyncedCache()
        LyricsRepository.importProviderCache(exportedProvider, exportedLyrics)

        val ordered = LyricsRepository.orderForLookup(
            listOf(LyricsSource.LRC_RED, LyricsSource.LRCLIB, LyricsSource.KUGOU, LyricsSource.UNISON),
            videoId = "v1",
            title = "T",
            artist = "Billie Eilish",
        )
        assertEquals(LyricsSource.UNISON, ordered.first())

        val artistOrdered = LyricsRepository.orderForLookup(
            listOf(LyricsSource.LRC_RED, LyricsSource.LRCLIB, LyricsSource.KUGOU, LyricsSource.UNISON),
            videoId = "v2",
            title = "Other",
            artist = "Billie Eilish",
        )
        assertEquals(LyricsSource.KUGOU, artistOrdered.first())
    }
}
