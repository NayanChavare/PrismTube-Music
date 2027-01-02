package com.music.bitchord.playback

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.CompositeMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.CmcdConfiguration
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.util.ReleasableExecutor
import androidx.media3.extractor.text.SubtitleParser
import com.google.common.base.Supplier
import com.music.bitchord.data.Http
import com.music.bitchord.data.innertube.MorpheStreamResolver
import com.music.bitchord.ui.player.MusicVideoEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * Single [MediaSource.Factory] backing [PlaybackService]'s unified [androidx.media3.exoplayer.ExoPlayer].
 *
 * Online music videos and live performances resolve paired video + audio streams via
 * [MorpheStreamResolver.extractVideo] and construct a single timeline ([MergingMediaSource],
 * [DashMediaSource], or [HlsMediaSource]) so video and audio share one media clock, seek target,
 * playback speed, and buffering state. Audio-only tracks, local files, SMB/WebDAV, DSD, downloads,
 * and music-only conversions delegate straight to [audioDelegate].
 */
@UnstableApi
internal class UnifiedMediaSourceFactory(
    private val scope: CoroutineScope,
    private val audioDelegate: DefaultMediaSourceFactory,
) : MediaSource.Factory {

    private var loadErrorPolicy: LoadErrorHandlingPolicy? = null

    override fun setCmcdConfigurationFactory(
        cmcdConfigurationFactory: CmcdConfiguration.Factory,
    ): MediaSource.Factory {
        audioDelegate.setCmcdConfigurationFactory(cmcdConfigurationFactory)
        return this
    }

    override fun setDrmSessionManagerProvider(
        drmSessionManagerProvider: DrmSessionManagerProvider,
    ): MediaSource.Factory {
        audioDelegate.setDrmSessionManagerProvider(drmSessionManagerProvider)
        return this
    }

    override fun setLoadErrorHandlingPolicy(
        loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
    ): MediaSource.Factory {
        this.loadErrorPolicy = loadErrorHandlingPolicy
        audioDelegate.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        return this
    }

    override fun setSubtitleParserFactory(
        subtitleParserFactory: SubtitleParser.Factory,
    ): MediaSource.Factory {
        audioDelegate.setSubtitleParserFactory(subtitleParserFactory)
        return this
    }

    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(
        codecsToParseWithinGopSampleDependenciesFlags: Int,
    ): MediaSource.Factory {
        audioDelegate.experimentalSetCodecsToParseWithinGopSampleDependencies(
            codecsToParseWithinGopSampleDependenciesFlags,
        )
        return this
    }

    override fun setDownloadExecutor(
        downloadExecutor: Supplier<ReleasableExecutor>,
    ): MediaSource.Factory {
        audioDelegate.setDownloadExecutor(downloadExecutor)
        return this
    }

    override fun getSupportedTypes(): IntArray = audioDelegate.supportedTypes

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val uri = mediaItem.localConfiguration?.uri
        val song = mediaItem.toSong()
        val videoId = uri?.getQueryParameter("v") ?: mediaItem.mediaId
        if (uri == null ||
            uri.scheme != "bitchord" ||
            !song.isVideo ||
            uri.getQueryParameter(DIRECT_AUDIO_ONLY_PARAM) == "1" ||
            MusicOnlyPlayback.holds(uri) ||
            !MusicOnlyPlayback.showsPicture(videoId) ||
            MusicVideoEngine.hasNoPicture(videoId)
        ) {
            return audioDelegate.createMediaSource(mediaItem)
        }
        return YouTubeVideoMediaSource(
            originalMediaItem = mediaItem,
            scope = scope,
            audioFallbackFactory = audioDelegate,
            loadErrorPolicy = loadErrorPolicy,
        )
    }

    companion object {
        const val DIRECT_AUDIO_ONLY_PARAM = "direct_audio_only"
    }
}

