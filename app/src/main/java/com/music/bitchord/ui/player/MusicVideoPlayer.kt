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
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.innertube.MorpheStreamResolver
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.MusicOnlyPlayback
import com.music.bitchord.ui.rememberIsForeground
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Single-player video surface, stream resolution, and quality coordinator bound directly to
 * [com.music.bitchord.playback.PlaybackService]'s unified [ExoPlayer].
 *
 * Audio and video share the exact same [ExoPlayer] clock, seek target, playback speed, and
 * buffering lifecycle — eliminating dual-player A/V drift on music videos and live performances.
 * When no video surface is active (background, screen off, or no mounted surface),
 * `C.TRACK_TYPE_VIDEO` is disabled so video decoding and bandwidth stop while audio continues.
 */
object MusicVideoEngine {

    private const val TAG = "MusicVideo"

    /** A googlevideo URL lives ~6 hours; cached stream descriptors stay valid well inside that. */
    private const val STREAM_TTL_MS = 60 * 60 * 1000L

    /** Debounces surface handoffs (full player <-> mini player / rotation) before disabling video. */
    private const val SURFACE_DISABLE_GRACE_MS = 350L

    private const val MIN_VIDEO_ASPECT = 0.25f
    private const val AUTO_HEIGHT = 1080
    private const val METERED_HEIGHT = 480
    private const val KEY_QUALITY = "quality"
    private const val MAX_REFUSED_CLIENTS = 8
    private val REFUSAL_CODES = setOf(403, 404, 410)

    private val scope = MainScope()

    private class Surface(val view: TextureView, val priority: Int)

    private val surfaces = ArrayList<Surface>()
    private var servicePlayer: ExoPlayer? = null
    private var reloadCurrentVideoCallback: ((String) -> Unit)? = null
    private var boundView: TextureView? = null
    private var prewarmedVideoId: String? = null
    private var lastTransitionId: String? = null

    private var disableVideoJob: Job? = null
    private var prewarmExpiryJob: Job? = null
    private var surfaceFallbackFrameJob: Job? = null
    private var prefs: android.content.SharedPreferences? = null

    private data class CachedStream(
        val stream: MorpheStreamResolver.VideoStream,
        val askedCap: Int,
        val cachedAtMs: Long,
    )

    private val streams = ConcurrentHashMap<String, CachedStream>()
    private val noPicture = ConcurrentHashMap.newKeySet<String>()
    private val refused = ConcurrentHashMap<String, MutableSet<String>>()
    private val stepDown = ConcurrentHashMap.newKeySet<String>()
    private val loadedProfiles = ConcurrentHashMap<String, String>()
    private val loadedCaps = ConcurrentHashMap<String, Int>()

    private val _shownVideoId = MutableStateFlow<String?>(null)

    /** Video ID whose frames are actively drawing on screen. */
    val shownVideoId: StateFlow<String?> = _shownVideoId.asStateFlow()

    private val _frameOn = MutableStateFlow<TextureView?>(null)

    /** Surface that has received frames for the active video. */
    internal val frameOn: StateFlow<TextureView?> = _frameOn.asStateFlow()

    private val _quality = MutableStateFlow(MusicVideoQualityUi())

    /** Available heights, held user override, and active rendered height. */
    val quality: StateFlow<MusicVideoQualityUi> = _quality.asStateFlow()

    private val _playing = MutableStateFlow(false)

    /** Whether the unified player is actively playing (keeps screen awake during video). */
    val playing: StateFlow<Boolean> = _playing.asStateFlow()

    private val _aspect = MutableStateFlow(16f / 9f)

    /** Video display aspect ratio (`width * pixelWidthHeightRatio / height`). */
    val aspect: StateFlow<Float> = _aspect.asStateFlow()

    private fun top(): TextureView? =
        surfaces.lastOrNull { s -> surfaces.none { it.priority > s.priority } }?.view

    init {
        scope.launch {
            MorpheStreamResolver.sessionGeneration.drop(1).collect {
                noPicture.clear()
                streams.clear()
                refused.clear()
                loadedProfiles.clear()
                loadedCaps.clear()
                servicePlayer?.currentMediaItem?.mediaId?.let { id ->
                    reloadCurrentVideoCallback?.invoke(id)
                }
            }
        }
    }

    private val serviceListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val newId = mediaItem?.mediaId
            val sameId = newId != null && newId == lastTransitionId
            lastTransitionId = newId
            if (!sameId) {
                prewarmedVideoId = prewarmedVideoId?.takeIf { it == newId }
                _shownVideoId.value = null
                _frameOn.value = null
                _aspect.value = 16f / 9f
                _quality.value = _quality.value.copy(heights = emptyList(), activeHeight = null)
            }
            val exo = servicePlayer ?: return
            if (surfaces.isNotEmpty() || (newId != null && prewarmedVideoId == newId)) {
                setVideoTrackDisabled(exo, disabled = false)
                top()?.let { bindSurface(exo, it) }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _playing.value = isPlaying
        }

