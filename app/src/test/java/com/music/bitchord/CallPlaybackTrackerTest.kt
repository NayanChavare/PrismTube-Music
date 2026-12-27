package com.music.bitchord.playback

import androidx.media3.common.Player
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallPlaybackTrackerTest {

    @Test
    fun `playing before call stays armed through our own pause and resumes after call`() {
        var now = 1_000L
        val tracker = CallPlaybackTracker(clockMs = { now })

        assertTrue(tracker.shouldPauseForCall(playWhenReady = true, crossfadeTransitioning = false, transientSuppressed = false))
        assertTrue(tracker.pausedForCall)

        // ExoPlayer emits USER_REQUEST when pausePlaybackForCall sets playWhenReady = false.
        tracker.pausingForCall = true
        assertFalse(tracker.onPlaybackStopped(Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST, inCallMode = true))
        assertTrue(tracker.pausedForCall)

        tracker.finishCallResume()
        assertFalse(tracker.pausedForCall)
    }

    @Test
    fun `paused before call never arms call resume`() {
        var now = 1_000L
        val tracker = CallPlaybackTracker(clockMs = { now })

        // User explicitly paused earlier.
        tracker.onPlaybackStopped(Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST, inCallMode = false)

        assertFalse(tracker.shouldPauseForCall(playWhenReady = false, crossfadeTransitioning = false, transientSuppressed = false))
        assertFalse(tracker.pausedForCall)
    }

    @Test
    fun `transient focus recovery and noisy unplugging clear focus memory before call`() {
        var now = 1_000L
        val tracker = CallPlaybackTracker(clockMs = { now })

        // Notification briefly suppressed playback then returned to NONE.
        tracker.onTransientSuppressionChanged(true)
        now += 1_000L
        tracker.onTransientSuppressionChanged(false)

        // Headphones unplugged before the call arrived.
        tracker.onPlaybackStopped(Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY, inCallMode = false)
        now += 2_000L

        assertFalse(tracker.shouldPauseForCall(playWhenReady = false, crossfadeTransitioning = false, transientSuppressed = false))
        assertFalse(tracker.pausedForCall)
    }

    @Test
    fun `older permanent focus loss for another app does not trigger call resume`() {
        var now = 1_000L
        val tracker = CallPlaybackTracker(clockMs = { now })

        // Another media app took permanent audio focus 5 seconds before a call arrived.
        tracker.onPlaybackStopped(Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS, inCallMode = false)
        now += 5_000L

        assertFalse(tracker.shouldPauseForCall(playWhenReady = false, crossfadeTransitioning = false, transientSuppressed = false))
        assertFalse(tracker.pausedForCall)
    }

    @Test
    fun `permanent focus loss immediately preceding call mode change is caught`() {
        var now = 1_000L
        val tracker = CallPlaybackTracker(clockMs = { now })

        // Telecom grabbed focus 400ms before AudioManager.mode transitioned to MODE_IN_CALL.
        tracker.onPlaybackStopped(Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS, inCallMode = false)
        now += 400L

        assertTrue(tracker.shouldPauseForCall(playWhenReady = false, crossfadeTransitioning = false, transientSuppressed = false))
        assertTrue(tracker.pausedForCall)
    }

    @Test
    fun `explicit user pause during call cancels post-call auto resume`() {
        var now = 1_000L
        val tracker = CallPlaybackTracker(clockMs = { now })

        assertTrue(tracker.shouldPauseForCall(playWhenReady = true, crossfadeTransitioning = false, transientSuppressed = false))
        tracker.pausingForCall = true
        tracker.onPlaybackStopped(Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST, inCallMode = true)
        assertTrue(tracker.pausedForCall)

        // User taps pause on notification / headset afterwards.
        assertTrue(tracker.onPlaybackStopped(Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE, inCallMode = true))
        assertFalse(tracker.pausedForCall)
    }

    @Test
    fun `paused before call receiving audio focus loss in call mode never auto resumes`() {
        var now = 1_000L
        val tracker = CallPlaybackTracker(clockMs = { now })

        // User explicitly paused before the call arrived.
        tracker.onPlaybackStopped(Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST, inCallMode = false)
        now += 5_000L

        // Call is answered; Telecom grabs focus and ExoPlayer reports AUDIO_FOCUS_LOSS in call mode.
        tracker.onPlaybackStopped(Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS, inCallMode = true)
        assertFalse(tracker.pausedForCall)
        assertFalse(tracker.shouldPauseForCall(playWhenReady = false, crossfadeTransitioning = false, transientSuppressed = false))
    }

    @Test
    fun `stale transient focus loss before call never auto resumes`() {
        var now = 1_000L
        val tracker = CallPlaybackTracker(clockMs = { now })

        tracker.onPlaybackStartedOutsideCall()
        tracker.onTransientSuppressionChanged(true)
        now += 6_000L

        assertFalse(tracker.shouldPauseForCall(playWhenReady = false, crossfadeTransitioning = false, transientSuppressed = false))
        assertFalse(tracker.pausedForCall)
    }
}