@UnstableApi
private class YouTubeVideoMediaSource(
    private val originalMediaItem: MediaItem,
    private val scope: CoroutineScope,
    private val audioFallbackFactory: DefaultMediaSourceFactory,
    private val loadErrorPolicy: LoadErrorHandlingPolicy?,
) : CompositeMediaSource<Unit>() {

    @Volatile
    private var childSource: MediaSource? = null

    @Volatile
    private var pendingError: IOException? = null

    @Volatile
    private var released = false
    private var resolveJob: Job? = null

    override fun getMediaItem(): MediaItem = originalMediaItem

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        super.prepareSourceInternal(mediaTransferListener)
        released = false
        pendingError = null
        childSource = null

        val uri = originalMediaItem.localConfiguration?.uri
        val videoId = uri?.getQueryParameter("v") ?: originalMediaItem.mediaId
        if (videoId.isBlank()) {
            pendingError = IOException("Missing video id for $uri")
            return
        }

        MusicVideoEngine.cachedStreamForPlayback(videoId)?.let { cached ->
            val built = buildChildMediaSource(cached)
            childSource = built
            prepareChildSource(Unit, built)
            return
        }

        val playbackLooper = Looper.myLooper() ?: Looper.getMainLooper()
        val playbackHandler = Handler(playbackLooper)
        resolveJob?.cancel()
        resolveJob = scope.launch(Dispatchers.IO) {
            var resolvedStream: MorpheStreamResolver.VideoStream? = null
            var resolutionFailure: Throwable? = null
            try {
                resolvedStream = MusicVideoEngine.resolveVideoForPlayback(videoId)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                resolutionFailure = t
            }
            if (released) return@launch

            playbackHandler.post {
                if (released) return@post
                if (resolutionFailure != null) {
                    pendingError = (resolutionFailure as? IOException) ?: IOException(resolutionFailure)
                    return@post
                }
                if (resolvedStream != null) {
                    val built = buildChildMediaSource(resolvedStream)
                    childSource = built
                    prepareChildSource(Unit, built)
                } else if (MorpheStreamResolver.lastBotBlocked.value) {
                    pendingError = IOException("YouTube blocked anonymous playback. Sign in or switch client in Settings.")
                } else {
                    val fallbackUri = (uri ?: Uri.parse("bitchord://watch?v=$videoId"))
                        .buildUpon()
                        .appendQueryParameter(UnifiedMediaSourceFactory.DIRECT_AUDIO_ONLY_PARAM, "1")
                        .build()
                    val fallbackItem = originalMediaItem.buildUpon().setUri(fallbackUri).build()
                    val fallbackSource = audioFallbackFactory.createMediaSource(fallbackItem)
                    childSource = fallbackSource
                    prepareChildSource(Unit, fallbackSource)
                }
            }
        }
    }

    override fun maybeThrowSourceInfoRefreshError() {
        pendingError?.let { throw it }
        super.maybeThrowSourceInfoRefreshError()
    }

    override fun createPeriod(
        id: MediaSource.MediaPeriodId,
        allocator: Allocator,
        startPositionUs: Long,
    ): MediaPeriod = requireNotNull(childSource).createPeriod(id, allocator, startPositionUs)

    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        childSource?.releasePeriod(mediaPeriod)
    }

    override fun onChildSourceInfoRefreshed(
        childSourceId: Unit,
        mediaSource: MediaSource,
        newTimeline: Timeline,
    ) {
        refreshSourceInfo(PreservedMediaItemTimeline(newTimeline, originalMediaItem))
    }

    override fun releaseSourceInternal() {
        released = true
        resolveJob?.cancel()
        resolveJob = null
        childSource = null
        pendingError = null
        super.releaseSourceInternal()
    }

    private fun buildChildMediaSource(stream: MorpheStreamResolver.VideoStream): MediaSource {
        val httpFactory = OkHttpDataSource.Factory(Http.client).setDefaultRequestProperties(stream.headers)
        val dataFactory = SabrDataSource.Factory(httpFactory)
        val isDash = stream.mimeType.contains("dash", ignoreCase = true) ||
            ".mpd" in stream.url ||
            "/api/manifest/dash" in stream.url
        val isHls = !isDash && (
            stream.isLive ||
                stream.mimeType.contains("mpegURL", ignoreCase = true) ||
                ".m3u8" in stream.url
            )
        val childItem = MediaItem.fromUri(stream.url)
        return when {
            isDash -> DashMediaSource.Factory(dataFactory).apply {
                loadErrorPolicy?.let { setLoadErrorHandlingPolicy(it) }
            }.createMediaSource(childItem)
            isHls -> HlsMediaSource.Factory(dataFactory).apply {
                loadErrorPolicy?.let { setLoadErrorHandlingPolicy(it) }
            }.createMediaSource(childItem)
            else -> {
                val progFactory = ProgressiveMediaSource.Factory(
                    ChunkedDataSource.Factory(dataFactory, STREAM_CHUNK_BYTES),
                ).apply {
                    loadErrorPolicy?.let { setLoadErrorHandlingPolicy(it) }
                }
                val videoSource = progFactory.createMediaSource(childItem)
                val audioUrl = stream.audioUrl
                if (!audioUrl.isNullOrBlank()) {
                    val audioSource = progFactory.createMediaSource(MediaItem.fromUri(audioUrl))
                    MergingMediaSource(videoSource, audioSource)
                } else {
                    videoSource
                }
            }
        }
    }

    private class PreservedMediaItemTimeline(
        timeline: Timeline,
        private val mediaItem: MediaItem,
    ) : ForwardingTimeline(timeline) {
        override fun getWindow(
            windowIndex: Int,
            window: Window,
            defaultPositionProjectionUs: Long,
        ): Window = super.getWindow(windowIndex, window, defaultPositionProjectionUs).apply {
            this.mediaItem = this@PreservedMediaItemTimeline.mediaItem
        }
    }

    private companion object {
        const val STREAM_CHUNK_BYTES = 1L * 1024 * 1024
    }
}
