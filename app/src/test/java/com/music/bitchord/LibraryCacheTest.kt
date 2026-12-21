package com.music.bitchord

import com.music.bitchord.data.LibraryCache
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.LibraryPage
import com.music.bitchord.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LibraryCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        LibraryCache.initForTesting(tempFolder.newFolder("library_cache"))
    }

    private fun sampleLibraryPage(): LibraryPage = LibraryPage(
        likedSongs = listOf(
            Song(
                videoId = "liked1",
                title = "Liked One",
                artist = "Artist A",
                thumbnailUrl = "https://img.example/liked1.jpg",
                durationText = "3:20",
            ),
        ),
        librarySongs = listOf(
            Song(
                videoId = "lib1",
                title = "Library Track",
                artist = "Artist B",
                thumbnailUrl = "https://img.example/lib1.jpg",
                durationText = "2:55",
            ),
        ),
        shelves = listOf(
            HomeShelf(
                title = "Playlists",
                items = listOf(
                    ShelfItem(
                        title = "Chill Mix",
                        subtitle = "Playlist",
                        thumbnailUrl = "https://img.example/pl1.jpg",
                        videoId = null,
                        browseId = "VLPL1",
                    ),
                ),
            ),
        ),
    )

    @Test
    fun `put and get persist across memory clear and enforce fresh window`() {
        val scope = "acct1:prof1"
        val page = sampleLibraryPage()
        val t0 = 2_000_000L

        LibraryCache.put(scope, page, dirty = false, nowMs = t0)
        val fromMem = LibraryCache.get(scope)
        assertNotNull(fromMem)
        assertTrue(LibraryCache.isFresh(fromMem!!, nowMs = t0 + 10_000L))
        assertFalse(LibraryCache.isFresh(fromMem, nowMs = t0 + LibraryCache.FRESH_WINDOW_MS + 1L))

        LibraryCache.flushForTesting()
        val dir = tempFolder.root.listFiles()!!.first()
        LibraryCache.initForTesting(dir)

        val fromDisk = LibraryCache.get(scope)
        assertNotNull(fromDisk)
        assertEquals(listOf("liked1"), fromDisk?.page?.likedSongs?.map { it.videoId })
        assertEquals(listOf("lib1"), fromDisk?.page?.librarySongs?.map { it.videoId })
        assertEquals(listOf("VLPL1"), fromDisk?.page?.shelves?.flatMap { it.items }?.mapNotNull { it.browseId })
    }

    @Test
    fun `markDirty invalidates freshness while preserving cached page for instant render`() {
        val scope = "acct1:prof1"
        val page = sampleLibraryPage()
        val t0 = 5_000_000L

        LibraryCache.put(scope, page, dirty = false, nowMs = t0)
        assertTrue(LibraryCache.isFresh(LibraryCache.get(scope)!!, nowMs = t0 + 1_000L))

        LibraryCache.markDirty(scope)
        val dirtyEntry = LibraryCache.get(scope)
        assertNotNull(dirtyEntry)
        assertFalse(LibraryCache.isFresh(dirtyEntry!!, nowMs = t0 + 1_000L))
    }

    @Test
    fun `clearAccount removes only matching account scopes without prefix collision`() {
        val page = sampleLibraryPage()
        LibraryCache.put("acct:p1", page)
        LibraryCache.put("acct-other:p1", page)

        LibraryCache.clearAccount("acct")
        assertNull(LibraryCache.get("acct:p1"))
        assertNotNull(LibraryCache.get("acct-other:p1"))
    }

    @Test
    fun `likedIds persist across memory clear, survive shelf updates, and honor removeLikedId`() {
        val scope = "acct1:prof1"
        val page = sampleLibraryPage()
        LibraryCache.put(scope, page, dirty = false)
        LibraryCache.addLikedIds(scope, setOf("liked2", "liked3"))

        // Updating shelves without passing likedIds preserves synced IDs.
        LibraryCache.put(scope, page.copy(shelves = emptyList()), dirty = true)
        assertEquals(setOf("liked1", "liked2", "liked3"), LibraryCache.get(scope)?.likedIds)

        LibraryCache.removeLikedId(scope, "liked2")
        LibraryCache.removeLikedId(scope, "liked1")
        LibraryCache.flushForTesting()

        val dir = tempFolder.root.listFiles()!!.first()
        LibraryCache.initForTesting(dir)
        val reloaded = LibraryCache.get(scope)
        assertNotNull(reloaded)
        assertEquals(setOf("liked3"), reloaded?.likedIds)
        assertTrue(reloaded?.page?.likedSongs.orEmpty().isEmpty())
    }
}
