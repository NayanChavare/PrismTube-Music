package com.music.bitchord.playback

import android.os.SystemClock
import androidx.media3.common.Player

/**
 * Tracks whether playback was paused by an active call so post-call recovery
 * resumes audio that was playing before the call without ever auto-starting
 * audio that was already paused beforehand.
 */
internal class CallPlaybackTracker(
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
) {
    var pausedForCall: Boolean = false
        private set

    /** True while [PlaybackService] itself sets `playWhenReady = false` for a call. */
    var pausingForCall: Boolean = false

    /** True while [PlaybackService] is executing post-call resume retries. */
    var resumingFromCall: Boolean = false

    private var transientFocusLossAtMs: Long = 0L
    private var permanentFocusLossAtMs: Long = 0L
    private var lastKnownPlaying: Boolean = false

    fun onTransientSuppressionChanged(suppressed: Boolean) {
        transientFocusLossAtMs = if (suppressed && (lastKnownPlaying || pausedForCall)) clockMs() else 0L
    }

    /**
     * Records a `playWhenReady = false` transition. Returns `true` when the caller
     * should cancel any in-flight post-call resume job.
     */
    fun onPlaybackStopped(reason: Int, inCallMode: Boolean): Boolean {
        val wasPlaying = lastKnownPlaying
        lastKnownPlaying = false
        if (pausingForCall && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
            pausingForCall = false
            return false
        }
        return when (reason) {
            Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
            Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE,
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY,
            Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> {
                pausedForCall = false
                transientFocusLossAtMs = 0L
                permanentFocusLossAtMs = 0L
                true
            }
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> {
                if (inCallMode) {
                    // Never arm post-call auto-resume if playback was already paused
                    // before the call's Telecom focus loss arrived.
                    if (pausedForCall || wasPlaying) {
                        pausedForCall = true
                    }
                } else {
                    permanentFocusLossAtMs = clockMs()
                }
                false
            }
            else -> false
        }
    }

    /**
     * Records `playWhenReady = true` outside an active call. Returns `true` when
     * an in-flight post-call resume job should be cancelled because playback already started.
     */
    fun onPlaybackStartedOutsideCall(): Boolean {
        lastKnownPlaying = true
        transientFocusLossAtMs = 0L
        permanentFocusLossAtMs = 0L
        if (!resumingFromCall) {
            pausedForCall = false
            return true
        }
        return false
    }

    /**
     * Evaluates whether entering a call audio mode should pause active playback and
     * schedule resumption once the call disconnects.
     */
    fun shouldPauseForCall(
        playWhenReady: Boolean,
        crossfadeTransitioning: Boolean,
        transientSuppressed: Boolean,
    ): Boolean {
        val now = clockMs()
        val recentTransient = transientFocusLossAtMs != 0L &&
            (now - transientFocusLossAtMs) <= CALL_TRANSIENT_FOCUS_WINDOW_MS
        val recentPermanent = permanentFocusLossAtMs != 0L &&
            (now - permanentFocusLossAtMs) <= CALL_PERMANENT_FOCUS_PRECURSOR_MS
        val wasActive = pausedForCall ||
            playWhenReady ||
            crossfadeTransitioning ||
            transientSuppressed ||
            recentTransient ||
            recentPermanent
        if (wasActive) pausedForCall = true
        return wasActive
    }

    fun finishCallResume() {
        pausedForCall = false
        transientFocusLossAtMs = 0L
        permanentFocusLossAtMs = 0L
    }

    companion object {
        const val CALL_TRANSIENT_FOCUS_WINDOW_MS = 4_000L
        const val CALL_PERMANENT_FOCUS_PRECURSOR_MS = 1_500L
    }
}
