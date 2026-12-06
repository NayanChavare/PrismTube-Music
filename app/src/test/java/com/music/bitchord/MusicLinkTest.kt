package com.music.bitchord

import com.music.bitchord.playback.LinkRequest
import com.music.bitchord.playback.MusicLink
import com.music.bitchord.playback.MusicTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MusicLinkTest {

    @Test
    fun `parses official YouTube Music web links`() {
        assertEquals(
            LinkRequest.Track("dQw4w9WgXcQ"),
            MusicLink.parseUrlString("https://music.youtube.com/watch?v=dQw4w9WgXcQ&list=RDAMVMdQw4w9WgXcQ"),
        )
        assertEquals(
            LinkRequest.Page("VLOLAK5uy_k123456"),
            MusicLink.parseUrlString("https://music.youtube.com/playlist?list=OLAK5uy_k123456"),
        )
        assertEquals(
            LinkRequest.Page("VLPLabcdef"),
            MusicLink.parseUrlString("https://music.youtube.com/watch?list=PLabcdef"),
        )
        assertEquals(
            LinkRequest.Page("MPREb_xyz"),
            MusicLink.parseUrlString("https://music.youtube.com/browse/MPREb_xyz"),
        )
        assertEquals(
            LinkRequest.Page("UC12345"),
            MusicLink.parseUrlString("https://music.youtube.com/channel/UC12345"),
        )
        assertEquals(
            LinkRequest.Page("VLPLpod99"),
            MusicLink.parseUrlString("https://music.youtube.com/podcast/MPSP123?list=PLpod99"),
        )
        assertEquals(
            LinkRequest.Track("epVideo1"),
            MusicLink.parseUrlString("https://music.youtube.com/episode/epVideo1"),
        )
        assertEquals(
            LinkRequest.Search("daft punk", play = false),
            MusicLink.parseUrlString("https://music.youtube.com/search?q=daft%20punk"),
        )
        assertEquals(
            LinkRequest.Tab(MusicTab.EXPLORE),
            MusicLink.parseUrlString("https://music.youtube.com/explore"),
        )
        assertEquals(
            LinkRequest.Tab(MusicTab.LIBRARY),
            MusicLink.parseUrlString("https://music.youtube.com/library"),
        )
        assertEquals(
            LinkRequest.Tab(MusicTab.HISTORY),
            MusicLink.parseUrlString("https://music.youtube.com/history"),
        )
    }

    @Test
    fun `parses official vnd youtube music scheme links`() {
        assertEquals(
            LinkRequest.Track("abc123"),
            MusicLink.parseUrlString("vnd.youtube.music://music.youtube.com/watch?v=abc123"),
        )
        assertEquals(
            LinkRequest.Track("abc123"),
            MusicLink.parseUrlString("vnd.youtube.music://watch?v=abc123"),
        )
        assertEquals(
            LinkRequest.Page("VLPL789"),
            MusicLink.parseUrlString("vnd.youtube.music://playlist?list=PL789"),
        )
        assertEquals(
            LinkRequest.Tab(MusicTab.HOME),
            MusicLink.parseUrlString("vnd.youtube.music.launch://"),
        )
    }

    @Test
    fun `rejects non-YouTube-Music links like youtube com and youtu be`() {
        assertNull(MusicLink.parseUrlString("https://youtu.be/dQw4w9WgXcQ"))
        assertNull(MusicLink.parseUrlString("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertNull(MusicLink.parseUrlString("https://m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertNull(MusicLink.parseUrlString("https://youtube.com/shorts/abc123"))
        assertNull(MusicLink.parseUrlString("https://example.com/watch?v=dQw4w9WgXcQ"))
    }

    @Test
    fun `extracts clean url from share sheet text`() {
        val shared = "Listen to this track: https://music.youtube.com/watch?v=dQw4w9WgXcQ!"
        assertEquals(
            "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
            MusicLink.firstUrl(shared),
        )
    }
}
