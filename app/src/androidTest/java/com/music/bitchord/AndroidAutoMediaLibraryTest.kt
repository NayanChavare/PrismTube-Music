package com.music.bitchord

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.MediaStore
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.music.bitchord.playback.LinkRequest
import com.music.bitchord.playback.MusicLink
import com.music.bitchord.playback.PlaybackService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class AndroidAutoMediaLibraryTest {

    private lateinit var mediaBrowser: MediaBrowser
    private val searchLatch = CountDownLatch(1)
    private val searchCount = AtomicInteger(-1)

    @Before
    fun setup() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val latch = CountDownLatch(1)
        var browserInstance: MediaBrowser? = null

        val listener = object : MediaBrowser.Listener {
            override fun onSearchResultChanged(
                browser: MediaBrowser,
                query: String,
                itemCount: Int,
                params: MediaLibraryService.LibraryParams?,
            ) {
                if (query == "Adele") {
                    searchCount.set(itemCount)
                    searchLatch.countDown()
                }
            }
        }

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val future = MediaBrowser.Builder(context, token)
                .setListener(listener)
                .buildAsync()
            future.addListener(
                {
                    browserInstance = future.get()
                    latch.countDown()
                },
                { command -> command.run() },
            )
        }

        assertTrue("MediaBrowser connection timed out", latch.await(10, TimeUnit.SECONDS))
        assertNotNull("MediaBrowser instance must not be null", browserInstance)
        mediaBrowser = browserInstance!!
    }

    @After
    fun tearDown() {
        if (::mediaBrowser.isInitialized) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                mediaBrowser.release()
            }
        }
    }

    @Test
    fun testGetLibraryRoot() = runBlocking {
        val rootResult = withContext(Dispatchers.Main) {
            mediaBrowser.getLibraryRoot(/* params = */ null).get(10, TimeUnit.SECONDS)
        }
        assertNotNull("Library root result must not be null", rootResult)
        assertNotNull("Library root item must not be null", rootResult.value)
        assertEquals("root", rootResult.value?.mediaId)
        assertTrue("Root must be browsable", rootResult.value?.mediaMetadata?.isBrowsable == true)

        val paramsExtras = rootResult.params?.extras
        val itemExtras = rootResult.value?.mediaMetadata?.extras
        assertNotNull("Root params extras must not be null", paramsExtras)
        assertEquals(true, paramsExtras?.getBoolean("android.media.browse.SEARCH_SUPPORTED", false))
        assertEquals(true, itemExtras?.getBoolean("android.media.browse.SEARCH_SUPPORTED", false))
        assertEquals(true, paramsExtras?.getBoolean("android.media.browse.extra.CONTENT_STYLE_SUPPORTED", false))
    }

    @Test
    fun testGetTopLevelChildren() = runBlocking {
        val childrenResult = withContext(Dispatchers.Main) {
            mediaBrowser.getChildren("root", /* page = */ 0, /* pageSize = */ 20, /* params = */ null)
                .get(10, TimeUnit.SECONDS)
        }
        assertNotNull("Children result must not be null", childrenResult)
        val items = childrenResult.value
        assertNotNull("Children list must not be null", items)
        assertTrue("Top-level children must not be empty", items!!.isNotEmpty())

        val expectedRootOrder = listOf("quick_picks", "recents", "playlists", "more")
        assertEquals("Root must expose 4 pinned Android Auto folders", expectedRootOrder, items.map { it.mediaId })
        items.forEach {
            assertTrue("Root child ${it.mediaId} must be browsable", it.mediaMetadata.isBrowsable == true)
        }
    }

    @Test
    fun testMoreFolderChildren() = runBlocking {
        val childrenResult = withContext(Dispatchers.Main) {
            mediaBrowser.getChildren("more", /* page = */ 0, /* pageSize = */ 20, /* params = */ null)
                .get(10, TimeUnit.SECONDS)
        }
        val items = childrenResult.value
        assertNotNull("More children list must not be null", items)
        assertEquals(
            "More folder must contain Liked, Downloads, and Local Music",
            listOf("liked", "downloads", "local_music"),
            items!!.map { it.mediaId },
        )
        items.forEach {
            assertTrue("More child ${it.mediaId} must be browsable", it.mediaMetadata.isBrowsable == true)
        }
    }

    @Test
    fun testGetItem() = runBlocking {
        for (id in listOf("quick_picks", "recents", "playlists", "more", "liked", "downloads", "local_music")) {
            val itemResult = withContext(Dispatchers.Main) {
                mediaBrowser.getItem(id).get(10, TimeUnit.SECONDS)
            }
            assertNotNull("Item result for $id must not be null", itemResult)
            assertNotNull("Item for $id must not be null", itemResult.value)
            assertEquals(id, itemResult.value?.mediaId)
        }
    }

    @Test
    fun testPaginationBoundaries() = runBlocking {
        val firstPage = withContext(Dispatchers.Main) {
            mediaBrowser.getChildren("root", 0, 2, null).get(10, TimeUnit.SECONDS)
        }
        assertNotNull(firstPage.value)
        assertTrue(firstPage.value!!.size <= 2)

        val outOfRange = withContext(Dispatchers.Main) {
            mediaBrowser.getChildren("root", 99, 20, null).get(10, TimeUnit.SECONDS)
        }
        assertNotNull(outOfRange.value)
        assertTrue(outOfRange.value!!.isEmpty())

        val overflowAttempt = withContext(Dispatchers.Main) {
            mediaBrowser.getChildren("root", Int.MAX_VALUE, 50, null).get(10, TimeUnit.SECONDS)
        }
        assertNotNull(overflowAttempt.value)
        assertTrue(overflowAttempt.value!!.isEmpty())
    }

    @Test
    fun testSearchAndGetSearchResult() = runBlocking {
        val searchRes = withContext(Dispatchers.Main) {
            mediaBrowser.search("Adele", null).get(10, TimeUnit.SECONDS)
        }
        assertEquals("search() should succeed", 0, searchRes.resultCode)
        assertTrue("onSearchResultChanged callback timed out", searchLatch.await(12, TimeUnit.SECONDS))
        assertTrue("Expected search results for Adele", searchCount.get() > 0)

        val results = withContext(Dispatchers.Main) {
            mediaBrowser.getSearchResult("Adele", 0, 10, null).get(10, TimeUnit.SECONDS)
        }
        assertNotNull("Search result should not be null", results)
        assertNotNull("Search result items should not be null", results.value)
        assertTrue("getSearchResult should return items", results.value!!.isNotEmpty())
    }

    @Test
    fun testAttributionIconMetadata() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val appInfo = context.packageManager.getApplicationInfo(
            context.packageName,
            PackageManager.GET_META_DATA,
        )
        val meta = appInfo.metaData
        assertNotNull("App metaData must not be null", meta)
        assertTrue(
            "com.google.android.gms.car.application must be present",
            meta.getInt("com.google.android.gms.car.application", 0) != 0,
        )
        val iconResId = meta.getInt("androidx.car.app.TintableAttributionIcon", 0)
        assertTrue("androidx.car.app.TintableAttributionIcon must point to a valid drawable", iconResId != 0)
        assertNotNull(context.getDrawable(iconResId))
    }

    @Test
    fun testVoiceSearchIntentExtrasFallback() {
        fun consumeIntent(vararg extras: Pair<String, String>): LinkRequest? {
            val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                extras.forEach { (k, v) -> putExtra(k, v) }
            }
            assertTrue(MusicLink.consume(intent))
            return MusicLink.pending.value.also { MusicLink.handled() }
        }

        assertEquals(
            LinkRequest.Search(
                "Hello Adele",
                play = true,
                voice = LinkRequest.VoiceSearchExtras(title = "Hello", artist = "Adele"),
            ),
            consumeIntent(
                MediaStore.EXTRA_MEDIA_TITLE to "Hello",
                MediaStore.EXTRA_MEDIA_ARTIST to "Adele",
            ),
        )
        assertEquals(
            LinkRequest.Search(
                "25 Adele",
                play = true,
                voice = LinkRequest.VoiceSearchExtras(album = "25", artist = "Adele"),
            ),
            consumeIntent(
                MediaStore.EXTRA_MEDIA_ALBUM to "25",
                MediaStore.EXTRA_MEDIA_ARTIST to "Adele",
            ),
        )
        assertEquals(
            LinkRequest.Search(
                "Workout Mix",
                play = true,
                voice = LinkRequest.VoiceSearchExtras(
                    focus = MusicLink.PLAYLIST_ENTRY_CONTENT_TYPE,
                    playlist = "Workout Mix",
                ),
            ),
            consumeIntent(
                MediaStore.EXTRA_MEDIA_FOCUS to MusicLink.PLAYLIST_ENTRY_CONTENT_TYPE,
                MusicLink.EXTRA_MEDIA_PLAYLIST to "Workout Mix",
            ),
        )
        assertEquals(
            LinkRequest.Search(
                "Jazz",
                play = true,
                voice = LinkRequest.VoiceSearchExtras(genre = "Jazz"),
            ),
            consumeIntent(MediaStore.EXTRA_MEDIA_GENRE to "Jazz"),
        )
        assertEquals(
            LinkRequest.Resume,
            consumeIntent(),
        )
    }

    @Test
    fun testVoiceSearchExtrasResolveViaMediaBrowser() = runBlocking {
        val albumRequest = androidx.media3.common.MediaItem.Builder()
            .setRequestMetadata(
                androidx.media3.common.MediaItem.RequestMetadata.Builder()
                    .setSearchQuery("25")
                    .setExtras(
                        Bundle().apply {
                            putString(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE)
                            putString(MediaStore.EXTRA_MEDIA_ALBUM, "25")
                            putString(MediaStore.EXTRA_MEDIA_ARTIST, "Adele")
                        },
                    )
                    .build(),
            )
            .build()

        withContext(Dispatchers.Main) {
            mediaBrowser.setMediaItem(albumRequest)
            mediaBrowser.prepare()
        }

        // Wait up to 12s for PlaybackService.resolveVoiceSearch() to replace the optimistic placeholder
        var resolvedCount = 0
        var firstTitle: String? = null
        var firstId = ""
        repeat(24) {
            withContext(Dispatchers.Main) {
                resolvedCount = mediaBrowser.mediaItemCount
                if (resolvedCount > 0) {
                    val item = mediaBrowser.getMediaItemAt(0)
                    firstId = item.mediaId
                    firstTitle = item.mediaMetadata.title?.toString()
                }
            }
            if (resolvedCount > 0 && firstId.isNotBlank() && !firstTitle.isNullOrBlank()) return@repeat
            kotlinx.coroutines.delay(500L)
        }
        withContext(Dispatchers.Main) { mediaBrowser.pause() }
        assertTrue("Expected album voice search to resolve >=1 track, got $resolvedCount (firstId=$firstId)", resolvedCount > 0 && firstId.isNotBlank())
        assertNotNull("First resolved track must have a title", firstTitle)
    }

    @Test
    fun testExpiredAutoBrowseRecoversViaVideoId() = runBlocking {
        // Simulate Android Auto sending a cached auto-browse item after a process restart.
        val staleRequest = androidx.media3.common.MediaItem.Builder()
            .setMediaId("auto-browse:00000000-0000-0000-0000-000000000000:0:fuBMrVffb84")
            .build()

        withContext(Dispatchers.Main) {
            mediaBrowser.setMediaItem(staleRequest)
            mediaBrowser.prepare()
        }

        var resolvedId = ""
        var resolvedTitle: String? = null
        repeat(24) {
            withContext(Dispatchers.Main) {
                if (mediaBrowser.mediaItemCount > 0) {
                    val item = mediaBrowser.getMediaItemAt(0)
                    resolvedId = item.mediaId
                    resolvedTitle = item.mediaMetadata.title?.toString()
                }
            }
            if (resolvedId == "fuBMrVffb84" && !resolvedTitle.isNullOrBlank()) return@repeat
            kotlinx.coroutines.delay(500L)
        }
        withContext(Dispatchers.Main) { mediaBrowser.pause() }
        assertEquals("Expired auto-browse token should recover to real videoId", "fuBMrVffb84", resolvedId)
        assertNotNull("Recovered track must have a title", resolvedTitle)
    }
}