        override fun onRenderedFirstFrame() {
            val id = servicePlayer?.currentMediaItem?.mediaId ?: return
            _frameOn.value = top() ?: boundView
            _shownVideoId.value = id
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            val width = videoSize.width * videoSize.pixelWidthHeightRatio
            if (width > 0f && videoSize.height > 0) {
                _aspect.value = width / videoSize.height
                _quality.value = _quality.value.copy(
                    activeHeight = MorpheStreamResolver.standardVideoQualityHeight(videoSize.width, videoSize.height),
                )
            }
        }
    }

    /** Called by [com.music.bitchord.playback.PlaybackService] when its active [ExoPlayer] starts or swaps. */
    fun attachServicePlayer(player: ExoPlayer, onReloadVideo: (String) -> Unit) {
        if (servicePlayer === player) {
            reloadCurrentVideoCallback = onReloadVideo
            return
        }
        servicePlayer?.let { old ->
            old.removeListener(serviceListener)
            boundView?.let { view -> old.clearVideoTextureView(view) }
        }
        boundView = null
        servicePlayer = player
        reloadCurrentVideoCallback = onReloadVideo
        lastTransitionId = player.currentMediaItem?.mediaId
        _playing.value = player.isPlaying
        player.addListener(serviceListener)
        if (surfaces.isNotEmpty() || prewarmedVideoId != null) {
            setVideoTrackDisabled(player, disabled = false)
            top()?.let { bindSurface(player, it) }
        } else {
            setVideoTrackDisabled(player, disabled = true)
        }
    }

    /** Called by [com.music.bitchord.playback.PlaybackService] during teardown. */
    fun detachServicePlayer(player: ExoPlayer) {
        if (servicePlayer !== player) return
        disableVideoJob?.cancel()
        disableVideoJob = null
        prewarmExpiryJob?.cancel()
        prewarmExpiryJob = null
        surfaceFallbackFrameJob?.cancel()
        surfaceFallbackFrameJob = null
        prewarmedVideoId = null
        player.removeListener(serviceListener)
        boundView?.let { old -> player.clearVideoTextureView(old) }
        boundView = null
        servicePlayer = null
        reloadCurrentVideoCallback = null
        _playing.value = false
        _frameOn.value = null
        _shownVideoId.value = null
    }

    /** Ensures `C.TRACK_TYPE_VIDEO` is enabled while opening a video even before surface mount. */
    fun prewarmForVideo(context: Context, videoId: String) {
        ensurePrefs(context.applicationContext)
        if (videoId in noPicture || !MusicOnlyPlayback.showsPicture(videoId)) return
        disableVideoJob?.cancel()
        disableVideoJob = null
        prewarmedVideoId = videoId
        prewarmExpiryJob?.cancel()
        prewarmExpiryJob = scope.launch {
            delay(4_000L)
            if (prewarmedVideoId == videoId) {
                prewarmedVideoId = null
                if (surfaces.isEmpty()) {
                    servicePlayer?.let { setVideoTrackDisabled(it, disabled = true) }
                }
            }
        }
        servicePlayer?.let { setVideoTrackDisabled(it, disabled = false) }
        MorpheStreamResolver.prewarmVideo(videoId, capFor(videoId))
    }

    /** Binds [view] to the service player while on screen and disables video decode when all surfaces leave. */
    internal fun claim(view: TextureView, priority: Int): () -> Unit {
        ensurePrefs(view.context.applicationContext)
        disableVideoJob?.cancel()
        disableVideoJob = null
        prewarmExpiryJob?.cancel()
        prewarmExpiryJob = null
        prewarmedVideoId = null
        surfaces.removeAll { it.view === view }
        surfaces += Surface(view, priority)
        val exo = servicePlayer
        if (exo != null) {
            setVideoTrackDisabled(exo, disabled = false)
            if (top() === view) {
                bindSurface(exo, view)
                repaintIfPaused(exo)
            }
        }
        return release@{
            val wasTop = top() === view
            surfaces.removeAll { it.view === view }
            if (!wasTop && boundView !== view) return@release
            disableVideoJob?.cancel()
            disableVideoJob = scope.launch {
                delay(SURFACE_DISABLE_GRACE_MS)
                val next = top()
                val activeExo = servicePlayer
                if (next != null && activeExo != null) {
                    setVideoTrackDisabled(activeExo, disabled = false)
                    if (boundView !== next) {
                        bindSurface(activeExo, next)
                        repaintIfPaused(activeExo)
                    }
                } else {
                    if (_frameOn.value === view || _frameOn.value === boundView) {
                        _frameOn.value = null
                    }
                    _shownVideoId.value = null
                    boundView?.let { old -> activeExo?.clearVideoTextureView(old) }
                    boundView = null
                    if (surfaces.isEmpty() && prewarmedVideoId == null && activeExo != null) {
                        setVideoTrackDisabled(activeExo, disabled = true)
                    }
                }
            }
        }
    }

    fun setQuality(height: Int?) {
        prefs?.edit()?.apply {
            if (height == null) remove(KEY_QUALITY) else putInt(KEY_QUALITY, height)
        }?.apply()
        _quality.value = _quality.value.copy(held = height)
        val id = servicePlayer?.currentMediaItem?.mediaId ?: return
        streams.remove(id)
        stepDown.remove(id)
        reloadCurrentVideoCallback?.invoke(id)
    }

    fun onNetworkVideoSettingChanged() {
        if (_quality.value.held != null) return
        val id = servicePlayer?.currentMediaItem?.mediaId ?: return
        streams.remove(id)
        stepDown.remove(id)
        reloadCurrentVideoCallback?.invoke(id)
    }

    fun hasNoPicture(videoId: String): Boolean = videoId in noPicture

    fun invalidateStream(videoId: String? = null) {
        if (videoId == null) {
            streams.clear()
        } else {
            streams.remove(videoId)
        }
    }

    fun trimMemory(aggressive: Boolean = false) {
        val activeId = servicePlayer?.currentMediaItem?.mediaId
        if (aggressive) {
            streams.entries.removeAll { it.key != activeId }
            loadedProfiles.entries.removeAll { it.key != activeId }
            loadedCaps.entries.removeAll { it.key != activeId }
            refused.entries.removeAll { it.key != activeId }
            noPicture.clear()
            stepDown.clear()
        } else {
            if (streams.size > 16) streams.entries.removeAll { it.key != activeId }
            if (refused.size > 24) refused.entries.removeAll { it.key != activeId }
            if (loadedProfiles.size > 32) loadedProfiles.entries.removeAll { it.key != activeId }
            if (loadedCaps.size > 32) loadedCaps.entries.removeAll { it.key != activeId }
            if (noPicture.size > 48) noPicture.clear()
            if (stepDown.size > 32) stepDown.clear()
        }
    }

    /** Resolves cached or fresh video + paired audio stream for [PlaybackService]. Safe off main thread. */
    suspend fun resolveVideoForPlayback(videoId: String): MorpheStreamResolver.VideoStream? {
        if (videoId in noPicture) return null
        val cap = capFor(videoId)
        loadedCaps[videoId] = cap
        cachedStream(videoId, cap)?.let { cached ->
            cached.profileId?.let { loadedProfiles[videoId] = it } ?: loadedProfiles.remove(videoId)
            publishResolvedUi(videoId, cached)
            return cached
        }
        val skip = refused[videoId].orEmpty().toSet()
        val resolved = MorpheStreamResolver.extractVideo(videoId, cap, skip) ?: return null
        if (resolved.aspect < MIN_VIDEO_ASPECT) {
            noPicture += videoId
            return null
        }
        while (streams.size >= 8) {
            val oldestKey = streams.entries.minByOrNull { it.value.cachedAtMs }?.key ?: break
            streams.remove(oldestKey)
        }
        streams[videoId] = CachedStream(resolved, cap, System.currentTimeMillis())
        resolved.profileId?.let { loadedProfiles[videoId] = it } ?: loadedProfiles.remove(videoId)
        publishResolvedUi(videoId, resolved)
        return resolved
    }

    fun cachedStreamForPlayback(videoId: String): MorpheStreamResolver.VideoStream? {
        if (videoId in noPicture) return null
        val cap = capFor(videoId)
        return cachedStream(videoId, cap)?.also { cached ->
            loadedCaps[videoId] = cap
            cached.profileId?.let { loadedProfiles[videoId] = it } ?: loadedProfiles.remove(videoId)
            publishResolvedUi(videoId, cached)
        }
    }

    /** Records HTTP refusal / high-cap decoder fallback so [PlaybackService] retries cleanly. */
    fun onPlaybackError(videoId: String, error: PlaybackException): Boolean {
        streams.remove(videoId)
        val profile = loadedProfiles[videoId]
        val isRefusal = generateSequence<Throwable>(error) { it.cause }
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .any { it.responseCode in REFUSAL_CODES }
        if (profile != null && isRefusal) {
            val skip = refused.getOrPut(videoId) { ConcurrentHashMap.newKeySet() }
            if (skip.add(profile) && skip.size <= MAX_REFUSED_CLIENTS) {
                TrackLog.w(TAG, "video: $profile refused; asking next client", about = videoId)
                return true
            }
        }
        val cap = loadedCaps[videoId] ?: AUTO_HEIGHT
        if (cap > AUTO_HEIGHT && stepDown.add(videoId)) {
            TrackLog.w(TAG, "video: stepping down from ${cap}p to ${AUTO_HEIGHT}p after error", about = videoId)
            return true
        }
        return false
    }

    private fun publishResolvedUi(videoId: String, stream: MorpheStreamResolver.VideoStream) {
        scope.launch {
            if (servicePlayer?.currentMediaItem?.mediaId != videoId) return@launch
            if (stream.aspect > 0f) _aspect.value = stream.aspect
            _quality.value = _quality.value.copy(
                heights = stream.heights,
                activeHeight = stream.height,
            )
        }
    }

    private fun bindSurface(exo: ExoPlayer, view: TextureView) {
        if (boundView === view) return
        boundView?.let { old -> exo.clearVideoTextureView(old) }
        surfaceFallbackFrameJob?.cancel()
        _frameOn.value = null
        boundView = view
        exo.setVideoTextureView(view)
        // Media3 doesn't always re-fire onRenderedFirstFrame after a live surface swap while READY.
        surfaceFallbackFrameJob = scope.launch {
            delay(40L)
            val id = exo.currentMediaItem?.mediaId ?: return@launch
            if (boundView === view &&
                _frameOn.value !== view &&
                (exo.playbackState == Player.STATE_READY || exo.playbackState == Player.STATE_ENDED) &&
                exo.videoSize.width > 0
            ) {
                if (_shownVideoId.value != id) _shownVideoId.value = id
                _frameOn.value = view
            }
        }
    }

    private fun repaintIfPaused(exo: ExoPlayer) {
        if (!exo.playWhenReady && exo.playbackState == Player.STATE_READY) {
            exo.seekTo(exo.currentPosition)
        }
    }

    private fun setVideoTrackDisabled(exo: ExoPlayer, disabled: Boolean) {
        val params = exo.trackSelectionParameters
        if (params.disabledTrackTypes.contains(C.TRACK_TYPE_VIDEO) == disabled) return
        exo.trackSelectionParameters = params.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, disabled)
            .build()
    }

    private fun ensurePrefs(appContext: Context) {
        if (prefs != null) return
        prefs = appContext.getSharedPreferences("music_video", Context.MODE_PRIVATE).also { stored ->
            val held = stored.getInt(KEY_QUALITY, 0).takeIf { it > 0 }
            _quality.value = _quality.value.copy(held = held)
        }
    }

    private fun capFor(videoId: String): Int {
        val metered = AppSettings.meteredConnection.value == true
        val configured = if (metered) METERED_HEIGHT else AUTO_HEIGHT
        val held = _quality.value.held ?: return configured
        return if (videoId in stepDown) minOf(held, AUTO_HEIGHT) else held
    }

    private fun cachedStream(videoId: String, cap: Int): MorpheStreamResolver.VideoStream? {
        val entry = streams[videoId] ?: return null
        if (entry.askedCap != cap || System.currentTimeMillis() - entry.cachedAtMs > STREAM_TTL_MS) {
            streams.remove(videoId)
            return null
        }
        return entry.stream
    }
}

/**
 * Where the playing music video shows: [videoId]'s picture, fitted into or
 * cropped to these bounds. Shows nothing until a frame of that video has
 * landed here, so a caller keeps its still artwork underneath and the picture
 * fades in over it. Holds the video track only while the app is on screen.
 */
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

    // A video being watched keeps the screen awake, only while foregrounded, playing, and on top.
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
                    isOpaque = false
                    this.alpha = 0f
                    tag = videoId
                    // Clear any stale TextureView crop matrix left over after rotation.
                    addOnLayoutChangeListener { _, l, t, r, bt, ol, ot, or, ob ->
                        if (r - l != or - ol || bt - t != ob - ot) {
                            setTransform(null)
                            post {
                                requestLayout()
                                invalidate()
                            }
                        }
                    }
                    view = this
                }
            },
            update = {
                val idChanged = it.tag != videoId
                it.tag = videoId
                it.alpha = alpha
                val opaque = alpha >= 0.999f
                if (it.isOpaque != opaque) it.isOpaque = opaque
                if (idChanged) {
                    it.setTransform(null)
                    it.invalidate()
                }
            },
            onRelease = {
                it.keepScreenOn = false
                if (view === it) view = null
            },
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
