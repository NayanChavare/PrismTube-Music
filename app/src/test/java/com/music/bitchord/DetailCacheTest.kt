package com.music.bitchord

import com.music.bitchord.data.DetailCache
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.DetailPage
import com.music.bitchord.data.model.LibraryState
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.UiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DetailCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        DetailCache.initForTesting(tempFolder.newFolder("detail_cache"))
    }

    private fun sampleSong(id: String, setVideoId: String? = "sv_$id"): Song = Song(
        videoId = id,
        title = "Track $id",
        artist = "Artist $id",
        thumbnailUrl = "https://img.example/$id.jpg",
        durationText = "3:10",
        setVideoId = setVideoId,
    )

    private fun samplePage(
        browseId: String = "VLPL123",
        songs: List<Song> = listOf(sampleSong("a"), sampleSong("b")),
        saved: Boolean = true,
    ): DetailPage = DetailPage(
        browseId = browseId,
        title = "My Playlist",
        subtitle = "2 songs",
        thumbnailUrl = "https://img.example/cover.jpg",
        songs = UiState.Success(songs),
        type = BrowseType.PLAYLIST,
        library = LibraryState("PL123", saved),
    )

    @Test
    fun `firstPageFingerprint changes when order, entries, or header change`() {
        val p1 = samplePage()
        val fp1 = DetailCache.firstPageFingerprint(p1)
        val fpSame = DetailCache.firstPageFingerprint(samplePage())
        assertEquals(fp1, fpSame)

        val reordered = samplePage(songs = listOf(sampleSong("b"), sampleSong("a")))
        assertNotEquals(fp1, DetailCache.firstPageFingerprint(reordered))

        val unsaved = samplePage(saved = false)
        assertNotEquals(fp1, DetailCache.firstPageFingerprint(unsaved))
    }

    @Test
    fun `mergeContinuationSongs preserves duplicate videoIds with distinct setVideoIds and deduplicates repeats`() {
        val existing = listOf(
            sampleSong("a", setVideoId = "sv_1"),
            sampleSong("b", setVideoId = "sv_2"),
        )
        val incoming = listOf(
            sampleSong("b", setVideoId = "sv_2"),
            sampleSong("a", setVideoId = "sv_3"),
            sampleSong("c", setVideoId = "sv_4"),
        )
        val merged = DetailCache.mergeContinuationSongs(existing, incoming)
        assertEquals(listOf("sv_1", "sv_2", "sv_3", "sv_4"), merged.map { it.setVideoId })
    }

    @Test
    fun `put and get persist across memory eviction and enforce fresh window`() {
        val scope = "acct1:prof1"
        val page = samplePage()
        val fp = DetailCache.firstPageFingerprint(page)
        val t0 = 1_000_000L

        DetailCache.put(scope, page, fp, isComplete = true, owned = true, nowMs = t0)
        val fromMem = DetailCache.get(scope, page.browseId)
        assertNotNull(fromMem)
        assertTrue(DetailCache.isFresh(fromMem!!, nowMs = t0 + 10_000L))
        assertFalse(DetailCache.isFresh(fromMem, nowMs = t0 + DetailCache.FRESH_WINDOW_MS + 1L))

        // Wait for async disk persistence, then re-initialize memory cache to verify disk restore.
        DetailCache.flushForTesting()
        val dir = tempFolder.root.listFiles()!!.first()
        DetailCache.initForTesting(dir)
        val fromDisk = DetailCache.get(scope, page.browseId)
        assertNotNull(fromDisk)
        assertEquals(fp, fromDisk?.firstPageFingerprint)
        assertEquals(true, fromDisk?.owned)
        assertEquals(listOf("a", "b"), (fromDisk?.page?.songs as UiState.Success).data.map { it.videoId })
    }

    @Test
    fun `clearAccount removes only matching account scopes without prefix collision`() {
        val pageA = samplePage("VL1")
        val pageB = samplePage("VL2")
        DetailCache.put("acct:p1", pageA, "fp1", isComplete = true, owned = true)
        DetailCache.put("acct-other:p1", pageB, "fp2", isComplete = true, owned = true)

        DetailCache.clearAccount("acct")
        assertNull(DetailCache.get("acct:p1", "VL1"))
        assertNotNull(DetailCache.get("acct-other:p1", "VL2"))
    }
}
