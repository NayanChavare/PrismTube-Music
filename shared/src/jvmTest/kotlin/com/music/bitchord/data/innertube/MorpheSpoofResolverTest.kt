package com.music.bitchord.data.innertube

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MorpheSpoofResolverTest {

    @Test
    fun `signed-in music fallback order follows morphe v290 and keeps android music unsigned`() {
        val order = MorpheClientType.fallbackOrder(
            preferred = MorpheClientType.TV_SABR,
            signedIn = true,
            tvCookieRejected = false,
        )
        assertEquals(
            listOf(
                MorpheClientType.TV_SABR,
                MorpheClientType.TV_SABR_WII_U,
                MorpheClientType.VISIONOS_1_02,
                MorpheClientType.ANDROID_MUSIC_NO_SDK,
                MorpheClientType.ANDROID_MUSIC_REEL,
            ),
            order.take(5),
        )
        assertTrue(order.indexOf(MorpheClientType.ANDROID_MUSIC_REEL) < order.indexOf(MorpheClientType.TV_DASH))
        assertTrue(order.indexOf(MorpheClientType.ANDROID_MUSIC_REEL) < order.indexOf(MorpheClientType.MWEB))
        // Android Music clients stay unsigned so WebView SAPISIDHASH never triggers HTTP 400/401.
        assertFalse(MorpheClientType.ANDROID_MUSIC_REEL.canLogin)
        assertFalse(MorpheClientType.ANDROID_MUSIC_NO_SDK.canLogin)
    }

    @Test
    fun `signed-in fallback skips TV clients when TV cookie rejected`() {
        val musicOrder = MorpheClientType.fallbackOrder(
            preferred = MorpheClientType.TV_SABR,
            signedIn = true,
            tvCookieRejected = true,
        )
        assertEquals(MorpheClientType.VISIONOS_1_02, musicOrder.first())
        assertFalse(MorpheClientType.TV_SABR in musicOrder)
        assertFalse(MorpheClientType.TV_SABR_WII_U in musicOrder)
        assertFalse(MorpheClientType.TV_DASH in musicOrder)

        val videoOrder = MorpheClientType.videoFallbackOrder(
            preferred = MorpheClientType.TV_SABR,
            signedIn = true,
            tvCookieRejected = true,
        )
        assertEquals(MorpheClientType.ANDROID_CREATOR, videoOrder.first())
        assertFalse(MorpheClientType.TV_SABR in videoOrder)
        assertFalse(MorpheClientType.TV_SABR_WII_U in videoOrder)
        assertFalse(MorpheClientType.TV_DASH in videoOrder)
    }

    @Test
    fun `storage key migration maps legacy music spoof prefs cleanly`() {
        assertEquals(MorpheClientType.TV_SABR, MorpheClientType.fromStorageKey(null))
        assertEquals(MorpheClientType.TV_SABR, MorpheClientType.fromStorageKey("auto"))
        assertEquals(MorpheClientType.TV_SABR, MorpheClientType.fromStorageKey("morphe_music_reel"))
        assertEquals(MorpheClientType.ANDROID_MUSIC_NO_SDK, MorpheClientType.fromStorageKey("morphe_music_no_sdk"))
        assertEquals(MorpheClientType.VISIONOS_1_02, MorpheClientType.fromStorageKey("morphe_visionos"))
        assertEquals(MorpheClientType.VISIONOS_1_02, MorpheClientType.fromStorageKey("morphe_visionos_1_06"))
        assertEquals(MorpheClientType.ANDROID_VR_DASH, MorpheClientType.fromStorageKey("morphe_vr_pico"))
        assertEquals(MorpheClientType.TV_DASH, MorpheClientType.fromStorageKey("TV_DASH"))
    }

    @Test
    fun `player client resolves signed-in TV and web user agents and music fallback agents`() {
        val tv = PlayerClient.forStreamUrl("https://rr1---sn.googlevideo.com/videoplayback?c=TVHTML5&cver=7.20261007.13.00")
        assertEquals("TVHTML5", tv.clientName)
        assertEquals("https://www.youtube.com", tv.origin)

        val mweb = PlayerClient.forStreamUrl("https://rr1---sn.googlevideo.com/videoplayback?c=MWEB&cver=2.20261221.00.00")
        assertEquals("MWEB", mweb.clientName)
        assertTrue(mweb.userAgent.contains("Mobile Safari"))

        val musicReel = PlayerClient.forStreamUrl("https://rr1---sn.googlevideo.com/videoplayback?c=ANDROID_MUSIC&cver=9.05.52")
        assertTrue(musicReel.userAgent.contains("9.05.52"))

        val musicNoSdk = PlayerClient.forStreamUrl("https://rr1---sn.googlevideo.com/videoplayback?c=ANDROID_MUSIC&cver=7.12.52")
        assertTrue(musicNoSdk.userAgent.contains("7.12.52"))
    }

    @Test
    fun `detects sabr and live-dash scheme URIs`() {
        assertTrue(SabrProtocol.isSabrUri("sabr://abc123"))
        assertFalse(SabrProtocol.isSabrUri("https://rr1---sn.googlevideo.com/videoplayback"))
        assertTrue(LiveDashProtocol.isLiveDashUri(LiveDashProtocol.uriFor("dQw4w9WgXcQ")))
    }

    @Test
    fun `morphe v290 clients and music and video fallback orders match patches release`() {
        assertEquals("2.20261221.00.00", MorpheClientType.WEB.clientVersion)
        assertTrue(MorpheClientType.WEB.userAgent.contains("Edg/158.0.0.0"))
        assertTrue(MorpheClientType.MWEB.userAgent.contains("Chrome/159.0.0.0"))
        assertFalse(MorpheClientType.MWEB.canLogin)
        assertFalse(MorpheClientType.MWEB.requirePoToken)
        assertFalse(MorpheClientType.WEB.canLogin)
        assertFalse(MorpheClientType.WEB.requirePoToken)
        assertTrue(MorpheClientType.ANDROID_CREATOR.canLogin)
        assertTrue(MorpheClientType.TV_SIMPLY.canLogin)
        assertEquals("1.73.21", MorpheClientType.ANDROID_VR_SABR.clientVersion)
        assertTrue(MorpheClientType.ANDROID_VR_SABR.requireSABR)
        assertEquals("1.91.10", MorpheClientType.ANDROID_VR_EXPERIMENTAL.clientVersion)
        assertEquals("1.73.21", MorpheClientType.ANDROID_XR_SABR.clientVersion)

        val musicOrder = MorpheClientType.fallbackOrder(MorpheClientType.TV_SABR, signedIn = true)
        assertEquals(
            listOf(
                MorpheClientType.TV_SABR,
                MorpheClientType.TV_SABR_WII_U,
                MorpheClientType.VISIONOS_1_02,
                MorpheClientType.ANDROID_MUSIC_NO_SDK,
                MorpheClientType.ANDROID_MUSIC_REEL,
                MorpheClientType.TV_DASH,
            ),
            musicOrder.take(6),
        )

        val videoOrder = MorpheClientType.videoFallbackOrder(MorpheClientType.TV_SABR, signedIn = true)
        assertEquals(
            listOf(
                MorpheClientType.TV_SABR,
                MorpheClientType.TV_SABR_WII_U,
                MorpheClientType.ANDROID_CREATOR,
                MorpheClientType.TV_DASH,
                MorpheClientType.VISIONOS_1_02,
                MorpheClientType.ANDROID_VR_DASH,
            ),
            videoOrder.take(6),
        )
    }
}
