package com.music.bitchord.data.lyrics

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LyricsProviderMatchingTest {

    @Test
    fun `KuGou filters out different-artist songs within duration window`() {
        val songSearchJson = """
            {
              "status": 1,
              "data": {
                "info": [
                  {
                    "hash": "b48652fc4b7025687ea1773f3355f481",
                    "duration": 188,
                    "songname": "Noise Cancelling Headphones (Calm Version)",
                    "singername": "Sylvia Daley",
                    "filename": "Sylvia Daley - Noise Cancelling Headphones (Calm Version)"
                  },
                  {
                    "hash": "384fe5e98960f3e7b0c8f9ea7da994b4",
                    "duration": 192,
                    "songname": "Noise Cancelling",
                    "singername": "새벽공방 (SBGB)",
                    "filename": "새벽공방 (SBGB) - Noise Cancelling"
                  },
                  {
                    "hash": "f87100a49dafd28c518d037261614860",
                    "duration": 194,
                    "songname": "Noise Cancelling",
                    "singername": "AKIRA",
                    "filename": "AKIRA - Noise Cancelling"
                  },
                  {
                    "hash": "dbe6750903bdfc4f863a0d080b083370",
                    "duration": 181,
                    "songname": "Noise Cancelling",
                    "singername": "쿠키플리",
                    "filename": "쿠키플리 - Noise Cancelling"
                  }
                ]
              }
            }
        """.trimIndent()

        val hashes = KuGou.filterSongHashes(
            body = songSearchJson,
            title = "Noise Cancelling Headphones (Calm Version)",
            artist = "Sylvia Daley",
            seconds = 188,
        )
        assertEquals(listOf("b48652fc4b7025687ea1773f3355f481"), hashes)
    }

    @Test
    fun `KuGou supports CJK parenthetical aliases and multi-artist credits`() {
        val songSearchJson = """
            {
              "data": {
                "info": [
                  {
                    "hash": "hash1",
                    "duration": 210,
                    "songname": "Dracula",
                    "singername": "Billie Eilish、Khalid"
                  },
                  {
                    "hash": "hash2",
                    "duration": 211,
                    "songname": "Eternal Sunshine",
                    "singername": "Ariana Grande (爱莉安娜·格兰德)"
                  }
                ]
              }
            }
        """.trimIndent()

        assertEquals(listOf("hash1"), KuGou.filterSongHashes(songSearchJson, "Dracula", "Billie Eilish", 210))
        assertEquals(listOf("hash2"), KuGou.filterSongHashes(songSearchJson, "Eternal Sunshine", "Ariana Grande", 211))
    }

    @Test
    fun `KuGou rejects wrong-song lyric candidates even on hash lookup`() {
        val candidatesJson = """
            {
              "candidates": [
                {
                  "id": "19525574",
                  "accesskey": "KEY1",
                  "song": "The Seasons Op. 37b: June - Barcarole",
                  "singer": "arkady sevidov",
                  "duration": 320317
                },
                {
                  "id": "393334904",
                  "accesskey": "KEY2",
                  "song": "Noise Cancelling Headphones (Calm Version)",
                  "singer": "Sylvia Daley",
                  "duration": 188200
                }
              ]
            }
        """.trimIndent()

        assertEquals(
            "393334904" to "KEY2",
            KuGou.bestCandidateJson(
                candidatesJson,
                title = "Noise Cancelling Headphones (Calm Version)",
                artist = "Sylvia Daley",
                seconds = 188,
                allowBlankMetadata = true,
            ),
        )
        assertNull(
            KuGou.bestCandidateJson(
                """{"candidates":[{"id":"1","accesskey":"K"}]}""",
                title = "Noise Cancelling Headphones",
                artist = "Sylvia Daley",
                seconds = 188,
                allowBlankMetadata = false,
            ),
        )
        assertEquals(
            "1" to "K",
            KuGou.bestCandidateJson(
                """{"candidates":[{"id":"1","accesskey":"K"}]}""",
                title = "Noise Cancelling Headphones",
                artist = "Sylvia Daley",
                seconds = 188,
                allowBlankMetadata = true,
            ),
        )
    }

    @Test
    fun `LrcLib search rejects cross-artist and far-duration hits`() {
        val searchJson = """
            [
              {
                "trackName": "Noise Cancelling",
                "artistName": "새벽공방 SBGB",
                "duration": 192.0,
                "syncedLyrics": "[00:00.51] 머릿속 스위치를"
              },
              {
                "trackName": "Noise Cancelling Headphones (Calm Version)",
                "artistName": "Sylvia Daley",
                "duration": 260.0,
                "syncedLyrics": "[00:01.00] far drift"
              }
            ]
        """.trimIndent()

        assertNull(
            LrcLib.bestSearchHitFromJson(
                searchJson,
                title = "Noise Cancelling Headphones (Calm Version)",
                artist = "Sylvia Daley",
                seconds = 188,
            ),
        )

        val validJson = """
            [
              {
                "trackName": "Noise Cancelling",
                "artistName": "SBGB",
                "duration": 188.5,
                "syncedLyrics": "[00:00.51] wrong artist closer duration"
              },
              {
                "trackName": "Noise Cancelling Headphones (Calm Version)",
                "artistName": "Sylvia Daley",
                "duration": 190.0,
                "syncedLyrics": "[00:02.44] This train's overwhelming"
              }
            ]
        """.trimIndent()

        assertEquals(
            "[00:02.44] This train's overwhelming",
            LrcLib.bestSearchHitFromJson(
                validJson,
                title = "Noise Cancelling Headphones (Calm Version)",
                artist = "Sylvia Daley",
                seconds = 188,
            ),
        )
    }

    @Test
    fun `Unison rejects response whose song or artist disagrees with query`() {
        val wrongArtistJson = """
            {
              "success": true,
              "data": {
                "song": "Noise Cancelling",
                "artist": "SBGB",
                "lyrics": "[00:00.51] 머릿속 스위치를",
                "format": "lrc",
                "syncType": "linesync"
              }
            }
        """.trimIndent()
        assertNull(Unison.matchedEntry(wrongArtistJson, "Noise Cancelling Headphones (Calm Version)", "Sylvia Daley"))

        val rightJson = """
            {
              "success": true,
              "data": {
                "song": "golden hour",
                "artist": "JVKE",
                "lyrics": "[00:15.46] It was just two lovers",
                "format": "lrc",
                "syncType": "linesync"
              }
            }
        """.trimIndent()
        assertNotNull(Unison.matchedEntry(rightJson, "golden hour", "JVKE"))
    }

    @Test
    fun `Genius bestMatch requires artist agreement when target artist is known`() {
        fun hit(title: String, artist: String, url: String) = JsonObject(
            mapOf(
                "title" to JsonPrimitive(title),
                "artist_names" to JsonPrimitive(artist),
                "url" to JsonPrimitive(url),
                "path" to JsonPrimitive("/lyrics"),
            ),
        )

        val wrongArtistOnly = listOf(
            hit("Noise Cancelling", "새벽공방 (SBGB)", "https://genius.com/sbgb"),
        )
        assertNull(Genius.bestMatch(wrongArtistOnly, "Noise Cancelling Headphones", "Sylvia Daley"))

        val mixed = listOf(
            hit("Noise Cancelling", "새벽공방 (SBGB)", "https://genius.com/sbgb"),
            hit("Noise Cancelling Headphones", "Sylvia Daley", "https://genius.com/sylvia-daley"),
        )
        val matched = Genius.bestMatch(mixed, "Noise Cancelling Headphones", "Sylvia Daley")
        assertEquals("https://genius.com/sylvia-daley", (matched?.get("url") as? JsonPrimitive)?.content)

        val reorderedArtists = listOf(
            hit("Dracula", "JENNIE & Tame Impala", "https://genius.com/dracula"),
        )
        assertNotNull(Genius.bestMatch(reorderedArtists, "Dracula", "Tame Impala, JENNIE"))
    }
}
