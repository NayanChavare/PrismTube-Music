package com.music.bitchord

import com.music.bitchord.data.LocalPlaylistArtworkStore
import com.music.bitchord.data.OfflinePlaylists
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalPlaylistArtworkEligibilityTest {

    @Test
    fun `custom artwork is restricted to non-liked local and offline playlists`() {
        assertTrue(LocalPlaylistArtworkStore.isEligible("local:offline:p123"))
        assertTrue(LocalPlaylistArtworkStore.isEligible("local:playlist:sp_local_123"))

        assertFalse(LocalPlaylistArtworkStore.isEligible(OfflinePlaylists.PREFIX + OfflinePlaylists.LIKED_ID))
        assertFalse(LocalPlaylistArtworkStore.isEligible("VLPL123456789"))
        assertFalse(LocalPlaylistArtworkStore.isEligible("MPREb_123"))
        assertFalse(LocalPlaylistArtworkStore.isEligible("local:downloads"))
        assertFalse(LocalPlaylistArtworkStore.isEligible("local:all"))
        assertFalse(LocalPlaylistArtworkStore.isEligible(null))
        assertFalse(LocalPlaylistArtworkStore.isEligible(""))
    }
}
