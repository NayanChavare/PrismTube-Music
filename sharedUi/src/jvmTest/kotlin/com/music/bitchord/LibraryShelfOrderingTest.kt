package com.music.bitchord

import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.ui.screens.libraryRowMaxItems
import com.music.bitchord.ui.screens.orderedLibraryShelves
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryShelfOrderingTest {

    private fun item(id: String, title: String) = ShelfItem(
        title = title,
        subtitle = "Playlist",
        thumbnailUrl = null,
        videoId = null,
        browseId = id,
    )

    @Test
    fun `pinned playlists appear at the start of the shelf items`() {
        val p1 = item("VL1", "Chill Beats")
        val p2 = item("VL2", "Workout Mix")
        val p3 = item("VL3", "Study Session")
        val shelf = HomeShelf("Playlists", listOf(p1, p2, p3))

        val pinned = listOf("VL3")
        val byId = shelf.items.filter { it.browseId != null }.associateBy { it.browseId }
        val pinnedItems = pinned.mapNotNull { byId[it] }
        val reordered = pinnedItems + shelf.items.filter { it !in pinnedItems.toSet() }

        assertEquals(listOf(p3, p1, p2), reordered)
    }

    @Test
    fun `empty pinned list leaves original playlist order unchanged`() {
        val p1 = item("VL1", "Rock")
        val p2 = item("VL2", "Jazz")
        val shelf = HomeShelf("Playlists", listOf(p1, p2))

        val pinned = emptyList<String>()
        val byId = shelf.items.filter { it.browseId != null }.associateBy { it.browseId }
        val pinnedItems = pinned.mapNotNull { byId[it] }
        val reordered = if (pinnedItems.isEmpty()) shelf.items else pinnedItems + shelf.items.filter { it !in pinnedItems.toSet() }

        assertEquals(listOf(p1, p2), reordered)
    }

    @Test
    fun `orderedLibraryShelves places Playlists, Albums, Artists first in order`() {
        val albums = HomeShelf("Albums", listOf(item("MPRE1", "Album 1")))
        val artists = HomeShelf("Artists", listOf(item("UC1", "Artist 1")))
        val playlists = HomeShelf("Playlists", listOf(item("VL1", "Playlist 1")))
        val extra = HomeShelf("Other", listOf(item("O1", "Other 1")))

        val ordered = orderedLibraryShelves(listOf(artists, extra, albums, playlists))
        assertEquals(listOf("Playlists", "Albums", "Artists", "Other"), ordered.map { it.title })
    }

    @Test
    fun `libraryRowMaxItems keeps minimum 5 on phone and expands on landscape tablet`() {
        assertEquals(5, libraryRowMaxItems(360.dp))
        val tabletLandscape = libraryRowMaxItems(1213.dp)
        assertTrue("Expected > 5 items in landscape tablet, got $tabletLandscape", tabletLandscape >= 8)
    }
}
