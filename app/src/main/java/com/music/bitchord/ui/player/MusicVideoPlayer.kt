package com.music.bitchord.ui.player

import android.content.Context
import android.view.TextureView
import android.view.ViewGroup
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.innertube.MorpheStreamResolver
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.ChunkedDataSource
import com.music.bitchord.playback.MusicOnlyPlayback
import com.music.bitchord.playback.SabrDataSource
import com.music.bitchord.playback.toSong
import com.music.bitchord.ui.rememberIsForeground
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A music video's picture, the way the web player's videoDeck plays one: a
 * second ExoPlayer, video only and silent, held to the main player's clock.
 *
 * The audio is untouched — it stays in [com.music.bitchord.playback.PlaybackService]
 * with everything that runs on it (the cache, the EQ, crossfade, Listen
 * Together) — and stays the clock. The picture follows it: its rate nudged a
 * few percent for small drift, a seek for a large one. It streams only while a
 * surface wants it, so a music video playing with the screen off or the player
 * shut costs no more data than the song.
 *
 * Surfaces take turns holding the one decoder, the last one mounted in front —
 * the full player over the mini player, the landscape player over either — as
 * only one of them is ever on screen at a time.
 */
@OptIn(UnstableApi::class)
object MusicVideoEngine {

    private const val TAG = "MusicVideo"

    /** Past this the picture jumps to the audio; under it, its rate is nudged. */
    private const val SEEK_DRIFT_MS = 850L
    private const val HARD_RESEEK_DRIFT_MS = 2_000L
    // Binder IPC + AudioTrack latency jitters normally; avoid speed-nudging on noise so
    // hardware decoders maintain steady 60fps pacing without dropping frames.
    private const val IGNORE_DRIFT_MS = 120L
    private const val SYNC_EVERY_MS = 300L
    private const val IDLE_SYNC_MS = 750L

    /** No second seek inside this, while the first is still landing. */
    private const val SEEK_COOLDOWN_MS = 1_500L
    private const val BUFFER_STALL_RELOAD_MS = 6_000L
    private const val MAX_TRANSIENT_RETRIES = 2

    /** How long the picture outlives its last surface: a rotation, a sheet reopened. */
    private const val RELEASE_GRACE_MS = 4_000L

    /** Bounded 1MB ranges so initial video start and progressive streaming stay snappy. */
    private const val CHUNK_BYTES = 1024L * 1024

    /** A googlevideo URL lives about six hours; a resolved stream is reused well inside that. */
    private const val STREAM_TTL_MS = 60 * 60 * 1000L

    private val scope = MainScope()

    private var controller: Player? = null
    private var player: ExoPlayer? = null
    private class Surface(val view: TextureView, val priority: Int)

    private val surfaces = ArrayList<Surface>()

    /** The surface in front: the highest priority, the latest of equals. */
    private fun top(): TextureView? = surfaces.lastOrNull { s -> surfaces.none { it.priority > s.priority } }?.view

    /** The video loaded (or loading) into [player]. */
    private var loadedId: String? = null
    private var loadJob: Job? = null
    private var holdTimeoutJob: Job? = null
    private var syncJob: Job? = null
    private var releaseJob: Job? = null
    private var surfaceDowngradeJob: Job? = null
    private var surfaceFallbackFrameJob: Job? = null
    private var boundView: TextureView? = null
    private var lastSeekAt = 0L
    private var bufferingSinceMs = 0L
    @Volatile
    private var awaitingFirstFrameForId: String? = null

