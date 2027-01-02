package com.music.bitchord.data.innertube

import com.music.bitchord.data.MonotonicClock
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.innertube.potoken.PoTokenGenerator
import com.music.bitchord.data.model.AudioTrackOption
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure Morphe spoofing stream resolver replacing InnerTubeX & NewPipeExtractor.
 *
 * Uses [MorpheClientType] (`TV_SABR` default, configurable via Settings > Miscellaneous)
 * with per-client visitor ID persistence, automatic `pcm2=yes` attestation visitor rotation,
 * [MorpheJavaScript] `n`/`sig` solver, BotGuard PoToken minting, and [SabrProtocol] UMP streams.
 */
object MorpheStreamResolver {

    private const val TAG = "MorpheSpoof"
    private val CIPHER_URL_PARAM_REGEX = Regex("""(?:^|&)url=([^&]+)""")
    private const val YOUTUBE_API = "https://youtubei.googleapis.com/youtubei/v1"
    private const val YOUTUBE_ORIGIN = "https://www.youtube.com"
    private const val MOBILE_YOUTUBE_ORIGIN = "https://m.youtube.com"
    private const val VISITOR_TTL_MS = 30L * 24 * 60 * 60 * 1000
    private const val MIN_VISITOR_ID_AGE_TO_REPLACE_AFTER_BOT_CHECK_MS = 60 * 1000L
    private const val SIGNED_OUT_VISITOR_SUFFIX = "_SIGNED_OUT"
    private const val SABR_COOLDOWN_MS = 5 * 60 * 1000L
    private const val EXCLUDE_MS = 10 * 60 * 1000L
    private const val MAX_REMEMBERED = 64

    class Extracted(
        val videoId: String,
        val url: String,
        val kbps: Int,
        val mimeType: String,
        val loudnessDb: Double?,
        val clientName: String,
        val profileId: String,
        val headers: Map<String, String>,
    )

    data class LiveHlsMatch(
        val url: String,
        val clientType: MorpheClientType,
        val headers: Map<String, String>,
        val loudnessDb: Double?,
        val mimeType: String = "application/x-mpegURL",
    )

    class VideoStream(
        val videoId: String,
        val url: String,
        val width: Int,
        val height: Int,
        val mimeType: String,
        val headers: Map<String, String> = emptyMap(),
        val heights: List<Int> = emptyList(),
        val profileId: String? = null,
        val audioUrl: String? = null,
        val isLive: Boolean = false,
    ) {
        val aspect: Float
            get() = if (isLive && width <= 0) 16f / 9f else if (width > 0 && height > 0) width.toFloat() / height else 0f
    }

    interface ConfigStore {
        fun getString(key: String): String?
        fun putString(key: String, value: String)
    }

    /** Maps raw encoded dimensions to standard YouTube quality tiers (e.g. 1920x960 -> 1080). */
    fun standardVideoQualityHeight(width: Int, height: Int): Int {
        if (width <= 0 || height <= 0) return height
        val short = minOf(width, height)
        val long = maxOf(width, height)
        val tierFromLong = when {
            long >= 7600 -> 4320
            long >= 3800 -> 2160
            long >= 2540 -> 1440
            long >= 1900 -> 1080
            long >= 1270 -> 720
            long >= 848 -> 480
            long >= 632 -> 360
            long >= 420 -> 240
            long >= 250 -> 144
            else -> 0
        }
        val raw = maxOf(short, tierFromLong)
        return when {
            raw >= 3600 -> 4320
            raw >= 1800 -> 2160
            raw >= 1260 -> 1440
            raw >= 900 -> 1080
            raw >= 600 -> 720
            raw >= 420 -> 480
            raw >= 300 -> 360
            raw >= 192 -> 240
            raw > 0 -> 144
            else -> 0
        }
    }

    data class MorpheFormat(
        val itag: Int,
        val url: String,
        val mimeType: String,
        val bitrate: Int,
        val width: Int,
        val height: Int,
        val contentLength: Long,
        val approxDurationMs: Long,
        val lastModified: Long,
        val initStart: Long,
        val initEnd: Long,
        val indexStart: Long,
        val indexEnd: Long,
        val loudnessDb: Double?,
        val audioTrackId: String?,
        val audioTrackName: String?,
        val audioIsDefault: Boolean,
        val xtags: String?,
        val targetDurationSec: Int = 0,
        val maxDvrDurationSec: Int = 0,
        val rawSignatureCipher: String? = null,
    ) {
        val isAudio: Boolean get() = mimeType.startsWith("audio/", ignoreCase = true)
        val isVideo: Boolean get() = mimeType.startsWith("video/", ignoreCase = true)
        /** Effective standard YouTube video quality rung (handles vertical Shorts and wide 2:1 / 2.39:1 videos). */
        val qualityHeight: Int get() = standardVideoQualityHeight(width, height)
        val isOriginalAudio: Boolean
            get() = audioTrackId?.endsWith(".4") == true ||
                audioTrackName?.contains("original", ignoreCase = true) == true ||
                xtags?.contains("acont=original", ignoreCase = true) == true
        val isDubbedAudio: Boolean
            get() = xtags?.contains("acont=dubbed", ignoreCase = true) == true ||
                xtags?.contains("acont=dubbed-auto", ignoreCase = true) == true

        /** Prefer hardware-friendly codecs (H.264 / VP9) before heavy software-decoded AV1. */
        fun codecPriority(targetHeight: Int): Int {
            val m = mimeType.lowercase(Locale.ROOT)
            return if (targetHeight <= 1080) {
                when {
                    "avc1" in m || "h264" in m -> 3
                    "vp9" in m || "vp09" in m -> 2
                    "av01" in m -> 1
                    else -> 0
                }
            } else {
                when {
                    "vp9" in m || "vp09" in m -> 3
                    "avc1" in m || "h264" in m -> 2
                    "av01" in m -> 1
                    else -> 0
                }
            }
        }
    }

    data class ClientFetchResult(
        val clientType: MorpheClientType,
        val visitorData: String?,
        val serverAbrStreamingUrl: String?,
        val ustreamerConfig: ByteArray?,
        val poTokenBytes: ByteArray?,
        val hlsManifestUrl: String?,
        val dashManifestUrl: String? = null,
        val formats: List<MorpheFormat>,
        val isLive: Boolean = false,
        val permanentError: String? = null,
        val botBlocked: Boolean = false,
        val signedOutLoginRequired: Boolean = false,
        val signedInAuthRejected: Boolean = false,
        val streamingPoToken: String? = null,
        val requiresJsUrlSolve: Boolean = false,
    )

    @Volatile
    var preferredClient: () -> MorpheClientType = { MorpheClientType.TV_SABR }

    @Volatile
    var spoofingEnabled: () -> Boolean = { true }

    @Volatile
    var allowDirectDownloadFallback: Boolean = true

    private var store: ConfigStore? = null
    private var poTokenGenerator: PoTokenGenerator? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val visitorCache = ConcurrentHashMap<String, Pair<String, Long>>()
    private val minted = ConcurrentHashMap<String, Extracted>()
    private val excluded = ConcurrentHashMap<String, ConcurrentHashMap<String, Long>>()
    private val pairedAudioCache = ConcurrentHashMap<String, Pair<Extracted, Long>>()
    private val resolvedVideoCache = ConcurrentHashMap<String, Pair<VideoStream, Long>>()
    private val inFlightVideo = ConcurrentHashMap<String, Deferred<VideoStream?>>()
    private val audioTracksCache = ConcurrentHashMap<String, List<AudioTrackOption>>()
    private val preferredAudioTracks = ConcurrentHashMap<String, String>()
    private val clientFetchCache = ConcurrentHashMap<String, Pair<ClientFetchResult, Long>>()
    private val inFlightClientFetch = ConcurrentHashMap<String, Deferred<ClientFetchResult?>>()
    private val liveHlsCache = ConcurrentHashMap<String, Pair<LiveHlsMatch, Long>>()
    private val liveHeadersByVideoId = ConcurrentHashMap<String, Pair<String, Map<String, String>>>()
    private const val CLIENT_FETCH_TTL_MS = 30_000L
    private const val FAILED_CLIENT_FETCH_TTL_MS = 5_000L
    private val clientCooldownUntilMs = ConcurrentHashMap<MorpheClientType, Long>()
    @Volatile
    private var anonymousBotBlockedUntilMs: Long = 0L
    @Volatile
    private var tvCookieRejected: Boolean = false
    private const val ANONYMOUS_COOLDOWN_MS = 90_000L

    private val _lastBotBlocked = MutableStateFlow(false)
    val lastBotBlocked: StateFlow<Boolean> = _lastBotBlocked.asStateFlow()

    private val _sessionGeneration = MutableStateFlow(0)
    val sessionGeneration: StateFlow<Int> = _sessionGeneration.asStateFlow()

    private val _liveVideoIds = MutableStateFlow<Set<String>>(emptySet())
    val liveVideoIds: StateFlow<Set<String>> = _liveVideoIds.asStateFlow()