    /** Resolved streams by video: the stream, the height it was asked at, and when. */
    private val streams = object : LinkedHashMap<String, Triple<MorpheStreamResolver.VideoStream, Int, Long>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Triple<MorpheStreamResolver.VideoStream, Int, Long>>?): Boolean =
            size > 32
    }

    /**
     * Tracks with no picture to show, so a track change back to one doesn't ask
     * again — until the session changes, which can open an age gate.
     */
    private val noPicture = HashSet<String>()

    /** Videos the age gate stopped, asked as age-restricted from the start. */
    private val ageGated = HashSet<String>()

    /** Clients whose picture googlevideo refused mid-playback, by video. */
    private val refused = HashMap<String, MutableSet<String>>()

    /** Transient seek/network/decoder retry count per video before giving up. */
    private val transientRetries = HashMap<String, Int>()

    /** The client that minted the loaded picture, for [refused]. */
    private var loadedProfile: String? = null
    private var loadedIsLive: Boolean = false

    init {
        // Signing in is what opens an age gate, so every "no picture" verdict
        // and every URL minted for the old session is owed a fresh ask.
        scope.launch {
            MorpheStreamResolver.sessionGeneration.drop(1).collect {
                noPicture.clear()
                streams.clear()
                refused.clear()
                transientRetries.clear()
                refresh()
            }
        }
        scope.launch {
            AppSettings.playbackSpeed.collect { targetSpeed ->
                player?.let { setSpeed(it, targetSpeed) }
            }
        }
        scope.launch {
            AppSettings.preferMusicOnly.drop(1).collect { refresh() }
        }
    }

    private val _shownVideoId = MutableStateFlow<String?>(null)

    /** The video whose frames are on screen now, once its first one has landed. */
    val shownVideoId: StateFlow<String?> = _shownVideoId.asStateFlow()

    private val _frameOn = MutableStateFlow<TextureView?>(null)

    /** The surface the last frame was drawn to. */
    internal val frameOn: StateFlow<TextureView?> = _frameOn.asStateFlow()

    private val _quality = MutableStateFlow(MusicVideoQualityUi())

    /** The heights the loaded video offers, the held one, and the one on screen. */
    val quality: StateFlow<MusicVideoQualityUi> = _quality.asStateFlow()

    private var prefs: android.content.SharedPreferences? = null

    /** What the loaded stream was asked for, so a failed high one can step down once. */
    private var loadedCap = 0

    /** Videos whose held height wouldn't decode here, played at [AUTO_HEIGHT] instead. */
    private val stepDown = HashSet<String>()

    private val _playing = MutableStateFlow(false)

    /** Whether the audio the picture follows is playing — what keeps the screen awake. */
    val playing: StateFlow<Boolean> = _playing.asStateFlow()

    private val _aspect = MutableStateFlow(16f / 9f)

    /** The picture's width over its height. */
    val aspect: StateFlow<Float> = _aspect.asStateFlow()

    private val controllerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val wantedVideo = wanted()
            if (wantedVideo != null && wantedVideo.videoId != _shownVideoId.value) {
                armAudioHold(wantedVideo.videoId)
            }
            refresh()
        }
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            val activeId = controller?.currentMediaItem?.mediaId
            if (playWhenReady && activeId != null && awaitingFirstFrameForId == activeId && _shownVideoId.value != activeId) {
                controller?.pause()
            }
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val activeId = controller?.currentMediaItem?.mediaId
            if (isPlaying && activeId != null && awaitingFirstFrameForId == activeId && _shownVideoId.value != activeId) {
                controller?.pause()
                return
            }
            _playing.value = isPlaying
            if (isPlaying) startSync() else sync()
        }
        override fun onPlaybackStateChanged(playbackState: Int) {
            val audio = controller ?: return
            val activeId = audio.currentMediaItem?.mediaId
            if (activeId != null && awaitingFirstFrameForId == activeId && _shownVideoId.value != activeId &&
                (audio.isPlaying || audio.playWhenReady)
            ) {
                audio.pause()
                return
            }
            if (playbackState == Player.STATE_READY) {
                sync()
                if (audio.isPlaying || audio.playWhenReady) startSync()
            }
        }
        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            sync()
        }
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            val activeId = controller?.currentMediaItem?.mediaId
            val isSeek = reason == Player.DISCONTINUITY_REASON_SEEK
            if (activeId != null && awaitingFirstFrameForId == activeId && _shownVideoId.value != activeId) {
                if (isSeek) {
                    val exo = player
                    if (exo != null && exo.playbackState != Player.STATE_IDLE && loadedId == activeId) {
                        seek(exo, newPosition.positionMs)
                    }
                }
                controller?.pause()
                return
            }
            // A seek on the audio: follow it at once rather than waiting for the next polling tick.
            lastSeekAt = 0L
            bufferingSinceMs = 0L
            val targetMs = newPosition.positionMs.takeIf { isSeek }
            sync(forceSeek = isSeek, targetOverrideMs = targetMs)
            if (controller?.isPlaying == true || controller?.playWhenReady == true) startSync()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            _frameOn.value = top()
            _shownVideoId.value = loadedId
            val id = loadedId
            if (id != null) {
                transientRetries.remove(id)
                if (awaitingFirstFrameForId == id) {
                    releaseAudioHold(id)
                }
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            val width = videoSize.width * videoSize.pixelWidthHeightRatio
            if (width > 0f && videoSize.height > 0) {
                _aspect.value = width / videoSize.height
                _quality.value = _quality.value.copy(activeHeight = videoSize.height)
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_BUFFERING) {
                if (bufferingSinceMs == 0L) bufferingSinceMs = System.currentTimeMillis()
                return
            }
            bufferingSinceMs = 0L
            if (playbackState == Player.STATE_READY) {
                if (loadedId != null && (controller?.isPlaying == true || controller?.playWhenReady == true)) {
                    sync()
                    startSync()
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val id = loadedId ?: return
            val httpStatus = generateSequence<Throwable>(error) { it.cause }
                .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
                .firstOrNull()?.responseCode
            val summary = "video: playback failed at ${loadedCap}p (${error.errorCodeName}) " +
                "profile=$loadedProfile http=$httpStatus cause=${error.cause?.javaClass?.simpleName}"
            TrackLog.w(TAG, summary, about = id)
            android.util.Log.w(TAG, summary)
            streams.remove(id)
            // googlevideo turned this client's URL away: the next client in
            // InnerTubeX's catalog gets a turn, as the audio's probe does.
            val profile = loadedProfile
            if (profile != null && isRefusal(error)) {
                if (refused.size > 64 && id !in refused) refused.clear()
                val skip = refused.getOrPut(id) { HashSet() }
                if (skip.add(profile) && skip.size <= MAX_REFUSED_CLIENTS) {
                    TrackLog.w(TAG, "video: $profile refused; asking the next client", about = id)
                    load(id)
                    return
                }
            }
            // Above 1080p YouTube serves VP9 and AV1, which not every phone
            // decodes: one more try on the H.264 ladder before giving up.
            if (loadedCap > AUTO_HEIGHT && stepDown.add(id)) {
                load(id)
                return
            }
            val retries = transientRetries[id] ?: 0
            if (retries < MAX_TRANSIENT_RETRIES) {
                if (transientRetries.size > 64 && id !in transientRetries) transientRetries.clear()
                transientRetries[id] = retries + 1
                TrackLog.w(
                    TAG,
                    "video: transient error (${error.errorCodeName}); reloading (${retries + 1}/$MAX_TRANSIENT_RETRIES)",
                    about = id,
                )
                load(id)
                return
            }
            noPicture += id
            releaseAudioHold(id)
            unload()
        }
    }

    /** The app's MediaController, whose position the picture follows. Main thread. */
    fun attach(controller: Player?) {
        if (this.controller === controller) return
        this.controller?.removeListener(controllerListener)
        this.controller = controller
        controller?.addListener(controllerListener)
        _playing.value = controller?.isPlaying == true
        refresh()
    }

    /**
     * Puts the picture on [view] until the returned release is called, unless
     * a surface of higher [priority] holds it — the full player's outranks the
     * mini player's, whichever was mounted last. Main thread.
     */
    internal fun claim(view: TextureView, priority: Int): () -> Unit {
        releaseJob?.cancel()
        surfaceDowngradeJob?.cancel()
        surfaceDowngradeJob = null
        surfaces.removeAll { it.view === view }
        surfaces += Surface(view, priority)
        val app = view.context.applicationContext
        if (prefs == null) {
            prefs = app.getSharedPreferences("music_video", Context.MODE_PRIVATE).also { stored ->
                val held = stored.getInt(KEY_QUALITY, 0).takeIf { it > 0 }
                _quality.value = _quality.value.copy(held = held)
            }
        }
        val exo = ensurePlayer(app)
        if (top() === view) {
            bindSurface(exo, view)
            val id = loadedId
            if (id != null && exo.playbackState != Player.STATE_IDLE && exo.playbackState != Player.STATE_ENDED &&
                (controller?.isPlaying == true || awaitingFirstFrameForId == id)
            ) {
                exo.playWhenReady = true
            }
            if (id != null && _shownVideoId.value == id) {
                repaint()
            }
        }
        if (loadedId == null) refresh() else if (controller?.isPlaying == true || awaitingFirstFrameForId == loadedId) startSync()
        return release@{
            val wasTop = top() === view
            surfaces.removeAll { it.view === view }
            if (!wasTop && boundView !== view) return@release
            surfaceDowngradeJob?.cancel()
            // Debounce surface release briefly so Watch <-> Fullscreen or recomposition handoffs
            // rebind straight to the replacement surface without bouncing through lower/dummy layers.
            surfaceDowngradeJob = scope.launch {
                delay(90L)
                val next = top()
                val currentPlayer = player
                if (next != null && currentPlayer != null) {
                    if (boundView !== next) {
                        bindSurface(currentPlayer, next)
                        repaint()
                    }
                } else {
                    if (_frameOn.value === view || _frameOn.value === boundView) {
                        _frameOn.value = null
                    }
                    boundView?.let { old -> currentPlayer?.clearVideoTextureView(old) }
                    boundView = null
                    releaseJob = scope.launch {
                        delay(RELEASE_GRACE_MS)
                        if (surfaces.isEmpty()) unload()
                    }
                }
            }
        }
    }

    private fun bindSurface(exo: ExoPlayer, view: TextureView) {
        if (boundView === view) return
        surfaceFallbackFrameJob?.cancel()
        _frameOn.value = null
        boundView = view
        exo.setVideoTextureView(view)
        // Media3 doesn't always re-fire onRenderedFirstFrame after a live surface swap while already READY.
        surfaceFallbackFrameJob = scope.launch {
            delay(250L)
            val id = loadedId ?: return@launch
            if (boundView === view &&
                _frameOn.value !== view &&
                _shownVideoId.value == id &&
                exo.playbackState == Player.STATE_READY &&
                exo.videoSize.width > 0
            ) {
                _frameOn.value = view
            }
        }
    }

    private fun ensurePlayer(context: Context): ExoPlayer = player ?: ExoPlayer.Builder(context)
        .setLoadControl(
            DefaultLoadControl.Builder()
                // Start playback after 250ms buffered while keeping 15-30s cushion ahead against stalls.
                .setBufferDurationsMs(15_000, 30_000, 250, 750)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build(),
        )
        .build()
        .apply {
            volume = 0f
            // Snap within 400ms to a nearby sync keyframe so seeks are instant without landing outside SEEK_DRIFT_MS.
            setSeekParameters(SeekParameters(400_000L, 400_000L))
            trackSelectionParameters = trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .build()
            addListener(playerListener)
        }
        .also { player = it }

    /** A paused decoder handed a new surface draws nothing until asked to. */
    private fun repaint() {
        val exo = player ?: return
        val id = loadedId ?: return
        if (!exo.playWhenReady && exo.playbackState == Player.STATE_READY && awaitingFirstFrameForId != id) {
            exo.seekTo(exo.currentPosition)
        }
    }

    /** The track the picture should be of: the controller's, when it is a music video. */
    private fun wanted(): Song? {
        val song = controller?.currentMediaItem?.toSong() ?: return null
        return song.takeIf {
            it.isVideo && it.videoId !in noPicture && MusicOnlyPlayback.showsPicture(it.videoId)
        }
    }

    /**
     * Begins loading [videoId] and arms the audio hold immediately when a video starts,
     * before its TextureView surface has even finished mounting, so audio never plays
     * ahead of the first rendered video frame.
     */
    fun prewarmForVideo(context: Context, videoId: String) {
        if (videoId in noPicture || !MusicOnlyPlayback.showsPicture(videoId)) return
        releaseJob?.cancel()
        ensurePlayer(context.applicationContext)
        MorpheStreamResolver.prewarmVideo(videoId, capFor(videoId))
        armAudioHold(videoId)
        if (loadedId != videoId) {
            load(videoId)
        }
    }

    /** Clears any pending audio-hold and picture playback when another player (e.g. Shorts) takes over. */
    fun pauseForExternalMedia() {
        unload(clearHold = true)
    }

    private fun armAudioHold(videoId: String) {
        awaitingFirstFrameForId = videoId
        val audio = controller
        if (audio != null && audio.currentMediaItem?.mediaId == videoId && (audio.isPlaying || audio.playWhenReady)) {
            audio.pause()
        }
        holdTimeoutJob?.cancel()
        holdTimeoutJob = scope.launch {
            delay(10_000L)
            if (awaitingFirstFrameForId == videoId) {
                releaseAudioHold(videoId)
            }
        }
    }

    private fun refresh() {
        val song = wanted()
        if (song == null) {
            // Keep grace period if surface temporarily detached (e.g. minimized->expanded),
            // otherwise unload cleanly.
            if (surfaces.isNotEmpty() || wanted()?.videoId != loadedId) unload()
            return
        }
        // Only load/hold automatically if a surface exists OR awaitingFirstFrame was prewarmed.
        if (surfaces.isEmpty() && awaitingFirstFrameForId != song.videoId) {
            return
        }
        if (song.videoId == loadedId) {
            startSync()
            return
        }
        load(song.videoId)
    }

    /**
     * Holds the picture at [height] from now on, or lets it choose with null —
     * the web player's quality box. The playing video reloads at once, at the
     * moment the audio is at.
     */
    fun setQuality(height: Int?) {
        prefs?.edit()?.apply {
            if (height == null) remove(KEY_QUALITY) else putInt(KEY_QUALITY, height)
        }?.apply()
        _quality.value = _quality.value.copy(held = height)
        val id = loadedId ?: return
        streams.remove(id)
        stepDown.remove(id)
        load(id)
    }

    /** Refreshes active stream when Wi-Fi / Mobile Data default video quality changes in Settings. */
    fun onNetworkVideoSettingChanged() {
        if (_quality.value.held != null) return
        val id = loadedId ?: return
        streams.remove(id)
        stepDown.remove(id)
        load(id)
    }

    /** The height asked for: the held one, else Auto for this connection. */
    private fun capFor(videoId: String): Int {
        val metered = AppSettings.meteredConnection.value == true
        val configured = if (metered) METERED_HEIGHT else AUTO_HEIGHT
        val held = _quality.value.held ?: return configured
        return if (videoId in stepDown) minOf(held, AUTO_HEIGHT) else held
    }

    /** A refusal from googlevideo itself, as opposed to a decoder or network failure. */
    private fun isRefusal(error: PlaybackException): Boolean =
        generateSequence<Throwable>(error) { it.cause }
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .any { it.responseCode in REFUSAL_CODES }

    /**
     * [videoId]'s picture, asked plainly and then — when that found nothing —
     * as age-restricted, which InnerTubeX needs told: see
     * [InnerTubeXResolver.extractVideo]. A video that needed it is asked that
     * way from the start next time.
     */
    private suspend fun resolve(videoId: String, cap: Int): MorpheStreamResolver.VideoStream? {
        val skip = refused[videoId].orEmpty().toSet()
        return withContext(Dispatchers.IO) { MorpheStreamResolver.extractVideo(videoId, cap, skip) }
    }

    private fun load(videoId: String) {
        unload(clearHold = awaitingFirstFrameForId != videoId)
        loadedId = videoId
        val audio = controller
        if (awaitingFirstFrameForId == videoId || (
                surfaces.isNotEmpty() &&
                    audio != null &&
                    audio.currentMediaItem?.mediaId == videoId &&
                    audio.currentPosition < 2_500L
                )
        ) {
            armAudioHold(videoId)
        }
        val cap = capFor(videoId)
        loadedCap = cap
        loadJob = scope.launch {
            val stream = try {
                cachedStream(videoId, cap)
                    ?: resolve(videoId, cap)?.also { streams[videoId] = Triple(it, cap, System.currentTimeMillis()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.w(TAG, "video: couldn't resolve the picture: ${e.message}", about = videoId)
                if (loadedId == videoId) loadedId = null
                releaseAudioHold(videoId)
                return@launch
            }
            if (loadedId != videoId) return@launch
            // A catalogue track's "video" is its cover held still; nothing to show.
            if (stream == null || stream.aspect < MIN_VIDEO_ASPECT) {
                noPicture += videoId
                loadedId = null
                releaseAudioHold(videoId)
                return@launch
            }
            val exo = player ?: return@launch
            top()?.let { bindSurface(exo, it) }
            val isDash = stream.mimeType.contains("dash", ignoreCase = true) ||
                ".mpd" in stream.url ||
                "/api/manifest/dash" in stream.url
            val isHls = !isDash && (stream.isLive ||
                stream.mimeType.contains("mpegURL", ignoreCase = true) ||
                ".m3u8" in stream.url)
            val httpFactory = OkHttpDataSource.Factory(Http.client).setDefaultRequestProperties(stream.headers)
            val dataFactory = SabrDataSource.Factory(httpFactory)
            val source = when {
                isDash -> DashMediaSource.Factory(dataFactory).createMediaSource(MediaItem.fromUri(stream.url))
                isHls -> HlsMediaSource.Factory(dataFactory).createMediaSource(MediaItem.fromUri(stream.url))
                else -> {
                    ProgressiveMediaSource.Factory(ChunkedDataSource.Factory(dataFactory, CHUNK_BYTES))
                        .createMediaSource(MediaItem.fromUri(stream.url))
                }
            }
            val isLiveStream = stream.isLive || isHls || isDash
            if (stream.aspect > 0f) _aspect.value = stream.aspect
            _quality.value = _quality.value.copy(heights = stream.heights, activeHeight = stream.height)
            loadedProfile = stream.profileId
            loadedIsLive = isLiveStream
            val audioPos = controller?.currentPosition?.coerceAtLeast(0L) ?: 0L
            val start = if (awaitingFirstFrameForId == videoId && audioPos < 1_000L) 0L else audioPos
            bufferingSinceMs = 0L
            if (isLiveStream) {
                exo.setMediaSource(source)
            } else {
                exo.setMediaSource(source, start)
            }
            exo.playWhenReady = (awaitingFirstFrameForId == videoId) || (controller?.isPlaying == true)
            exo.prepare()
            lastSeekAt = System.currentTimeMillis()
            startSync()
        }
    }

    private fun releaseAudioHold(videoId: String) {
        if (awaitingFirstFrameForId != videoId) return
        holdTimeoutJob?.cancel()
        holdTimeoutJob = null
        awaitingFirstFrameForId = null
        val audio = controller ?: return
        val exo = player ?: return
        val pos = audio.currentPosition.coerceAtLeast(0L)
        if (!loadedIsLive && abs(exo.currentPosition - pos) > 150L) {
            exo.seekTo(pos)
        }
        exo.playWhenReady = true
        if (loadedId == videoId && exo.playbackState != Player.STATE_IDLE) {
            audio.play()
        } else if (videoId in noPicture || loadedId == null) {
            audio.play()
        }
    }

    private fun cachedStream(videoId: String, cap: Int): MorpheStreamResolver.VideoStream? {
        val (stream, askedFor, at) = streams[videoId] ?: return null
        if (askedFor != cap || System.currentTimeMillis() - at > STREAM_TTL_MS) {
            streams.remove(videoId)
            return null
        }
        return stream
    }

    private fun unload(clearHold: Boolean = true) {
        loadJob?.cancel()
        loadJob = null
        surfaceDowngradeJob?.cancel()
        surfaceDowngradeJob = null
        surfaceFallbackFrameJob?.cancel()
        surfaceFallbackFrameJob = null
        if (clearHold) {
            holdTimeoutJob?.cancel()
            holdTimeoutJob = null
            awaitingFirstFrameForId = null
        }
        syncJob?.cancel()
        syncJob = null
        bufferingSinceMs = 0L
        loadedId = null
        loadedProfile = null
        _shownVideoId.value = null
        _frameOn.value = null
        if (surfaces.isEmpty()) {
            boundView?.let { v -> player?.clearVideoTextureView(v) }
            boundView = null
        }
        _quality.value = _quality.value.copy(heights = emptyList(), activeHeight = null)
        player?.let {
            it.stop()
            it.clearMediaItems()
        }
        while (streams.size > 8) streams.remove(streams.keys.first())
    }

    private fun startSync() {
        if (syncJob?.isActive == true) return
        syncJob = scope.launch {
            while (isActive) {
                val intervalMs = sync()
                delay(intervalMs)
            }
        }
    }

    /** Holds the picture to the audio: same play state, same rate, the same moment. */
    private fun sync(forceSeek: Boolean = false, targetOverrideMs: Long? = null): Long {
        val audio = controller ?: return IDLE_SYNC_MS
        val exo = player ?: return IDLE_SYNC_MS
        val id = loadedId ?: return IDLE_SYNC_MS
        if (exo.playbackState == Player.STATE_IDLE) return IDLE_SYNC_MS
        if (loadedIsLive) {
            exo.playWhenReady = audio.isPlaying || audio.playWhenReady
            return IDLE_SYNC_MS
        }
        if (awaitingFirstFrameForId == id) return SYNC_EVERY_MS
        val speed = audio.playbackParameters.speed
        val audioPos = (targetOverrideMs ?: audio.currentPosition).coerceAtLeast(0L)
        val now = System.currentTimeMillis()
        if (!audio.isPlaying) {
            exo.playWhenReady = false
            setSpeed(exo, speed)
            val pausedDrift = abs(exo.currentPosition - audioPos)
            if (forceSeek || (pausedDrift > 40L && now - lastSeekAt > 120L)) {
                seek(exo, audioPos)
            }
            if (!audio.playWhenReady) {
                // Truly paused: align the exact frame once, then stop the polling loop to save battery.
                syncJob?.cancel()
                syncJob = null
                return IDLE_SYNC_MS
            }
            return SYNC_EVERY_MS
        }
        exo.playWhenReady = true
        if (exo.playbackState == Player.STATE_ENDED) {
            // A seek backward after reaching the end must wake ExoPlayer out of STATE_ENDED.
            if (forceSeek || abs(exo.currentPosition - audioPos) > SEEK_DRIFT_MS) {
                seek(exo, audioPos)
                return SYNC_EVERY_MS
            }
            return IDLE_SYNC_MS
        }
        if (exo.playbackState == Player.STATE_BUFFERING) {
            val bufferingDrift = abs(exo.currentPosition - audioPos)
            if ((forceSeek || bufferingDrift > HARD_RESEEK_DRIFT_MS) && (forceSeek || now - lastSeekAt > 400L)) {
                seek(exo, audioPos)
            } else if (bufferingSinceMs > 0L && now - bufferingSinceMs > BUFFER_STALL_RELOAD_MS) {
                TrackLog.w(TAG, "video: buffer stalled after seek; reloading stream", about = id)
                streams.remove(id)
                load(id)
            }
            return SYNC_EVERY_MS
        }
        val drift = exo.currentPosition - audioPos
        if (forceSeek || abs(drift) > SEEK_DRIFT_MS) {
            if (forceSeek || now - lastSeekAt > SEEK_COOLDOWN_MS) seek(exo, audioPos)
            return SYNC_EVERY_MS
        }
        // Catch up gently over ~2s when real drift > 120ms; stay at exact speed otherwise.
        val nudge = if (abs(drift) > IGNORE_DRIFT_MS) (-drift / 2_000f).coerceIn(-0.04f, 0.04f) else 0f
        setSpeed(exo, speed * (1f + nudge))
        return if (abs(drift) > IGNORE_DRIFT_MS) SYNC_EVERY_MS else IDLE_SYNC_MS
    }

    private fun seek(exo: ExoPlayer, positionMs: Long) {
        val now = System.currentTimeMillis()
        lastSeekAt = now
        bufferingSinceMs = if (exo.playbackState == Player.STATE_BUFFERING) now else 0L
        exo.seekTo(positionMs.coerceAtLeast(0L))
    }

    private fun setSpeed(exo: ExoPlayer, speed: Float) {
        if (abs(exo.playbackParameters.speed - speed) > 0.005f) {
            exo.playbackParameters = PlaybackParameters(speed)
        }
    }

    /** Degenerate aspect threshold; keeps portrait 9:16 Shorts working cleanly. */
    private const val MIN_VIDEO_ASPECT = 0.25f

    /** Where Auto opens, as on the web player: the top of YouTube's H.264 ladder. */
    private const val AUTO_HEIGHT = 1080
    private const val METERED_HEIGHT = 480
    private const val KEY_QUALITY = "quality"

    /** The same as the audio's: googlevideo's ways of refusing a URL. */
    private val REFUSAL_CODES = setOf(403, 404, 410)

    /** Allow stepping through all Morphe clients before giving up picture playback. */
    private const val MAX_REFUSED_CLIENTS = 8
}

/**
 * Where the playing music video shows: [videoId]'s picture, fitted into or
 * cropped to these bounds. Shows nothing until a frame of that video has
 * landed here, so a caller keeps its still artwork underneath and the picture
 * fades in over it. Holds the picture only while the app is on screen.
 */
@OptIn(UnstableApi::class)
@Composable
internal fun AndroidMusicVideo(
    videoId: String,
    fit: Boolean,
    onRenderedChanged: (Boolean) -> Unit,
    modifier: Modifier,
    /** Which surface wins when two are mounted: the full player's, over the mini player's. */
    priority: Int = 1,
) {
    val activeOnScreen = rememberIsForeground()
    var view by remember { mutableStateOf<TextureView?>(null) }
    DisposableEffect(view, activeOnScreen, priority) {
        val target = view
        val release = if (target != null && activeOnScreen) MusicVideoEngine.claim(target, priority) else null
        onDispose { release?.invoke() }
    }

    val shown by MusicVideoEngine.shownVideoId.collectAsStateWithLifecycle()
    val frameOn by MusicVideoEngine.frameOn.collectAsStateWithLifecycle()
    val aspect by MusicVideoEngine.aspect.collectAsStateWithLifecycle()
    val rendered = view != null && frameOn === view && shown == videoId
    val playing by MusicVideoEngine.playing.collectAsStateWithLifecycle()

    // A video being watched keeps the screen awake, as any video player does —
    // only while foregrounded, playing, and reaching its active surface.
    val awake = rendered && playing && activeOnScreen && priority > 0
    DisposableEffect(view, awake) {
        view?.keepScreenOn = awake
        onDispose { view?.keepScreenOn = false }
    }

    val report by rememberUpdatedState(onRenderedChanged)
    LaunchedEffect(rendered) { report(rendered) }
    DisposableEffect(Unit) { onDispose { report(false) } }

    val alpha by animateFloatAsState(
        targetValue = if (rendered) 1f else 0f,
        animationSpec = tween(durationMillis = 320),
        label = "musicVideoAlpha",
    )

    Box(modifier.clipToBounds(), contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { context ->
                TextureView(context).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    // Blend rather than punch a hole: the still art stays
                    // visible underneath for the length of the fade.
                    isOpaque = false
                    this.alpha = 0f
                    view = this
                }
            },
            update = { it.alpha = alpha },
            onRelease = { if (view === it) view = null },
            // The picture at its own shape: letterboxed into the bounds, or
            // overflowing them and cropped by the clip above.
            modifier = Modifier.layout { measurable, constraints ->
                val width = constraints.maxWidth
                val height = if (constraints.hasBoundedHeight) {
                    constraints.maxHeight
                } else {
                    (width / aspect).roundToInt()
                }
                val boundsAspect = width.toFloat() / height.coerceAtLeast(1)
                val wider = boundsAspect > aspect
                val (w, h) = if (wider == fit) {
                    (height * aspect).roundToInt() to height
                } else {
                    width to (width / aspect).roundToInt()
                }
                val placeable = measurable.measure(Constraints.fixed(w.coerceAtLeast(1), h.coerceAtLeast(1)))
                layout(width, height) {
                    placeable.place((width - w) / 2, (height - h) / 2)
                }
            },
        )
    }
}