    private val http = HttpClient(OkHttp) {
        engine { preconfigured = com.music.bitchord.data.Http.transportClient }
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true; explicitNulls = false })
        }
        install(HttpTimeout) {
            requestTimeoutMillis = 12_000
            connectTimeoutMillis = 8_000
            socketTimeoutMillis = 10_000
        }
        expectSuccess = false
    }

    fun init(
        filesDir: File,
        configStore: ConfigStore,
        poTokens: PoTokenGenerator?,
        jsSolver: MorpheJavaScript.ChallengeSolver,
    ) {
        store = configStore
        poTokenGenerator = poTokens
        MorpheJavaScript.init(filesDir, jsSolver)
        loadVisitorCache()
        // Player JS and visitor IDs are loaded lazily on first actual stream resolve
        // so app startup makes zero unprompted network/JS/IO calls.
    }

    fun preferredAudioTrack(videoId: String): String? = preferredAudioTracks[videoId]

    fun setPreferredAudioTrack(videoId: String, trackId: String?) {
        if (trackId.isNullOrBlank()) {
            preferredAudioTracks.remove(videoId)
        } else {
            if (preferredAudioTracks.size >= MAX_REMEMBERED * 2) preferredAudioTracks.clear()
            preferredAudioTracks[videoId] = trackId
        }
        pairedAudioCache.remove(videoId)
        minted.entries.removeAll { it.value.videoId == videoId }
    }

    suspend fun signatureTimestamp(): Int? = MorpheJavaScript.getSignatureTimestamp()

    fun headersFor(url: String): Map<String, String>? =
        minted[url]?.headers ?: if (SabrProtocol.isSabrUri(url)) emptyMap() else null

    fun liveHeadersFor(videoId: String): Map<String, String>? =
        liveHeadersByVideoId[videoId]?.second

    fun onRefusedLiveVideo(videoId: String): Boolean {
        val active = liveHeadersByVideoId.remove(videoId)
        liveHlsCache.remove(videoId)
        LiveDashProtocol.forget(videoId)
        pairedAudioCache.remove(videoId)
        minted.entries.removeAll { it.value.videoId == videoId }
        clientFetchCache.keys.removeAll { it.startsWith("$videoId:") }
        if (active != null) {
            exclude(videoId, active.first)
            return true
        }
        return false
    }

    fun onRefused(url: String): String? {
        val handle = SabrProtocol.handleForUri(url)
        if (handle != null) {
            handle.failed = true
            exclude(handle.videoId, handle.clientType.name)
            return handle.videoId
        }
        val refused = minted.remove(url) ?: return null
        exclude(refused.videoId, refused.profileId)
        return refused.videoId
    }

    fun exclude(videoId: String, profileId: String) {
        TrackLog.w(TAG, "$profileId refused $videoId; excluding for 10m", about = videoId)
        liveHlsCache.remove(videoId)
        liveHeadersByVideoId.remove(videoId)
        LiveDashProtocol.forget(videoId)
        pairedAudioCache.remove(videoId)
        resolvedVideoCache.keys.removeAll { it.startsWith("$videoId:") }
        minted.entries.removeAll { it.value.videoId == videoId && it.value.profileId == profileId }
        excluded.getOrPut(videoId) { ConcurrentHashMap() }[profileId] = MonotonicClock.nowMs() + EXCLUDE_MS
    }

    fun trimMemory(aggressive: Boolean = false) {
        val now = MonotonicClock.nowMs()
        clientFetchCache.entries.removeAll { now - it.value.second > CLIENT_FETCH_TTL_MS }
        resolvedVideoCache.entries.removeAll { now - it.value.second > CLIENT_FETCH_TTL_MS }
        pairedAudioCache.entries.removeAll { now - it.value.second > EXCLUDE_MS }
        liveHlsCache.entries.removeAll { now - it.value.second > EXCLUDE_MS }
        excluded.entries.removeAll { (_, map) ->
            map.entries.removeAll { it.value <= now }
            map.isEmpty()
        }
        visitorCache.entries.removeAll { now - it.value.second > VISITOR_TTL_MS }
        if (aggressive) {
            clientFetchCache.clear()
            resolvedVideoCache.clear()
            pairedAudioCache.clear()
            audioTracksCache.clear()
            liveHlsCache.clear()
            liveHeadersByVideoId.clear()
            excluded.clear()
            if (preferredAudioTracks.size > 64) preferredAudioTracks.clear()
            scope.launch { poTokenGenerator?.close() }
        } else {
            if (pairedAudioCache.size > 24) pairedAudioCache.clear()
            if (audioTracksCache.size > 24) audioTracksCache.clear()
            if (liveHlsCache.size > 24) liveHlsCache.clear()
            if (liveHeadersByVideoId.size > 24) liveHeadersByVideoId.clear()
            if (excluded.size > 32) excluded.clear()
            if (preferredAudioTracks.size > 128) preferredAudioTracks.clear()
        }
    }

    fun onSessionChanged() {
        excluded.clear()
        minted.clear()
        pairedAudioCache.clear()
        resolvedVideoCache.clear()
        audioTracksCache.clear()
        clientFetchCache.clear()
        liveHlsCache.clear()
        liveHeadersByVideoId.clear()
        _liveVideoIds.value = emptySet()
        LiveDashProtocol.clearAll()
        clientCooldownUntilMs.clear()
        anonymousBotBlockedUntilMs = 0L
        tvCookieRejected = false
        SabrProtocol.clearAll()
        _lastBotBlocked.value = false
        _sessionGeneration.update { it + 1 }
    }

    private fun excludedFor(videoId: String): Set<String> {
        val entries = excluded[videoId] ?: return emptySet()
        val now = MonotonicClock.nowMs()
        entries.entries.removeAll { it.value <= now }
        if (entries.isEmpty()) {
            excluded.remove(videoId)
            return emptySet()
        }
        return entries.keys.toSet()
    }

    /**
     * Resolves an audio stream using Morphe clients. When [allowSabr] is false (e.g. direct
     * file downloads via HTTP Range), SABR-only clients are skipped so a direct HTTP URL is returned.
     */
    suspend fun extractAudio(
        videoId: String,
        maxKbps: Int,
        skipClients: Set<String> = emptySet(),
        requireM4a: Boolean = false,
        allowSabr: Boolean = true,
    ): Extracted? {
        val preferredTrackId = preferredAudioTracks[videoId]
        val excludedSet = excludedFor(videoId) + skipClients
        val canShareVideoResolve = allowSabr && !requireM4a && maxKbps > 64 && skipClients.isEmpty()
        if (canShareVideoResolve) {
            pairedAudioCache.remove(videoId)?.let { (cached, at) ->
                if (MonotonicClock.nowMs() - at <= 30_000L && cached.profileId !in excludedSet) {
                    minted[cached.url] = cached
                    return cached
                }
            }
            inFlightVideo.entries.firstOrNull { it.key.startsWith("$videoId:") }?.value?.let { pending ->
                try { pending.await() } catch (_: Throwable) {}
                pairedAudioCache.remove(videoId)?.let { (cached, at) ->
                    if (MonotonicClock.nowMs() - at <= 30_000L && cached.profileId !in excludedSet) {
                        minted[cached.url] = cached
                        return cached
                    }
                }
            }
        }

        val order = clientOrder(
            skipProfiles = excludedSet,
            requireMultiTrack = !preferredTrackId.isNullOrBlank(),
            allowSabr = allowSabr,
        )
        var lastPermanentError: String? = null
        var sawBotBlock = false
        var signedOutLoginClient: MorpheClientType? = null
        var signedOutLoginVisitorId: String? = null
        val failedTvHtml5 = HashSet<String>()

        var index = 0
        var retriedBotVisitor = false
        var triedLiveResolve = false
        while (index < order.size) {
            val clientType = order[index++]
            if (isClientCooledDown(clientType)) continue
            if (clientType.clientName in failedTvHtml5) continue
            val fetched = fetchClientStreams(videoId, clientType) ?: continue
            if (fetched.permanentError != null) lastPermanentError = fetched.permanentError
            if (fetched.botBlocked) sawBotBlock = true
            if (fetched.signedOutLoginRequired && signedOutLoginClient == null) {
                signedOutLoginClient = clientType
                signedOutLoginVisitorId = fetched.visitorData
            }
            coolDownIfBlocked(clientType, fetched)
            if (fetched.isLive) {
                val directMatch = verifiedLiveMatch(videoId, clientType, fetched)
                    ?: if (!triedLiveResolve) {
                        triedLiveResolve = true
                        resolveLiveHlsStream(videoId, excludedSet)
                    } else null
                if (directMatch != null) {
                    _lastBotBlocked.value = false
                    return recordExtractedLiveAudio(videoId, directMatch)
                }
                if (triedLiveResolve) break
                continue
            }
            if (fetched.formats.isEmpty()) {
                if (clientType.clientName == "TVHTML5") failedTvHtml5 += clientType.clientName
                if (index >= order.size && !retriedBotVisitor && signedOutLoginClient != null) {
                    if (discardBotCheckedVisitorId(signedOutLoginClient, signedOutLoginVisitorId)) {
                        retriedBotVisitor = true
                        invalidateClientCache(videoId, signedOutLoginClient)
                        val retryFetched = fetchClientStreams(videoId, signedOutLoginClient)
                        if (retryFetched != null && retryFetched.formats.isNotEmpty() && !retryFetched.isLive) {
                            val built = buildAudioFromFetch(
                                videoId = videoId,
                                clientType = signedOutLoginClient,
                                fetched = retryFetched,
                                maxKbps = maxKbps,
                                requireM4a = requireM4a,
                                preferredTrackId = preferredTrackId,
                            )
                            if (built != null) return built
                        }
                    }
                }
                continue
            }

            val built = buildAudioFromFetch(
                videoId = videoId,
                clientType = clientType,
                fetched = fetched,
                maxKbps = maxKbps,
                requireM4a = requireM4a,
                preferredTrackId = preferredTrackId,
            )
            if (built != null) return built
        }

        if (!retriedBotVisitor && signedOutLoginClient != null &&
            discardBotCheckedVisitorId(signedOutLoginClient, signedOutLoginVisitorId)
        ) {
            invalidateClientCache(videoId, signedOutLoginClient)
            val retryFetched = fetchClientStreams(videoId, signedOutLoginClient)
            if (retryFetched != null && retryFetched.formats.isNotEmpty() && !retryFetched.isLive) {
                buildAudioFromFetch(
                    videoId = videoId,
                    clientType = signedOutLoginClient,
                    fetched = retryFetched,
                    maxKbps = maxKbps,
                    requireM4a = requireM4a,
                    preferredTrackId = preferredTrackId,
                )?.let { return it }
            }
        }

        _lastBotBlocked.value = sawBotBlock
        if (lastPermanentError != null) {
            throw StreamResolver.PermanentlyUnplayableException(lastPermanentError)
        }
        return null
    }

    private suspend fun buildAudioFromFetch(
        videoId: String,
        clientType: MorpheClientType,
        fetched: ClientFetchResult,
        maxKbps: Int,
        requireM4a: Boolean,
        preferredTrackId: String?,
    ): Extracted? {
        val audioCandidates = selectPreferredAudio(
            fetched.formats
                .filter { it.isAudio && !StreamResolver.isLiveUrl(it.url) }
                .filter { if (requireM4a) it.mimeType.contains("mp4", ignoreCase = true) else true },
            preferredTrackId = preferredTrackId,
        )
        val maxBps = if (maxKbps == Int.MAX_VALUE) Int.MAX_VALUE else maxKbps * 1000
        val picked = audioCandidates
            .filter { it.bitrate <= maxBps }
            .maxByOrNull { it.bitrate }
            ?: audioCandidates.minByOrNull { it.bitrate }
            ?: return null

        val resolvedUrl = if (clientType.requireSABR && picked.url.startsWith("sabr-pending://")) {
            val sabrUrl = fetched.serverAbrStreamingUrl ?: return null
            val handle = SabrProtocol.StreamHandle(
                id = SabrProtocol.createId(),
                videoId = videoId,
                clientType = clientType,
                serverAbrStreamingUrl = sabrUrl,
                ustreamerConfig = fetched.ustreamerConfig,
                poToken = fetched.poTokenBytes,
                isAudio = true,
                format = picked.toSpec(),
                allAudioFormats = audioCandidates.map { it.toSpec() },
                allVideoFormats = fetched.formats.filter { it.isVideo }.map { it.toSpec() },
                hl = Innertube.currentLanguage,
                gl = Innertube.currentRegion,
                visitorData = fetched.visitorData,
            )
            if (!handle.probeInit()) {
                handle.failed = true
                handle.closeStream()
                clientCooldownUntilMs[clientType] = MonotonicClock.nowMs() + SABR_COOLDOWN_MS
                TrackLog.w(TAG, "SABR audio probe failed on ${clientType.name} for $videoId", about = videoId)
                return null
            }
            SabrProtocol.register(handle)
        } else {
            val playableUrl = resolveFormatUrls(listOf(picked), fetched).firstOrNull() ?: run {
                TrackLog.w(TAG, "audio JS solve failed on ${clientType.name} for $videoId", about = videoId)
                return null
            }
            // Signed-in TV_DASH uses freshly minted authenticated URLs; opening byte 1MB first doubles
            // googlevideo.com traffic and adds an extra RTT before ExoPlayer reads byte 0. Keep the probe
            // only for unauthenticated/fallback direct clients where 403 detection before playback still helps.
            val skipPreProbe = clientType == MorpheClientType.TV_DASH && Innertube.cookie != null
            if (!skipPreProbe && !StreamResolver.probeAudioStream(playableUrl, headersForClient(clientType))) {
                TrackLog.w(TAG, "audio probe failed on ${clientType.name} for $videoId", about = videoId)
                return null
            }
            playableUrl
        }

        _lastBotBlocked.value = false
        val extracted = Extracted(
            videoId = videoId,
            url = resolvedUrl,
            kbps = picked.bitrate / 1000,
            mimeType = picked.mimeType,
            loudnessDb = picked.loudnessDb,
            clientName = clientType.clientName,
            profileId = clientType.name,
            headers = headersForClient(clientType),
        )
        if (minted.size >= MAX_REMEMBERED) minted.clear()
        minted[extracted.url] = extracted
        TrackLog.d(TAG, "resolved $videoId audio via ${clientType.name} @ ${extracted.kbps}kbps", about = videoId)
        return extracted
    }

    /** Resolves video + paired audio streams (both progressive/DASH direct & `sabr://` UMP). */
    suspend fun extractVideo(
        videoId: String,
        maxHeight: Int,
        skipClients: Set<String> = emptySet(),
    ): VideoStream? {
        val cacheKey = "$videoId:$maxHeight:${_sessionGeneration.value}"
        if (skipClients.isEmpty()) {
            resolvedVideoCache[cacheKey]?.let { (cached, at) ->
                if (MonotonicClock.nowMs() - at <= CLIENT_FETCH_TTL_MS &&
                    cached.profileId !in excludedFor(videoId)
                ) {
                    return cached
                }
                resolvedVideoCache.remove(cacheKey, cached to at)
            }
        }
        val key = "$videoId:$maxHeight"
        inFlightVideo[key]?.let { existing ->
            return runCatching { existing.await() }.getOrNull()
        }
        val deferred = scope.async {
            try {
                extractVideoUncached(videoId, maxHeight, skipClients)?.also { stream ->
                    if (skipClients.isEmpty()) {
                        if (resolvedVideoCache.size >= MAX_REMEMBERED) resolvedVideoCache.clear()
                        resolvedVideoCache[cacheKey] = stream to MonotonicClock.nowMs()
                    }
                }
            } finally {
                inFlightVideo.remove(key)
            }
        }
        val prev = inFlightVideo.putIfAbsent(key, deferred)
        return runCatching { (prev ?: deferred).await() }.getOrNull()
    }

    fun prewarmVideo(videoId: String, maxHeight: Int) {
        scope.launch { try { extractVideo(videoId, maxHeight) } catch (_: Throwable) {} }
    }

    private suspend fun extractVideoUncached(
        videoId: String,
        maxHeight: Int,
        skipClients: Set<String>,
    ): VideoStream? {
        val preferredTrackId = preferredAudioTracks[videoId]
        val excludedSet = excludedFor(videoId) + skipClients
        val order = clientOrder(
            skipProfiles = excludedSet,
            requireMultiTrack = !preferredTrackId.isNullOrBlank(),
            allowSabr = true,
            forVideo = true,
        )
        var sawBotBlock = false
        var sawLive = false
        var triedLiveResolve = false
        var signedOutLoginClient: MorpheClientType? = null
        var signedOutLoginVisitorId: String? = null
        val failedFamilies = HashSet<String>()

        for (clientType in order) {
            if (isClientCooledDown(clientType)) continue
            if (clientType.clientName in failedFamilies) continue
            val fetched = fetchClientStreams(videoId, clientType) ?: continue
            if (fetched.botBlocked) sawBotBlock = true
            if (fetched.signedOutLoginRequired && signedOutLoginClient == null) {
                signedOutLoginClient = clientType
                signedOutLoginVisitorId = fetched.visitorData
            }
            coolDownIfBlocked(clientType, fetched)
            if (fetched.isLive) {
                sawLive = true
                val match = verifiedLiveMatch(videoId, clientType, fetched)
                    ?: if (!triedLiveResolve) {
                        triedLiveResolve = true
                        resolveLiveHlsStream(videoId, excludedSet)
                    } else null
                if (match != null) {
                    _lastBotBlocked.value = false
                    TrackLog.d(TAG, "live ${match.mimeType} video resolved via ${match.clientType.name}", about = videoId)
                    return videoStreamFromLiveHls(videoId, match)
                }
                if (triedLiveResolve) break
                continue
            }
            val videoFormats = fetched.formats.filter { it.isVideo && it.height > 0 && !StreamResolver.isLiveUrl(it.url) }
            if (videoFormats.isEmpty()) {
                if (!fetched.hlsManifestUrl.isNullOrBlank()) {
                    _lastBotBlocked.value = false
                    return VideoStream(
                        videoId = videoId,
                        url = fetched.hlsManifestUrl,
                        width = 1280,
                        height = 720,
                        mimeType = "application/x-mpegURL",
                        headers = headersForClient(clientType),
                        profileId = clientType.name,
                        isLive = true,
                    )
                }
                if (clientType.clientName == "TVHTML5") failedFamilies += clientType.clientName
                continue
            }

            val pickedVideo = videoFormats
                .filter { it.qualityHeight <= maxHeight }
                .maxWithOrNull(
                    compareBy<MorpheFormat> { it.qualityHeight }
                        .thenBy { it.codecPriority(maxHeight) }
                        .thenBy { it.bitrate },
                )
                ?: videoFormats.minByOrNull { it.qualityHeight }
                ?: continue

            val audioFormats = selectPreferredAudio(
                fetched.formats.filter { it.isAudio && !StreamResolver.isLiveUrl(it.url) },
                preferredTrackId = preferredTrackId,
            )
            val pickedAudio = audioFormats.maxByOrNull { it.bitrate }
            val headers = headersForClient(clientType)

            val resolvedVideoUrl: String
            val resolvedAudioUrl: String?
            if (clientType.requireSABR && pickedVideo.url.startsWith("sabr-pending://")) {
                val sabrUrl = fetched.serverAbrStreamingUrl ?: continue
                val videoHandle = SabrProtocol.StreamHandle(
                    id = SabrProtocol.createId(),
                    videoId = videoId,
                    clientType = clientType,
                    serverAbrStreamingUrl = sabrUrl,
                    ustreamerConfig = fetched.ustreamerConfig,
                    poToken = fetched.poTokenBytes,
                    isAudio = false,
                    format = pickedVideo.toSpec(),
                    allAudioFormats = audioFormats.map { it.toSpec() },
                    allVideoFormats = videoFormats.map { it.toSpec() },
                    hl = Innertube.currentLanguage,
                    gl = Innertube.currentRegion,
                    visitorData = fetched.visitorData,
                )
                val audioHandle = pickedAudio?.let { audioFmt ->
                    SabrProtocol.StreamHandle(
                        id = SabrProtocol.createId(),
                        videoId = videoId,
                        clientType = clientType,
                        serverAbrStreamingUrl = sabrUrl,
                        ustreamerConfig = fetched.ustreamerConfig,
                        poToken = fetched.poTokenBytes,
                        isAudio = true,
                        format = audioFmt.toSpec(),
                        allAudioFormats = audioFormats.map { it.toSpec() },
                        allVideoFormats = videoFormats.map { it.toSpec() },
                        hl = Innertube.currentLanguage,
                        gl = Innertube.currentRegion,
                        visitorData = fetched.visitorData,
                    )
                }
                val (vOk, aOk) = coroutineScope {
                    val v = async(Dispatchers.IO) { videoHandle.probeInit() }
                    val a = async(Dispatchers.IO) { audioHandle?.probeInit() ?: true }
                    v.await() to a.await()
                }
                if (!vOk || !aOk) {
                    videoHandle.failed = true
                    videoHandle.closeStream()
                    audioHandle?.let {
                        it.failed = true
                        it.closeStream()
                    }
                    if (!vOk) {
                        clientCooldownUntilMs[clientType] = MonotonicClock.nowMs() + SABR_COOLDOWN_MS
                        TrackLog.w(TAG, "SABR video probe failed on ${clientType.name} for $videoId", about = videoId)
                    } else {
                        TrackLog.w(TAG, "SABR paired audio probe failed on ${clientType.name} for $videoId", about = videoId)
                    }
                    continue
                }
                resolvedAudioUrl = if (pickedAudio != null && audioHandle != null) {
                    val audioUri = SabrProtocol.register(audioHandle)
                    val extractedAudio = Extracted(
                        videoId = videoId,
                        url = audioUri,
                        kbps = pickedAudio.bitrate / 1000,
                        mimeType = pickedAudio.mimeType,
                        loudnessDb = pickedAudio.loudnessDb,
                        clientName = clientType.clientName,
                        profileId = clientType.name,
                        headers = headers,
                    )
                    if (pairedAudioCache.size >= MAX_REMEMBERED) pairedAudioCache.clear()
                    pairedAudioCache[videoId] = extractedAudio to MonotonicClock.nowMs()
                    if (minted.size >= MAX_REMEMBERED) minted.clear()
                    minted[audioUri] = extractedAudio
                    audioUri
                } else {
                    null
                }
                resolvedVideoUrl = SabrProtocol.register(videoHandle)
            } else {
                val solvedPair = if (pickedAudio != null) {
                    resolveFormatUrls(listOf(pickedVideo, pickedAudio), fetched)
                } else {
                    resolveFormatUrls(listOf(pickedVideo), fetched)
                }
                val candidateVideoUrl = solvedPair.getOrNull(0) ?: run {
                    TrackLog.w(TAG, "video JS solve failed on ${clientType.name} for $videoId", about = videoId)
                    continue
                }
                val candidateAudioUrl = if (pickedAudio != null) solvedPair.getOrNull(1) else null
                val (videoOk, audioOk) = coroutineScope {
                    val v = async { StreamResolver.probeVideoStream(candidateVideoUrl, headers) }
                    val a = async { candidateAudioUrl != null && StreamResolver.probeAudioStream(candidateAudioUrl, headers) }
                    v.await() to a.await()
                }
                if (!videoOk) {
                    TrackLog.w(TAG, "video probe failed on ${clientType.name} for $videoId", about = videoId)
                    continue
                }
                resolvedVideoUrl = candidateVideoUrl
                resolvedAudioUrl = if (pickedAudio != null && candidateAudioUrl != null && audioOk) {
                    val extractedAudio = Extracted(
                        videoId = videoId,
                        url = candidateAudioUrl,
                        kbps = pickedAudio.bitrate / 1000,
                        mimeType = pickedAudio.mimeType,
                        loudnessDb = pickedAudio.loudnessDb,
                        clientName = clientType.clientName,
                        profileId = clientType.name,
                        headers = headers,
                    )
                    if (pairedAudioCache.size >= MAX_REMEMBERED) pairedAudioCache.clear()
        pairedAudioCache[videoId] = extractedAudio to MonotonicClock.nowMs()
                    if (minted.size >= MAX_REMEMBERED) minted.clear()
                    minted[candidateAudioUrl] = extractedAudio
                    candidateAudioUrl
                } else {
                    null
                }
            }

            resolvedVideoUrl.let { videoUrl ->
                _lastBotBlocked.value = false
                TrackLog.d(
                    TAG,
                    "video: ${pickedVideo.width}x${pickedVideo.height} ${pickedVideo.mimeType} via ${clientType.name}",
                    about = videoId,
                )
                return VideoStream(
                    videoId = videoId,
                    url = videoUrl,
                    width = pickedVideo.width,
                    height = pickedVideo.height,
                    mimeType = pickedVideo.mimeType,
                    headers = headers,
                    heights = videoFormats.map { it.qualityHeight }.filter { it > 0 }.distinct().sortedDescending(),
                    profileId = clientType.name,
                    audioUrl = resolvedAudioUrl,
                )
            }
        }
        if (signedOutLoginClient != null &&
            discardBotCheckedVisitorId(signedOutLoginClient, signedOutLoginVisitorId)
        ) {
            invalidateClientCache(videoId, signedOutLoginClient)
            val retryFetched = fetchClientStreams(videoId, signedOutLoginClient)
            if (retryFetched != null) {
                val videoFormats = retryFetched.formats.filter { it.isVideo && it.height > 0 && !StreamResolver.isLiveUrl(it.url) }
                val pickedVideo = videoFormats
                    .filter { it.qualityHeight <= maxHeight }
                    .maxWithOrNull(
                        compareBy<MorpheFormat> { it.qualityHeight }
                            .thenBy { it.codecPriority(maxHeight) }
                            .thenBy { it.bitrate },
                    ) ?: videoFormats.minByOrNull { it.qualityHeight }
                if (pickedVideo != null && !pickedVideo.url.startsWith("sabr-pending://")) {
                    val audioFormats = selectPreferredAudio(
                        retryFetched.formats.filter { it.isAudio && !StreamResolver.isLiveUrl(it.url) },
                        preferredTrackId = preferredTrackId,
                    )
                    val pickedAudio = audioFormats.maxByOrNull { it.bitrate }
                    val headers = headersForClient(signedOutLoginClient)
                    val solvedPair = if (pickedAudio != null) {
                        resolveFormatUrls(listOf(pickedVideo, pickedAudio), retryFetched)
                    } else {
                        resolveFormatUrls(listOf(pickedVideo), retryFetched)
                    }
                    val retryVideoUrl = solvedPair.getOrNull(0)
                    val retryAudioUrl = if (pickedAudio != null) solvedPair.getOrNull(1) else null
                    if (retryVideoUrl != null) {
                        val audioUrl = if (retryAudioUrl != null && StreamResolver.probeAudioStream(retryAudioUrl, headers)) {
                            retryAudioUrl
                        } else null
                        _lastBotBlocked.value = false
                        return VideoStream(
                            videoId = videoId,
                            url = retryVideoUrl,
                            width = pickedVideo.width,
                            height = pickedVideo.height,
                            mimeType = pickedVideo.mimeType,
                            headers = headers,
                            heights = videoFormats.map { it.qualityHeight }.filter { it > 0 }.distinct().sortedDescending(),
                            profileId = signedOutLoginClient.name,
                            audioUrl = audioUrl,
                        )
                    }
                }
            }
        }
        if (sawLive && !triedLiveResolve) {
            resolveLiveHlsStream(videoId, excludedSet)?.let { match ->
                _lastBotBlocked.value = false
                TrackLog.d(TAG, "live HLS video resolved via ${match.clientType.name}", about = videoId)
                return videoStreamFromLiveHls(videoId, match)
            }
        }
        _lastBotBlocked.value = sawBotBlock
        return null
    }

    private fun isClientCooledDown(clientType: MorpheClientType): Boolean {
        val now = MonotonicClock.nowMs()
        if (clientCooldownUntilMs[clientType]?.let { now < it } == true) return true
        // When anonymous clients are IP-blocked while signed in, keep signed-in clients active
        // instead of stalling on anonymous requests.
        if (Innertube.cookie != null && !clientType.canLogin && now < anonymousBotBlockedUntilMs) return true
        return false
    }

    private fun coolDownIfBlocked(clientType: MorpheClientType, fetched: ClientFetchResult) {
        val now = MonotonicClock.nowMs()
        val isSignedIn = Innertube.cookie != null && clientType.canLogin
        if (fetched.botBlocked || fetched.signedOutLoginRequired) {
            if (clientType.requireSABR && !clientType.isWebClient) {
                clientCooldownUntilMs[clientType] = now + SABR_COOLDOWN_MS
            }
            if (!clientType.canLogin) {
                anonymousBotBlockedUntilMs = now + ANONYMOUS_COOLDOWN_MS
            }
            discardBotCheckedVisitorId(clientType, fetched.visitorData)
        }
        // Only mark TV cookies rejected when TVHTML5 actually rejects our signed-in credentials
        // (LOGIN_REQUIRED / API auth error), never for video-specific UNPLAYABLE/ERROR responses.
        if (isSignedIn && clientType.clientName.startsWith("TVHTML5") && fetched.signedInAuthRejected) {
            tvCookieRejected = true
            clientCooldownUntilMs[clientType] = now + SABR_COOLDOWN_MS
        }
    }

    private suspend fun verifiedLiveMatch(
        videoId: String,
        clientType: MorpheClientType,
        fetched: ClientFetchResult,
    ): LiveHlsMatch? {
        val headers = headersForClient(clientType)
        val loudnessDb = fetched.formats.firstNotNullOfOrNull { it.loudnessDb }
        val hls = fetched.hlsManifestUrl?.takeIf { it.isNotBlank() }
        if (hls != null) {
            if (StreamResolver.probeHlsManifest(hls, headers)) {
                return LiveHlsMatch(hls, clientType, headers, loudnessDb, "application/x-mpegURL").also {
                    cacheLiveHlsMatch(videoId, it)
                }
            }
            TrackLog.w(TAG, "live HLS probe failed on ${clientType.name} for $videoId", about = videoId)
            invalidateClientCache(videoId, clientType)
            if (!clientType.canLogin) {
                visitorCache.remove(visitorCacheKey(clientType, signedIn = false))
            }
        }
        val dash = fetched.dashManifestUrl?.takeIf { it.isNotBlank() }
        if (dash != null) {
            if (StreamResolver.probeDashManifest(dash, headers)) {
                return LiveHlsMatch(dash, clientType, headers, loudnessDb, "application/dash+xml").also {
                    cacheLiveHlsMatch(videoId, it)
                }
            }
            TrackLog.w(TAG, "live DASH probe failed on ${clientType.name} for $videoId", about = videoId)
        }
        val directFormats = fetched.formats.filterNot { it.url.startsWith("sabr-pending://") }
        if (directFormats.isNotEmpty()) {
            val solvedUrls = resolveFormatUrls(directFormats, fetched)
            val resolvedFormats = directFormats.mapIndexedNotNull { idx, fmt ->
                solvedUrls.getOrNull(idx)?.let { fmt.copy(url = it, rawSignatureCipher = null) }
            }
            if (resolvedFormats.isNotEmpty()) {
                LiveDashProtocol.probeAndRegister(videoId, clientType.name, resolvedFormats, headers)?.let { reg ->
                    return LiveHlsMatch(reg.manifestUri, clientType, headers, reg.loudnessDb ?: loudnessDb, "application/dash+xml").also {
                        cacheLiveHlsMatch(videoId, it)
                    }
                }
            }
        }
        TrackLog.d(
            TAG,
            "live ${clientType.name} $videoId has hls=${hls != null} dash=${dash != null} fmts=${fetched.formats.size}",
            about = videoId,
        )
        return null
    }

    private fun cacheLiveHlsMatch(videoId: String, match: LiveHlsMatch) {
        if (liveHlsCache.size >= MAX_REMEMBERED) liveHlsCache.clear()
        liveHlsCache[videoId] = match to MonotonicClock.nowMs()
        _liveVideoIds.update { it + videoId }
    }

    private fun recordExtractedLiveAudio(videoId: String, match: LiveHlsMatch): Extracted {
        _liveVideoIds.update { it + videoId }
        val extracted = Extracted(
            videoId = videoId,
            url = match.url,
            kbps = 0,
            mimeType = match.mimeType,
            loudnessDb = match.loudnessDb,
            clientName = match.clientType.clientName,
            profileId = match.clientType.name,
            headers = match.headers,
        )
        if (minted.size >= MAX_REMEMBERED) minted.clear()
        minted[match.url] = extracted
        if (liveHeadersByVideoId.size >= MAX_REMEMBERED) liveHeadersByVideoId.clear()
        liveHeadersByVideoId[videoId] = match.clientType.name to match.headers
        return extracted
    }

    private fun videoStreamFromLiveHls(videoId: String, match: LiveHlsMatch): VideoStream {
        val extractedAudio = recordExtractedLiveAudio(videoId, match)
        if (pairedAudioCache.size >= MAX_REMEMBERED) pairedAudioCache.clear()
        pairedAudioCache[videoId] = extractedAudio to MonotonicClock.nowMs()
        return VideoStream(
            videoId = videoId,
            url = match.url,
            width = 1280,
            height = 720,
            mimeType = match.mimeType,
            headers = match.headers,
            profileId = match.clientType.name,
            audioUrl = match.url,
            isLive = true,
        )
    }

    /** Resolves and probes an active live HLS/DASH manifest URL with the owning client's request headers. */
    suspend fun resolveLiveHlsStream(
        videoId: String,
        skipClients: Set<String> = emptySet(),
    ): LiveHlsMatch? {
        liveHlsCache[videoId]?.let { (cached, at) ->
            if (MonotonicClock.nowMs() - at <= CLIENT_FETCH_TTL_MS && cached.clientType.name !in skipClients) {
                return cached
            }
            liveHlsCache.remove(videoId, cached to at)
        }
        val signedIn = Innertube.cookie != null
        val candidates = if (signedIn) {
            buildList {
                if (!tvCookieRejected) {
                    add(MorpheClientType.TV_DASH)
                }
                add(MorpheClientType.VISIONOS_1_02)
                add(MorpheClientType.ANDROID_VR_DASH)
                add(MorpheClientType.ANDROID_XR_DASH)
                add(MorpheClientType.TV_SIMPLY)
                add(MorpheClientType.MWEB)
                add(MorpheClientType.WEB)
                add(MorpheClientType.TV_SABR)
            }.distinct()
        } else {
            listOf(
                MorpheClientType.VISIONOS_1_02,
                MorpheClientType.ANDROID_VR_DASH,
                MorpheClientType.TV_DASH,
                MorpheClientType.ANDROID_XR_DASH,
                MorpheClientType.TV_SIMPLY,
                MorpheClientType.MWEB,
                MorpheClientType.WEB,
                MorpheClientType.TV_SABR,
            )
        }
        for (clientType in candidates) {
            if (clientType.name in skipClients || isClientCooledDown(clientType)) continue
            val fetched = fetchClientStreams(videoId, clientType) ?: continue
            coolDownIfBlocked(clientType, fetched)
            verifiedLiveMatch(videoId, clientType, fetched)?.let { return it }
        }
        return null
    }

    /** Resolves HLS manifest URL for live broadcasts directly through Morphe player requests. */
    suspend fun resolveLiveHlsUrl(videoId: String): String? = resolveLiveHlsStream(videoId)?.url

    /**
     * Fetches audio tracks localized in the user's selected display language ([Innertube.currentLanguage])
     * instead of Norwegian Bokmål (`"nb"`), so language names render properly without misspelled
     * foreign spellings, while identifying original audio via `.4` trackId / `acont=original`.
     */
    suspend fun fetchAudioTrackOptions(videoId: String): List<AudioTrackOption> {
        audioTracksCache[videoId]?.let { return it }
        for (clientType in listOf(MorpheClientType.TV_SABR, MorpheClientType.TV_DASH, MorpheClientType.VISIONOS_1_02)) {
            val fetched = fetchClientStreams(videoId, clientType, hlOverride = Innertube.currentLanguage) ?: continue
            val tracks = fetched.formats
                .asSequence()
                .filter { it.isAudio && !it.audioTrackId.isNullOrBlank() }
                .distinctBy { it.audioTrackId }
                .mapNotNull { fmt ->
                    val trackId = fmt.audioTrackId?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val rawName = fmt.audioTrackName?.trim().orEmpty().ifBlank { trackId }
                    AudioTrackOption(
                        trackId = trackId,
                        displayName = rawName,
                        isOriginal = fmt.isOriginalAudio,
                        isDefault = fmt.audioIsDefault,
                    )
                }
                .toList()
                .sortedWith(compareByDescending<AudioTrackOption> { it.isOriginal }.thenBy { it.displayName })
            if (tracks.isNotEmpty()) {
                if (audioTracksCache.size >= MAX_REMEMBERED) audioTracksCache.clear()
                audioTracksCache[videoId] = tracks
                return tracks
            }
        }
        return emptyList()
    }

    private fun clientOrder(
        skipProfiles: Set<String>,
        requireMultiTrack: Boolean,
        allowSabr: Boolean,
        forVideo: Boolean = false,
    ): List<MorpheClientType> {
        val signedIn = Innertube.cookie != null
        val preferred = if (spoofingEnabled()) preferredClient() else MorpheClientType.TV_SABR
        val chain = if (forVideo) {
            MorpheClientType.videoFallbackOrder(preferred, signedIn = signedIn, tvCookieRejected = tvCookieRejected)
        } else {
            MorpheClientType.fallbackOrder(preferred, signedIn = signedIn, tvCookieRejected = tvCookieRejected)
        }
        return chain
            .filterNot { it.name in skipProfiles }
            .filter { allowSabr || !it.requireSABR }
            .filter { !isClientCooledDown(it) }
            .filter { !requireMultiTrack || it.supportsMultiAudioTracks }
            .filter { !it.requireLogin || (it.canLogin && signedIn) }
    }

    private fun selectPreferredAudio(
        audioFormats: List<MorpheFormat>,
        preferredTrackId: String? = null,
    ): List<MorpheFormat> {
        if (audioFormats.size <= 1) return audioFormats
        if (!preferredTrackId.isNullOrBlank()) {
            audioFormats.filter { it.audioTrackId == preferredTrackId }.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return audioFormats.filter { it.isOriginalAudio }.takeIf { it.isNotEmpty() }
            ?: audioFormats.filterNot { it.isDubbedAudio }.takeIf { it.isNotEmpty() }
            ?: audioFormats.filter { it.audioIsDefault }.takeIf { it.isNotEmpty() }
            ?: audioFormats
    }

    private suspend fun fetchClientStreams(
        videoId: String,
        clientType: MorpheClientType,
        hlOverride: String? = null,
    ): ClientFetchResult? {
        val hl = hlOverride ?: Innertube.currentLanguage
        val gl = Innertube.currentRegion
        val cacheKey = "$videoId:${clientType.name}:$hl:$gl:${_sessionGeneration.value}"
        if (hlOverride == null) {
            clientFetchCache[cacheKey]?.let { (cached, at) ->
                val ttl = if (cached.formats.isNotEmpty() || !cached.hlsManifestUrl.isNullOrBlank()) {
                    CLIENT_FETCH_TTL_MS
                } else {
                    FAILED_CLIENT_FETCH_TTL_MS
                }
                if (MonotonicClock.nowMs() - at <= ttl) return cached
                clientFetchCache.remove(cacheKey, cached to at)
            }
            inFlightClientFetch[cacheKey]?.let { existing ->
                return runCatching { existing.await() }.getOrNull()
            }
        }
        val deferred = scope.async {
            try {
                fetchClientStreamsUncached(videoId, clientType, hlOverride)?.also { result ->
                    if (hlOverride == null) {
                        while (clientFetchCache.size > 32) {
                            clientFetchCache.keys.firstOrNull()?.let { clientFetchCache.remove(it) } ?: break
                        }
                        clientFetchCache[cacheKey] = result to MonotonicClock.nowMs()
                    }
                }
            } finally {
                if (hlOverride == null) inFlightClientFetch.remove(cacheKey)
            }
        }
        if (hlOverride == null) {
            val prev = inFlightClientFetch.putIfAbsent(cacheKey, deferred)
            if (prev != null) {
                deferred.cancel()
                return runCatching { prev.await() }.getOrNull()
            }
        }
        return runCatching { deferred.await() }.getOrNull()
    }

    private suspend fun fetchClientStreamsUncached(
        videoId: String,
        clientType: MorpheClientType,
        hlOverride: String? = null,
    ): ClientFetchResult? {
        val cookie = Innertube.cookie?.takeIf { clientType.canLogin }
        val origin = originFor(clientType)
        val sapisid = cookie?.let(::sapisidFrom)
        val authHeader = sapisid?.let { sapisidHash(it, origin) }
        val signedIn = cookie != null && authHeader != null
        val authUser = if (signedIn) Innertube.currentAuthUser() else "0"
        val pageId = if (signedIn) Innertube.currentPageId() else null
        val dataSyncId = if (signedIn) Innertube.currentDataSyncId() else null
        val sessionTag = if (signedIn) accountScopeTag(sapisid, authUser, pageId) else null
        val maxAttempts = if (clientType.clientName == "VISIONOS") 3 else 1
        var refreshVisitor = false

        for (attempt in 0 until maxAttempts) {
            if (attempt > 0) refreshVisitor = true
            val (visitorId, sts, poTokenResult) = coroutineScope {
                val stsJob = async { if (clientType.requireJS) MorpheJavaScript.getSignatureTimestamp() else null }
                val visitorId = getVisitorId(
                    clientType = clientType,
                    signedIn = signedIn,
                    cookie = cookie,
                    authHeader = authHeader,
                    authUser = authUser,
                    pageId = pageId,
                    sessionTag = sessionTag,
                    forceRefresh = refreshVisitor,
                )
                val pot = if (clientType.requirePoToken && !visitorId.isNullOrBlank()) {
                    runCatching { poTokenGenerator?.getWebClientPoToken(videoId, visitorId) }.getOrNull()
                } else {
                    null
                }
                Triple(visitorId, stsJob.await(), pot)
            }

            val endpoint = if (clientType.usePlayerEndpoint) "player" else "reel/reel_item_watch"
            // Cookie + SAPISIDHASH requests must target their matching website origin;
            // youtubei.googleapis.com rejects mismatched Origin/Host (`Origin doesn't match Host for XD3`).
            val apiBase = if (signedIn) "$origin/youtubei/v1" else YOUTUBE_API
            val hl = hlOverride ?: Innertube.currentLanguage
            val gl = Innertube.currentRegion

            val response = runCatching {
                withTimeoutOrNull(7_000L) {
                    http.post("$apiBase/$endpoint") {
                        parameter("prettyPrint", "false")
                        contentType(ContentType.Application.Json)
                        header("User-Agent", clientType.userAgent)
                        header("X-YouTube-Client-Name", clientType.id.toString())
                        header("X-YouTube-Client-Version", clientType.clientVersion)
                        if (signedIn || clientType.isWebClient) {
                            header("Origin", origin)
                            header("Referer", "$origin/")
                        }
                        visitorId?.let { header("X-Goog-Visitor-Id", it) }
                        if (signedIn) {
                            header("Cookie", cookie)
                            header("Authorization", authHeader)
                            header("X-Origin", origin)
                            header("X-Goog-AuthUser", authUser)
                            pageId?.let { header("X-Goog-PageId", it) }
                            if (clientType.isWebClient) {
                                header("X-Youtube-Bootstrap-Logged-In", "true")
                            }
                        }
                        setBody(
                            buildJsonObject {
                                putJsonObject("context") {
                                    putJsonObject("client") {
                                        put("clientName", clientType.clientName)
                                        put("clientVersion", clientType.clientVersion)
                                        if (!clientType.isWebClient) {
                                            if (clientType.deviceMake.isNotBlank()) put("deviceMake", clientType.deviceMake)
                                            if (clientType.deviceModel.isNotBlank()) put("deviceModel", clientType.deviceModel)
                                            if (clientType.osName.isNotBlank()) put("osName", clientType.osName)
                                            if (clientType.osVersion.isNotBlank()) put("osVersion", clientType.osVersion)
                                        } else {
                                            put("userAgent", clientType.userAgent)
                                        }
                                        clientType.androidSdkVersion?.let { put("androidSdkVersion", it) }
                                        if (!clientType.isWebClient) {
                                            clientType.clientPlatform?.let { put("platform", it) }
                                        }
                                        visitorId?.let { put("visitorData", it) }
                                        put("hl", hl)
                                        put("gl", gl)
                                        if (clientType.requireJS) {
                                            putJsonObject("configInfo") { put("appInstallData", "") }
                                        }
                                    }
                                    if (clientType.requireJS || dataSyncId != null) {
                                        putJsonObject("user") {
                                            put("lockedSafetyMode", false)
                                            dataSyncId?.let { put("onBehalfOfUser", it) }
                                        }
                                    }
                                }
                                if (clientType.requireJS) {
                                    putJsonObject("playbackContext") {
                                        putJsonObject("contentPlaybackContext") {
                                            val referer = if (clientType.isWebClient) {
                                                "$origin/watch?v=$videoId"
                                            } else {
                                                "$YOUTUBE_ORIGIN/tv#/watch?v=$videoId"
                                            }
                                            put("referer", referer)
                                            put("html5Preference", "HTML5_PREF_WANTS")
                                            sts?.let { put("signatureTimestamp", it) }
                                        }
                                        putJsonObject("devicePlaybackCapabilities") {
                                            put("supportsVp9Encoding", true)
                                            put("supportXhr", true)
                                        }
                                    }
                                }
                                poTokenResult?.playerRequestPoToken?.takeIf { it.isNotBlank() }?.let { pot ->
                                    putJsonObject("serviceIntegrityDimensions") { put("poToken", pot) }
                                }
                                if (clientType.usePlayerEndpoint) {
                                    put("contentCheckOk", true)
                                    put("racyCheckOk", true)
                                    put("videoId", videoId)
                                } else {
                                    putJsonObject("playerRequest") {
                                        put("contentCheckOk", true)
                                        put("racyCheckOk", true)
                                        put("videoId", videoId)
                                    }
                                    put("disablePlayerResponse", false)
                                }
                            },
                        )
                    }.body<JsonObject>()
                }
            }.getOrNull() ?: return null

            val responseVisitor = (response["responseContext"] as? JsonObject)
                ?.get("visitorData")?.let { (it as? JsonPrimitive)?.contentOrNull }
            if (!responseVisitor.isNullOrBlank()) saveVisitorId(clientType, signedIn, sessionTag, responseVisitor)

            val playerNode = if (clientType.usePlayerEndpoint) {
                response
            } else {
                response["playerResponse"] as? JsonObject ?: response
            }
            val playability = playerNode["playabilityStatus"] as? JsonObject
            val status = (playability?.get("status") as? JsonPrimitive)?.contentOrNull.orEmpty()
            val reason = (playability?.get("reason") as? JsonPrimitive)?.contentOrNull.orEmpty()
            if (!status.equals("OK", ignoreCase = true)) {
                val bot = reason.contains("bot", ignoreCase = true)
                val permanent = when {
                    status.equals("ERROR", ignoreCase = true) || status.equals("CONTENT_CHECK_REQUIRED", ignoreCase = true) -> reason.ifBlank { null }
                    status.equals("UNPLAYABLE", ignoreCase = true) && !bot && (
                        reason.contains("private", ignoreCase = true) ||
                            reason.contains("not available", ignoreCase = true) ||
                            reason.contains("unavailable", ignoreCase = true) ||
                            reason.contains("removed", ignoreCase = true) ||
                            ((!signedIn || clientType.canLogin) &&
                                reason.contains("members", ignoreCase = true))
                        ) -> reason
                    status.equals("LOGIN_REQUIRED", ignoreCase = true) && reason.contains("private", ignoreCase = true) -> reason
                    else -> null
                }
                val apiErr = (response["error"] as? JsonObject)?.let { err ->
                    val code = (err["code"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val msg = (err["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (code.isNotBlank() || msg.isNotBlank()) " error=$code:$msg" else ""
                }.orEmpty()
                val authRejected = signedIn && clientType.canLogin && (
                    apiErr.isNotBlank() ||
                        (status.equals("LOGIN_REQUIRED", ignoreCase = true) && !bot && !reason.contains("private", ignoreCase = true))
                    )
                TrackLog.d(TAG, "${clientType.name} $videoId status=$status reason=$reason$apiErr")
                return ClientFetchResult(
                    clientType = clientType,
                    visitorData = visitorId,
                    serverAbrStreamingUrl = null,
                    ustreamerConfig = null,
                    poTokenBytes = null,
                    hlsManifestUrl = null,
                    formats = emptyList(),
                    permanentError = permanent,
                    botBlocked = bot,
                    signedOutLoginRequired = !signedIn && status.equals("LOGIN_REQUIRED", ignoreCase = true),
                    signedInAuthRejected = authRejected,
                )
            }

            val streamingData = playerNode["streamingData"] as? JsonObject ?: return null
            val videoDetails = playerNode["videoDetails"] as? JsonObject
            val rawAbrUrl = (streamingData["serverAbrStreamingUrl"] as? JsonPrimitive)?.contentOrNull
            val hlsUrl = (streamingData["hlsManifestUrl"] as? JsonPrimitive)?.contentOrNull
            val dashUrl = (streamingData["dashManifestUrl"] as? JsonPrimitive)?.contentOrNull
            val isLiveBroadcast = (videoDetails?.get("isLive") as? JsonPrimitive)?.booleanOrNull == true ||
                rawAbrUrl?.contains("yt_live_broadcast") == true ||
                rawAbrUrl?.contains("yt_premiere_broadcast") == true
            val ucfgB64 = ((playerNode["playerConfig"] as? JsonObject)
                ?.get("mediaCommonConfig") as? JsonObject)
                ?.get("mediaUstreamerRequestConfig")?.let { it as? JsonObject }
                ?.get("videoPlaybackUstreamerConfig")?.let { (it as? JsonPrimitive)?.contentOrNull }
            val ucfgBytes = ucfgB64?.let(::decodeBase64Flex)
            val loudness = ((playerNode["playerConfig"] as? JsonObject)
                ?.get("audioConfig") as? JsonObject)
                ?.get("loudnessDb")?.let { (it as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() }

            val adaptiveArray = streamingData["adaptiveFormats"] as? JsonArray
            val rawFormats = buildList {
                adaptiveArray?.let { addAll(it) }
                if (!clientType.requireSABR || rawAbrUrl.isNullOrBlank() || adaptiveArray.isNullOrEmpty()) {
                    (streamingData["formats"] as? JsonArray)?.let { addAll(it) }
                }
            }

            // Per Morphe StreamingDataRequest: visionOS visitorIds put into pcm2=yes attestation A/B test
            // fail after ~1m, so discard that visitorId and retry with a fresh visitorId immediately.
            if (clientType.clientName == "VISIONOS" && attempt == 0) {
                val hasPcm2 = rawFormats.any { entry ->
                    val u = ((entry as? JsonObject)?.get("url") as? JsonPrimitive)?.contentOrNull
                    u?.toHttpUrlOrNull()?.queryParameter("pcm2") == "yes"
                }
                if (hasPcm2) {
                    TrackLog.d(TAG, "${clientType.name} returned pcm2=yes attestation; rotating visitorId")
                    visitorCache.remove(visitorCacheKey(clientType, signedIn, sessionTag))
                    persistVisitorCache()
                    continue
                }
            }

            // Solve `n` / `signatureCipher` lazily on only the selected format(s) rather than
            // running JS challenge decryption across all 15-20 unused formats up front.
            val rawUrlList = ArrayList<String?>(rawFormats.size)
            val cipherList = ArrayList<String?>(rawFormats.size)
            for (entry in rawFormats) {
                val obj = entry as? JsonObject
                rawUrlList += (obj?.get("url") as? JsonPrimitive)?.contentOrNull
                cipherList += (obj?.get("signatureCipher") as? JsonPrimitive)?.contentOrNull
            }

            val isSabr = clientType.requireSABR && !rawAbrUrl.isNullOrBlank()
            val needsJsUrlSolve = clientType.requireJS && !isSabr &&
                (cipherList.any { !it.isNullOrBlank() } || rawUrlList.any { it?.contains("n=") == true })
            val finalAbrUrl = if (isSabr) {
                val solved = if (clientType.requireJS) MorpheJavaScript.deobfuscateUrlN(rawAbrUrl) else rawAbrUrl
                val pot = poTokenResult?.streamingDataPoToken
                if (solved != null && !pot.isNullOrBlank() && "pot=" !in solved) "$solved&pot=$pot" else solved
            } else {
                null
            }
            val streamPot = poTokenResult?.streamingDataPoToken

            val parsed = rawFormats.mapIndexedNotNull { idx, entry ->
                val obj = entry as? JsonObject ?: return@mapIndexedNotNull null
                val rawUrl = rawUrlList.getOrNull(idx)
                val cipher = cipherList.getOrNull(idx)
                val resolvedUrl = when {
                    isSabr -> rawUrl ?: "sabr-pending://$idx"
                    !rawUrl.isNullOrBlank() -> if (!needsJsUrlSolve && !streamPot.isNullOrBlank() && "pot=" !in rawUrl) "$rawUrl&pot=$streamPot" else rawUrl
                    !cipher.isNullOrBlank() -> extractCipherBaseUrl(cipher)
                    else -> null
                }?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
                val mime = (obj["mimeType"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (mime.isBlank()) return@mapIndexedNotNull null
                val initRange = obj["initRange"] as? JsonObject
                val indexRange = obj["indexRange"] as? JsonObject
                val trackObj = obj["audioTrack"] as? JsonObject
                MorpheFormat(
                    itag = (obj["itag"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0,
                    url = resolvedUrl,
                    mimeType = mime,
                    bitrate = (obj["bitrate"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0,
                    width = (obj["width"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0,
                    height = (obj["height"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0,
                    contentLength = (obj["contentLength"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
                    approxDurationMs = (obj["approxDurationMs"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
                    lastModified = (obj["lastModified"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
                    initStart = (initRange?.get("start") as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
                    initEnd = (initRange?.get("end") as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: -1L,
                    indexStart = (indexRange?.get("start") as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
                    indexEnd = (indexRange?.get("end") as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: -1L,
                    loudnessDb = (obj["loudnessDb"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: loudness,
                    audioTrackId = (trackObj?.get("id") as? JsonPrimitive)?.contentOrNull,
                    audioTrackName = (trackObj?.get("displayName") as? JsonPrimitive)?.contentOrNull,
                    audioIsDefault = (trackObj?.get("audioIsDefault") as? JsonPrimitive)?.booleanOrNull ?: false,
                    xtags = (obj["xtags"] as? JsonPrimitive)?.contentOrNull,
                    targetDurationSec = (obj["targetDurationSec"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0,
                    maxDvrDurationSec = (obj["maxDvrDurationSec"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0,
                    rawSignatureCipher = if (isSabr) null else cipher,
                )
            }

            val poBytes = streamPot?.let(::decodeBase64Flex)
            val hasVodFormats = parsed.any { !StreamResolver.isLiveUrl(it.url) }
            val streamIsLive = isLiveBroadcast ||
                parsed.any { StreamResolver.isLiveUrl(it.url) } ||
                (!hasVodFormats && (!hlsUrl.isNullOrBlank() || !dashUrl.isNullOrBlank()))
            return ClientFetchResult(
                clientType = clientType,
                visitorData = responseVisitor ?: visitorId,
                serverAbrStreamingUrl = finalAbrUrl,
                ustreamerConfig = ucfgBytes,
                poTokenBytes = poBytes,
                hlsManifestUrl = hlsUrl,
                dashManifestUrl = dashUrl,
                formats = parsed,
                isLive = streamIsLive,
                streamingPoToken = streamPot,
                requiresJsUrlSolve = needsJsUrlSolve,
            )
        }
        return null
    }

    private suspend fun resolveFormatUrls(
        formats: List<MorpheFormat>,
        fetched: ClientFetchResult,
    ): List<String?> {
        if (!fetched.requiresJsUrlSolve) {
            return formats.map { it.url }
        }
        val rawUrls = formats.map { fmt -> if (fmt.rawSignatureCipher.isNullOrBlank()) fmt.url else null }
        val rawCiphers = formats.map { it.rawSignatureCipher }
        val solved = MorpheJavaScript.deobfuscateUrls(rawUrls, rawCiphers)
        val pot = fetched.streamingPoToken
        return solved.map { u ->
            if (u != null && !pot.isNullOrBlank() && "pot=" !in u) "$u&pot=$pot" else u
        }
    }

    private fun extractCipherBaseUrl(cipher: String): String? {
        val raw = CIPHER_URL_PARAM_REGEX.find(cipher)?.groupValues?.get(1) ?: return null
        return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
    }

    private fun visitorCacheKey(clientType: MorpheClientType, signedIn: Boolean, sessionTag: String? = null): String {
        val scopeName = if (clientType.usesGuideForVisitor) "TVHTML5" else clientType.name
        return when {
            !signedIn -> "$scopeName$SIGNED_OUT_VISITOR_SUFFIX"
            !sessionTag.isNullOrBlank() -> "$scopeName:$sessionTag"
            else -> scopeName
        }
    }

    private fun originFor(clientType: MorpheClientType): String =
        if (clientType == MorpheClientType.MWEB) MOBILE_YOUTUBE_ORIGIN else YOUTUBE_ORIGIN

    private fun accountScopeTag(sapisid: String?, authUser: String, pageId: String?): String {
        val sidHash = sapisid?.hashCode()?.toUInt()?.toString(16).orEmpty()
        return "$authUser:${pageId.orEmpty()}:$sidHash"
    }

    private fun invalidateClientCache(videoId: String, clientType: MorpheClientType) {
        clientFetchCache.keys.removeAll { it.startsWith("$videoId:${clientType.name}:") }
    }

    /**
     * Per Morphe v2.5.0 [VisitorIdRequester.discardBotCheckedVisitorId]: discards a signed-out
     * visitor id when the server demands login to confirm not-a-bot, unless it was fetched
     * within the last 60s (so IP-level blocks don't churn visitor ids on every video).
     */
    private fun discardBotCheckedVisitorId(clientType: MorpheClientType, visitorId: String?): Boolean {
        val key = visitorCacheKey(clientType, signedIn = false)
        val cached = visitorCache[key]
        if (cached == null || cached.first != visitorId) return true
        if (MonotonicClock.nowMs() - cached.second < MIN_VISITOR_ID_AGE_TO_REPLACE_AFTER_BOT_CHECK_MS) {
            return false
        }
        visitorCache.remove(key)
        persistVisitorCache()
        return true
    }

    private val visitorLocks = ConcurrentHashMap<String, Mutex>()

    private suspend fun getVisitorId(
        clientType: MorpheClientType,
        signedIn: Boolean = false,
        cookie: String? = null,
        authHeader: String? = null,
        authUser: String = "0",
        pageId: String? = null,
        sessionTag: String? = null,
        forceRefresh: Boolean = false,
    ): String? {
        val cacheKey = visitorCacheKey(clientType, signedIn, sessionTag)
        if (!forceRefresh) {
            visitorCache[cacheKey]?.let { (id, at) ->
                if (MonotonicClock.nowMs() - at < VISITOR_TTL_MS && id.isNotBlank()) return id
            }
        }
        val mutex = visitorLocks.computeIfAbsent(cacheKey) { Mutex() }
        return mutex.withLock {
            if (!forceRefresh) {
                visitorCache[cacheKey]?.let { (id, at) ->
                    if (MonotonicClock.nowMs() - at < VISITOR_TTL_MS && id.isNotBlank()) return@withLock id
                }
            }
            fetchVisitorIdLocked(
                clientType = clientType,
                signedIn = signedIn,
                cookie = cookie,
                authHeader = authHeader,
                authUser = authUser,
                pageId = pageId,
                sessionTag = sessionTag,
            )
        }
    }

    private suspend fun fetchVisitorIdLocked(
        clientType: MorpheClientType,
        signedIn: Boolean,
        cookie: String?,
        authHeader: String?,
        authUser: String,
        pageId: String?,
        sessionTag: String?,
    ): String? {
        val origin = originFor(clientType)
        val ep = if (clientType.usesGuideForVisitor) "guide" else "visitor_id"
        val visitorBase = if (signedIn) "$origin/youtubei/v1" else YOUTUBE_API
        val res = runCatching {
            withTimeoutOrNull(4_000L) {
                http.post("$visitorBase/$ep") {
                    parameter("prettyPrint", "false")
                    parameter("fields", "responseContext.visitorData")
                    contentType(ContentType.Application.Json)
                    header("User-Agent", clientType.userAgent)
                    header("Accept-Language", "en-GB, en;q=0.9")
                    header("X-YouTube-Client-Name", clientType.id.toString())
                    header("X-YouTube-Client-Version", clientType.clientVersion)
                    if (signedIn && cookie != null && authHeader != null) {
                        header("Cookie", cookie)
                        header("Authorization", authHeader)
                        header("Origin", origin)
                        header("X-Origin", origin)
                        header("X-Goog-AuthUser", authUser)
                        pageId?.let { header("X-Goog-PageId", it) }
                    }
                    setBody(
                        buildJsonObject {
                            putJsonObject("context") {
                                putJsonObject("client") {
                                    put("clientName", clientType.clientName)
                                    put("clientVersion", clientType.clientVersion)
                                    clientType.clientPlatform?.let { put("platform", it) }
                                    put("hl", "en-GB")
                                    put("gl", "GB")
                                    put("utcOffsetMinutes", 0)
                                }
                                putJsonObject("request") { put("useSsl", true) }
                                putJsonObject("user") { put("lockedSafetyMode", false) }
                            }
                        },
                    )
                }
            }
        }.getOrNull() ?: return null
        if (res.status != HttpStatusCode.OK) return null
        val json = runCatching { res.body<JsonObject>() }.getOrNull() ?: return null
        val visitor = (json["responseContext"] as? JsonObject)
            ?.get("visitorData")?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?.takeIf { it.isNotBlank() } ?: return null
        saveVisitorId(clientType, signedIn, sessionTag, visitor)
        return visitor
    }

    private fun saveVisitorId(
        clientType: MorpheClientType,
        signedIn: Boolean,
        sessionTag: String?,
        visitorData: String,
    ) {
        visitorCache[visitorCacheKey(clientType, signedIn, sessionTag)] = visitorData to MonotonicClock.nowMs()
        persistVisitorCache()
    }

    private fun loadVisitorCache() {
        val raw = store?.getString("morphe_visitor_ids").orEmpty()
        if (raw.isBlank()) return
        try {
            val obj = Json.parseToJsonElement(raw).jsonObject
            for ((k, v) in obj) {
                val baseName = k.substringBefore(':').removeSuffix(SIGNED_OUT_VISITOR_SUFFIX)
                if (baseName != "TVHTML5" && MorpheClientType.entries.none { it.name == baseName }) continue
                val entry = v.jsonObject
                val vid = entry["visitorId"]?.jsonPrimitive?.contentOrNull ?: continue
                val ts = entry["fetchedTime"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
                if (vid.isNotBlank() && MonotonicClock.nowMs() - ts < VISITOR_TTL_MS) {
                    visitorCache[k] = vid to ts
                }
            }
        } catch (_: Throwable) {}
    }

    private fun persistVisitorCache() {
        val s = store ?: return
        val obj = buildJsonObject {
            for ((k, v) in visitorCache) {
                putJsonObject(k) {
                    put("visitorId", v.first)
                    put("fetchedTime", v.second)
                }
            }
        }
        s.putString("morphe_visitor_ids", obj.toString())
    }

    private fun headersForClient(clientType: MorpheClientType): Map<String, String> = buildMap {
        put("User-Agent", clientType.userAgent)
        if (clientType.isWebClient || clientType.clientName.startsWith("TVHTML5")) {
            val origin = originFor(clientType)
            put("Origin", origin)
            put("Referer", "$origin/")
        }
    }

    private fun sapisidFrom(cookie: String): String? {
        val jar = cookie.split(';')
            .mapNotNull { entry ->
                val name = entry.substringBefore('=').trim()
                val value = entry.substringAfter('=', "").trim()
                if (name.isEmpty() || value.isEmpty()) null else name to value
            }
            .toMap()
        return listOf("SAPISID", "__Secure-3PAPISID", "__Secure-1PAPISID")
            .firstNotNullOfOrNull { jar[it] }
    }

    private fun sapisidHash(sapisid: String, origin: String = YOUTUBE_ORIGIN): String {
        val ts = System.currentTimeMillis() / 1000
        val input = "$ts $sapisid $origin"
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray())
        val hex = digest.joinToString("") { "%02x".format(it) }
        return "SAPISIDHASH ${ts}_$hex"
    }

    private fun decodeBase64Flex(raw: String): ByteArray? = runCatching {
        val normalized = raw.trim().replace('-', '+').replace('_', '/')
        val pad = (4 - normalized.length % 4) % 4
        Base64.getDecoder().decode(normalized + "=".repeat(pad))
    }.getOrNull()

    private fun MorpheFormat.toSpec(): SabrProtocol.FormatSpec = SabrProtocol.FormatSpec(
        itag = itag,
        lastModified = lastModified,
        xtags = xtags,
        mimeType = mimeType,
        contentLength = contentLength,
        approxDurationMs = approxDurationMs,
        initStart = initStart,
        initEnd = initEnd,
        indexStart = indexStart,
        indexEnd = indexEnd,
    )
}
