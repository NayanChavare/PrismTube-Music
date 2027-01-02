package com.music.bitchord.data.lyrics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Where the player gets its lyrics.
 *
 * Sources tried in [order] — the user's own priority list in Settings,
 * defaulting to [LyricsSource.offered]; a [hidden][LyricsSource.hidden] one is
 * never asked, whatever the saved settings say:
 *
 *  - [LrcRed] — Apple Music TTML filed by ISRC, and the catalogue
 *    [BiniLyrics] itself answers from.
 *  - [BetterLyrics] and [BiniLyrics] — Apple Music TTML,
 *    per-syllable, from independent hosts so one having a bad day
 *    doesn't cost the timing.
 *  - [SimpMusicLyrics] — keyed on the video id, so it can't fetch the wrong edit.
 *  - [Unison] — contributed rather than licensed; thin, and occasionally the
 *    only place a track exists.
 *  - [LrcLib], [KuGou] — line-synced only, but between them
 *    almost always up, and [KuGou] carries a lot that the others don't.
 *
 * Every enabled source is asked *at the same time*, but their answers are
 * taken in [order]: the loop awaits them one at a time in that sequence, so a
 * lower-priority source finishing first never preempts one still pending
 * ahead of it. Asked one after another instead, a miss on each source would
 * cost its own round trip before the next was even tried, and a track with no
 * lyrics anywhere would spend the best part of a minute finding that out with
 * eight of them. Run together, a miss costs whatever the slowest one needed
 * to still be waited on took.
 *
 * A word-timed answer wins outright. Failing that, a line-timed one is taken
 * from the highest-priority source that had it — better a whole line lighting
 * up in sync than the right animation on lyrics that don't exist.
 *
 * ### Matching on the recording
 *
 * Everything above matches a *name*, and a name is ambiguous in a way that
 * matters: a single and its album cut share a title, an artist and very nearly
 * a length, and routinely differ in the words. An ISRC names one recording and
 * settles it. [BiniLyrics] accepts and hands out ISRCs, reporting the ISRC of
 * whatever its own search matched.
 *
 * So the recording is settled *before* anybody is asked for words: one small
 * search against [BiniLyrics], whose answer is a name every other source can
 * use. It costs a round trip at the head of the lookup, which is why it is
 * capped at [IDENTIFY_TIMEOUT_MS] and why its result is kept against the video
 * id — a track asked about twice pays for this once. A downloaded or local file
 * can skip it entirely: its own tags name the recording, which is what the
 * [isrc] parameter is for.
 *
 * Only run when the user has [LyricsSource.BINI_LYRICS] enabled. It is a
 * request to a third party like any other, and a source somebody has turned off
 * is a source this app does not contact — not even for something it would only
 * use to help the sources they left on.
 */
object LyricsRepository {

    /** Lyrics, and which source they turned out to come from. */
    data class Result(val source: LyricsSource, val lines: List<LyricLine>)

    /**
     * [sources] is the user's pick from Settings; anything not in it is not
     * contacted at all. An empty set means no lyrics, which is the same answer
     * as switching the feature off. [order] is tried first-to-last; a source
     * missing from it (an upgrade that added one after the order was last
     * saved) falls in after everything named, in [LyricsSource]'s own order.
     *
     * [prioritizeSyllableSync] decides what happens once *something* has come
     * back: off, the highest-priority source's own answer is taken as-is,
     * word-synced or not — priority is priority, and second-guessing it with
     * more network calls after it has already answered is not what "first"
     * was supposed to mean. On, a merely line-synced answer is kept only as a
     * fallback, and the search keeps going through the rest of [order] for a
     * word-synced one, taking the top-priority source that has one.
     */
    suspend fun lyrics(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        sources: Set<LyricsSource> = LyricsSource.entries.toSet(),
        order: List<LyricsSource> = LyricsSource.entries,
        prioritizeSyllableSync: Boolean = false,
        isrc: String? = null,
        /** Called from the provider job itself, including for lazily-started providers. */
        onSourceStarted: ((LyricsSource) -> Unit)? = null,
        /**
         * Reports a completed provider attempt. A null result is a genuine miss;
         * a cancelled race loser is deliberately not reported as one.
         */
        onSourceResult: ((LyricsSource, Result?) -> Unit)? = null,
        /** Lets callers turn a cancelled race loser back into "not fetched". */
        onSourceCancelled: ((LyricsSource) -> Unit)? = null,
    ): Result? {
        val sequence = (order + LyricsSource.offered)
            .distinct()
            .filter { it in sources && !it.hidden }
        if (sequence.isEmpty()) return null

        // Every source but [SimpMusicLyrics] is asked for a name, and
        // YouTube's is not the name anyone catalogued. Cleaned once, here,
        // rather than by whichever source thought to do it for itself.
        val searchTitle = title.forLyricsSearch()
        val searchArtist = artist.artistForLyricsSearch()
        val cacheKey = CacheKey(
            videoId = videoId,
            title = searchTitle,
            artist = searchArtist,
            album = album,
            isrc = isrc?.takeIf { it.isNotBlank() },
            sequence = sequence,
            prioritizeSyllableSync = prioritizeSyllableSync,
            hasDuration = durationMs > 0L,
        )
        resultCache[cacheKey]?.let { cached ->
            cached.sources.forEach { (source, res) -> onSourceResult?.invoke(source, res) }
            if (cached.winner != null && cached.winner.source !in cached.sources) {
                onSourceResult?.invoke(cached.winner.source, cached.winner)
            }
            return cached.winner
        }
        persistedLyricsFor(videoId, searchTitle, searchArtist, sequence, prioritizeSyllableSync)?.let { persisted ->
            resultCache[cacheKey] = CachedLookup(persisted, mapOf(persisted.source to persisted), System.currentTimeMillis())
            onSourceResult?.invoke(persisted.source, persisted)
            return persisted
        }

        // Bucket duration to 2s so rounded track lengths and exact decoder durations coalesce.
        val lookupKey = LookupKey(cacheKey, durationMs / 2_000L)
        val listener = LookupListener(onSourceStarted, onSourceResult, onSourceCancelled)
        val shared = acquireLookup(lookupKey, listener) { shared ->
            runLookup(
                videoId = videoId,
                searchTitle = searchTitle,
                searchArtist = searchArtist,
                durationMs = durationMs,
                album = album,
                sequence = sequence,
                prioritizeSyllableSync = prioritizeSyllableSync,
                isrc = isrc,
                cacheKey = cacheKey,
                shared = shared,
            )
        }
        return try {
            shared.deferred.await()
        } finally {
            releaseLookup(lookupKey, shared, listener)
        }
    }

    private suspend fun runLookup(
        videoId: String,
        searchTitle: String,
        searchArtist: String,
        durationMs: Long,
        album: String?,
        sequence: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
        isrc: String?,
        cacheKey: CacheKey,
        shared: SharedLookup,
    ): Result? = coroutineScope {
        val persistedIsrc = persistedIsrcFor(videoId, searchTitle, searchArtist)
        val knownIsrc = isrc?.takeIf { it.isNotBlank() } ?: isrcs[videoId] ?: persistedIsrc
        val knownUrl = persistedUrlFor(videoId, searchTitle, searchArtist)
        val documents = SharedDocuments(this)
        val resolvedUrls = ConcurrentHashMap<LyricsSource, String>()
        val resolvedIsrcs = ConcurrentHashMap<LyricsSource, String>()
        val ordered = orderForLookup(sequence, videoId, searchTitle, searchArtist)
        val trackSticky = trackStickySource(sequence, videoId, searchTitle, searchArtist)
        val hasWordSticky = hasAppleSticky(sequence, videoId, searchTitle, searchArtist)
        val hasFallbackSticky = hasFallbackSticky(sequence, videoId, searchTitle, searchArtist)

        val wordFirstRequiresSearch = ordered.firstOrNull { it.wordSynced } == LyricsSource.LRC_RED &&
            knownIsrc == null &&
            knownUrl == null
        val canTrySingleWordSticky = hasWordSticky && !wordFirstRequiresSearch

        val jobs = HashMap<LyricsSource, Deferred<Result?>>(ordered.size)
        fun deferredFor(source: LyricsSource): Deferred<Result?> =
            jobs.getOrPut(source) {
                async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    shared.notifyStarted(source)
                    try {
                        val fetched = withTimeoutOrNull(PROVIDER_TIMEOUT_MS) {
                            fetch(
                                source,
                                videoId,
                                searchTitle,
                                searchArtist,
                                durationMs,
                                album,
                                knownIsrc,
                                knownUrl,
                                hit = null,
                                documents::get,
                                onResolved = { resolvedIsrc, resolvedUrl ->
                                    if (!resolvedIsrc.isNullOrBlank()) resolvedIsrcs[source] = resolvedIsrc
                                    if (!resolvedUrl.isNullOrBlank()) resolvedUrls[source] = resolvedUrl
                                },
                            )
                        }
                        val found = fetched?.let { result(source, it) }
                        if (found != null) {
                            sourceCooldownUntilMs.remove(source)
                        }
                        shared.notifyResult(source, found)
                        found
                    } catch (cancelled: CancellationException) {
                        shared.notifyCancelled(source)
                        throw cancelled
                    } catch (_: Exception) {
                        if (ordered.size > 1) {
                            sourceCooldownUntilMs[source] = System.currentTimeMillis() + FAILURE_COOLDOWN_MS
                        }
                        shared.notifyResult(source, null)
                        null
                    }
                }
            }

        try {
            val winner = when {
                // Exact non-Apple track hit synced from another device: try it once cleanly first.
                trackSticky != null && !trackSticky.wordSynced -> {
                    val onlyTrack = deferredFor(trackSticky).await()
                    if (onlyTrack != null && (onlyTrack.lines.any { it.timeMs > 0 } || !prioritizeSyllableSync)) {
                        onlyTrack
                    } else {
                        pickTwoTier(
                            ordered.filter { it != trackSticky },
                            hasWordSticky = canTrySingleWordSticky,
                            hasFallbackSticky = false,
                            prioritizeSyllableSync = prioritizeSyllableSync,
                            existingFallback = onlyTrack,
                            startJob = ::deferredFor,
                        )
                    }
                }
                else -> pickTwoTier(
                    ordered,
                    hasWordSticky = canTrySingleWordSticky,
                    hasFallbackSticky = hasFallbackSticky,
                    prioritizeSyllableSync = prioritizeSyllableSync,
                    existingFallback = null,
                    startJob = ::deferredFor,
                )
            }
            val snapshot = synchronized(shared.lock) { shared.results.toMap() }
            // Only cache positive hits: caching a null miss hides tracks whose
            // lookup failed transiently (timeout, rate limit, partial metadata).
            if (winner != null) {
                resultCache[cacheKey] = CachedLookup(winner, snapshot, System.currentTimeMillis())
                // Do not lock in a non-Apple fallback when duration was unknown (`0ms`), since
                // duration-matched Apple providers (BetterLyrics, lrc.red) will be asked once ready.
                if (winner.source.wordSynced || durationMs > 0L) {
                    val winnerUrl = resolvedUrls[winner.source]
                    val winnerIsrc = resolvedIsrcs[winner.source] ?: isrcs[videoId]
                    recordProviderHit(videoId, searchTitle, searchArtist, winner, winnerUrl, winnerIsrc)
                }
            }
            winner
        } finally {
            jobs.values.forEach { it.cancel() }
            documents.cancel()
        }
    }

    /**
     * Tries Apple / word-synced providers first (sticky 1-request fast path, then remaining
     * healthy Apple providers concurrently within [APPLE_TAIL_TIMEOUT_MS] when fallbacks exist),
     * falling back to standard providers only if Apple sources have no timely match.
     */
    private suspend fun pickTwoTier(
        ordered: List<LyricsSource>,
        hasWordSticky: Boolean,
        hasFallbackSticky: Boolean,
        prioritizeSyllableSync: Boolean,
        existingFallback: Result?,
        startJob: (LyricsSource) -> Deferred<Result?>,
    ): Result? {
        val wordSources = ordered.filter { it.wordSynced }
        val fallbackSources = ordered.filterNot { it.wordSynced }
        var bestLine: Result? = existingFallback?.takeIf { it.lines.any { l -> l.timeMs > 0 } }
        var bestPlain: Result? = existingFallback?.takeIf { bestLine == null }

        fun noteCandidate(candidate: Result) {
            if (candidate.lines.any { it.timeMs > 0 }) {
                if (bestLine == null) bestLine = candidate
            } else if (bestPlain == null) {
                bestPlain = candidate
            }
        }

        suspend fun runGroup(group: List<LyricsSource>, tryFirstAlone: Boolean, tailTimeoutMs: Long?): Result? {
            if (group.isEmpty()) return null
            var tailStart = 0
            if (tryFirstAlone) {
                val first = runCatching { startJob(group.first()).await() }.getOrNull()
                if (first != null) {
                    if (first.lines.any { it.isWordSynced }) return first
                    if (first.lines.any { it.timeMs > 0 }) {
                        if (!prioritizeSyllableSync || group.none { it.wordSynced && it != first.source }) return first
                        if (bestLine == null) bestLine = first
                    } else if (bestPlain == null) {
                        bestPlain = first
                    }
                }
                tailStart = 1
            }
            if (tailStart >= group.size) return null
            val now = System.currentTimeMillis()
            val rest = group.subList(tailStart, group.size)
            val restHealthy = rest.filterNot { isSourceCooled(it, now) }
            val restCooled = rest.filter { isSourceCooled(it, now) }
            // Launch healthy sources in this tier concurrently so a miss across 2-3 backup hosts
            // finishes in one RTT instead of sequential timeouts.
            val launched = restHealthy.map { it to startJob(it).also { d -> d.start() } } +
                restCooled.map { it to startJob(it) }
            val racing = launched.map { (s, d) -> s to suspend { d.await() } }
            val picked = if (tailTimeoutMs != null) {
                withTimeoutOrNull(tailTimeoutMs) { pick(racing, prioritizeSyllableSync, ::noteCandidate) }
            } else {
                pick(racing, prioritizeSyllableSync, ::noteCandidate)
            }
            if (picked != null) {
                if (picked.lines.any { it.isWordSynced }) return picked
                noteCandidate(picked)
                if (!prioritizeSyllableSync && picked.lines.any { it.timeMs > 0 }) return picked
            }
            return null
        }

        val appleTailLimit = APPLE_TAIL_TIMEOUT_MS.takeIf { fallbackSources.isNotEmpty() }
        runGroup(wordSources, tryFirstAlone = hasWordSticky, tailTimeoutMs = appleTailLimit)?.let { return it }
        // Even if a wordSynced provider returned line-synced only (e.g. Apple Line TTML), prefer
        // it ahead of non-wordSynced fallbacks when syllable sync wasn't explicitly prioritized.
        if (!prioritizeSyllableSync && bestLine != null) return bestLine

        runGroup(fallbackSources, tryFirstAlone = hasFallbackSticky, tailTimeoutMs = null)?.let { return it }
        return bestLine ?: bestPlain
    }

    private data class CacheKey(
        val videoId: String,
        val title: String,
        val artist: String,
        val album: String?,
        val isrc: String?,
        val sequence: List<LyricsSource>,
        val prioritizeSyllableSync: Boolean,
        val hasDuration: Boolean = true,
    )

    private data class LookupKey(
        val cacheKey: CacheKey,
        val durationBucket: Long,
    )

    private class CachedLookup(
        val winner: Result?,
        val sources: Map<LyricsSource, Result?>,
        val cachedAtMs: Long,
    )

    private class LookupListener(
        val onStarted: ((LyricsSource) -> Unit)?,
        val onResult: ((LyricsSource, Result?) -> Unit)?,
        val onCancelled: ((LyricsSource) -> Unit)?,
    )

    private class SharedLookup {
        val deferred = CompletableDeferred<Result?>()
        val waiters = AtomicInteger(0)
        val lock = Any()
        val started = LinkedHashSet<LyricsSource>()
        val results = LinkedHashMap<LyricsSource, Result?>()
        val cancelled = LinkedHashSet<LyricsSource>()
        val listeners = ArrayList<LookupListener>()
        @Volatile
        var job: Job? = null

        fun attach(listener: LookupListener) {
            val startedCopy: List<LyricsSource>
            val resultsCopy: Map<LyricsSource, Result?>
            val cancelledCopy: List<LyricsSource>
            synchronized(lock) {
                waiters.incrementAndGet()
                listeners += listener
                startedCopy = started.toList()
                resultsCopy = results.toMap()
                cancelledCopy = cancelled.toList()
            }
            startedCopy.forEach { listener.onStarted?.invoke(it) }
            resultsCopy.forEach { (s, r) -> listener.onResult?.invoke(s, r) }
            cancelledCopy.forEach { listener.onCancelled?.invoke(it) }
        }

        fun notifyStarted(source: LyricsSource) {
            val snapshot = synchronized(lock) {
                started += source
                listeners.toList()
            }
            snapshot.forEach { it.onStarted?.invoke(source) }
        }

        fun notifyResult(source: LyricsSource, result: Result?) {
            val snapshot = synchronized(lock) {
                results[source] = result
                listeners.toList()
            }
            snapshot.forEach { it.onResult?.invoke(source, result) }
        }

        fun notifyCancelled(source: LyricsSource) {
            val snapshot = synchronized(lock) {
                cancelled += source
                listeners.toList()
            }
            snapshot.forEach { it.onCancelled?.invoke(source) }
        }
    }

    private const val RESULT_CACHE_SIZE = 64

    private val resultCache: MutableMap<CacheKey, CachedLookup> = Collections.synchronizedMap(
        object : LinkedHashMap<CacheKey, CachedLookup>(RESULT_CACHE_SIZE, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<CacheKey, CachedLookup>) = size > RESULT_CACHE_SIZE
        },
    )

    private val lookupScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val inFlight = ConcurrentHashMap<LookupKey, SharedLookup>()

    private fun acquireLookup(
        key: LookupKey,
        listener: LookupListener,
        runner: suspend (SharedLookup) -> Result?,
    ): SharedLookup {
        while (true) {
            val existing = inFlight[key]
            if (existing != null) {
                synchronized(existing.lock) {
                    if (existing.waiters.get() > 0 || !existing.deferred.isCompleted) {
                        existing.attach(listener)
                        return existing
                    }
                }
            }
            val created = SharedLookup()
            if (inFlight.putIfAbsent(key, created) == null) {
                created.attach(listener)
                created.job = lookupScope.launch {
                    try {
                        created.deferred.complete(runner(created))
                    } catch (c: CancellationException) {
                        created.deferred.cancel(c)
                        throw c
                    } catch (t: Throwable) {
                        created.deferred.completeExceptionally(t)
                    } finally {
                        inFlight.remove(key, created)
                    }
                }
                return created
            }
        }
    }

    private fun releaseLookup(key: LookupKey, shared: SharedLookup, listener: LookupListener) {
        val shouldCancel = synchronized(shared.lock) {
            shared.listeners -= listener
            shared.waiters.decrementAndGet() <= 0 && !shared.deferred.isCompleted
        }
        if (shouldCancel) {
            inFlight.remove(key, shared)
            shared.job?.cancel()
        }
    }

    /**
     * The first word-synced result in [racing] order; failing that, the first
     * line-synced one; failing that, the first plain one. Without
     * [prioritizeSyllableSync], the first timed result wins outright.
     *
     * Plain and line-synced are kept apart: a plain result that happened to
     * arrive first must not shadow a line-synced one further down the order.
     */
    internal suspend fun pick(
        racing: List<Pair<LyricsSource, suspend () -> Result?>>,
        prioritizeSyllableSync: Boolean,
        onCandidate: ((Result) -> Unit)? = null,
    ): Result? {
        var lineSynced: Result? = null
        var plain: Result? = null
        for ((source, await) in racing) {
            // If we already found a line-synced or better result, skip Genius completely
            if ((lineSynced ?: plain) != null && source == LyricsSource.GENIUS) continue

            val found = runCatching { await() }.getOrNull() ?: continue
            if (found.lines.any { it.isWordSynced }) return found
            if (found.lines.any { it.timeMs > 0 }) {
                onCandidate?.invoke(found)
                if (!prioritizeSyllableSync) return found
                if (lineSynced == null) lineSynced = found
            } else if (plain == null) {
                onCandidate?.invoke(found)
                plain = found
            }
        }
        return lineSynced ?: plain
    }

    private suspend fun fetch(
        source: LyricsSource,
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        isrc: String?,
        knownUrl: String?,
        /** What [identify] already found, where it ran; saves a second search. */
        hit: BiniLyrics.Hit?,
        /** Fetches a document once per lookup, however many sources want it. */
        get: suspend (String) -> String?,
        onResolved: ((isrc: String?, url: String?) -> Unit)? = null,
    ): List<LyricLine>? {
        val found = when (source) {
            LyricsSource.LRC_RED -> LrcRed.lyrics(
                title, artist, durationMs, isrc, get,
                knownUrl = knownUrl?.takeIf { it.startsWith("https://lrc.red/", ignoreCase = true) },
                onResolved = { resolvedIsrc, url -> onResolved?.invoke(resolvedIsrc, url) },
            )
            LyricsSource.BETTER_LYRICS -> BetterLyrics.lyrics(title, artist, durationMs, album)
            LyricsSource.BETTER_LYRICS_PORTATO -> BetterLyrics.portato(title, artist, durationMs, album)
            LyricsSource.BINI_LYRICS ->
                (hit?.let { BiniLyrics.lyricsFor(it, get) }
                    ?: BiniLyrics.lyrics(
                        title, artist, durationMs, album, isrc, get,
                        knownUrl = knownUrl,
                    ))
                    ?.also {
                        remember(videoId, it.isrc)
                        onResolved?.invoke(it.isrc, it.url)
                    }
                    ?.lines
            LyricsSource.UNISON -> Unison.lyrics(title, artist, durationMs, album)
            LyricsSource.SIMP_MUSIC -> SimpMusicLyrics.lyrics(videoId, durationMs)
            LyricsSource.YOUTUBE_TRANSCRIPT -> YouTubeTranscriptLyrics.lyrics(videoId)
            LyricsSource.YOUTUBE_MUSIC -> YouTubeMusicLyrics.lyrics(videoId)
            LyricsSource.LRCLIB -> LrcLib.lyrics(title, artist, durationMs)
            LyricsSource.KUGOU -> KuGou.lyrics(title, artist, durationMs, album)
            LyricsSource.MEGALOBIZ -> Megalobiz.lyrics(title, artist)
            LyricsSource.GENIUS -> Genius.lyrics(title, artist)
        }
        // Reject instrumental notices and credit-only responses, and trim leading/trailing
        // metadata/credit headers so providers with only credits fall through to real lyrics.
        return found?.let { cleanAndValidateLyrics(it, title, artist) }
    }

    /**
     * Strips leading/trailing strict credit or metadata lines (e.g. "Written by: ...",
     * "Lyrics by：", "Composed by：", "Produced by：", "作词 : ...", "Copyright ..."),
     * plus leading "<Title> - <Artist>" headers (e.g. QQ Music / BetterLyrics Portato),
     * and rejects responses that contain no real sung lyrics after stripping.
     */
    internal fun cleanAndValidateLyrics(
        lines: List<LyricLine>,
        title: String = "",
        artist: String = "",
    ): List<LyricLine>? {
        if (lines.isEmpty() || KuGou.isInstrumentalNotice(lines)) return null
        var start = 0
        while (start < lines.size) {
            val text = lines[start].text.trim()
            if (text.isEmpty() || isCreditLine(text)) {
                start++
                continue
            }
            if (isOpeningHeaderLine(lines, start, title, artist)) {
                start++
                continue
            }
            break
        }
        if (start >= lines.size) return null
        val end = lines.indexOfLast { it.text.isNotBlank() && !isCreditLine(it.text) }
        if (end < start) return null
        val trimmed = lines.subList(start, end + 1)
        val sungCount = trimmed.count { line ->
            val t = line.text.trim()
            t.isNotEmpty() && !isCreditLine(t) && !Genius.isSectionHeader(t) && !KuGou.isInstrumentalNotice(listOf(line))
        }
        return trimmed.takeIf { sungCount > 0 }
    }

    private fun isOpeningHeaderLine(
        lines: List<LyricLine>,
        index: Int,
        title: String,
        artist: String,
    ): Boolean {
        val raw = lines[index].text.trim()
        val match = HEADER_SEPARATOR.find(raw) ?: return false
        val left = raw.substring(0, match.range.first).trim()
        val right = raw.substring(match.range.last + 1).trim()
        if (left.isEmpty() || right.isEmpty()) return false
        // If followed immediately by a strict credit line ("Lyrics by:", "Written by:", etc.),
        // treat an opening "X - Y" line as a song header even when names include transliterations.
        val nextNonBlank = ((index + 1) until minOf(lines.size, index + 3))
            .firstOrNull { lines[it].text.isNotBlank() }
        if (nextNonBlank != null && isCreditLine(lines[nextNonBlank].text)) return true
        // Otherwise only strip when it clearly matches the playing song's title and artist.
        val normTitle = normalizeHeaderToken(title)
        val normArtist = normalizeHeaderToken(artist)
        if (normTitle.isNotEmpty() && normArtist.isNotEmpty()) {
            val normLeft = normalizeHeaderToken(left)
            val normRight = normalizeHeaderToken(right)
            if ((normLeft == normTitle || normLeft.startsWith(normTitle)) &&
                (normRight.contains(normArtist) || normArtist.contains(normRight))
            ) {
                return true
            }
        }
        return false
    }

    private fun normalizeHeaderToken(raw: String): String =
        raw.lowercase()
            .replace(HEADER_BRACKETS, "")
            .replace(HEADER_NON_ALNUM, " ")
            .trim()

    private fun isCreditLine(raw: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty()) return false
        if (CREDIT_SYMBOL_PREFIX.containsMatchIn(text)) return true
        return CREDIT_LABEL_LINE.matches(text)
    }

    private val HEADER_SEPARATOR = Regex("""\s[-—–]\s""")
    private val HEADER_BRACKETS = Regex("""[\(\[（【][^)\]）】]*[\)\]）】]""")
    private val HEADER_NON_ALNUM = Regex("""[^\p{L}\p{N}]+""")
    private val CREDIT_SYMBOL_PREFIX = Regex("""^(?:©|℗|\(c\)|\(p\)|https?://|www\.)""", RegexOption.IGNORE_CASE)
    private val CREDIT_LABEL_LINE = Regex(
        """^(?:lyrics?(?:\s+by)?|lyricist|written(?:\s+by)?|words(?:\s+by)?|composed(?:\s+by)?|composer|music(?:\s+by)?|arranged(?:\s+by)?|arranger|produced(?:\s+by)?|producer|mixed(?:\s+by)?|mixing|mastered(?:\s+by)?|mastering|engineered(?:\s+by)?|engineer|recorded(?:\s+by)?|recording|performed(?:\s+by)?|vocals?|backing\s+vocals?|background\s+vocals?|publisher|publishing|copyright|license|source|synced\s+by|sync\s+by|lrc\s+by|edited\s+by|translated\s+by|transcribed\s+by|credits?|artist|singer|title|song|album|op|sp|isrc|作词|词|作曲|曲|编曲|制作人|制作|监制|统筹|混音|母带|录音|和声|和音|吉他|贝斯|鼓|键盘|弦乐|钢琴|提琴|演唱|歌手|原唱|翻唱|发行|出品|营销|策划|文案|封面|鸣谢|版权|歌词|작사|작곡|편곡|作詞|作曲|編曲)\s*[:：\-—–]\s*\S.*$""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Whichever source won, its lines get the same last pass: the answering
     * vocal split off the lead so it can be drawn under it. Done here rather
     * than in each parser because most of them write it as a bracket and only
     * [TtmlLyrics] knows it structurally — [withBackgroundVocals] leaves that
     * one's own split alone.
     */
    private fun result(source: LyricsSource, lines: List<LyricLine>) =
        Result(source, lines.withBackgroundVocals())

    /**
     * Longest the lookup will wait to find out which recording this is.
     *
     * Short on purpose. Knowing the recording makes every match better, but not
     * knowing it only puts things back where they were a release ago, and a
     * lyrics panel sitting empty because one host is having a slow morning is a
     * worse failure than a fuzzy match.
     */
    private const val IDENTIFY_TIMEOUT_MS = 2_500L
    private const val PROVIDER_TIMEOUT_MS = 8_500L
    private const val APPLE_TAIL_TIMEOUT_MS = 3_500L
    private const val FAILURE_COOLDOWN_MS = 60_000L
    private const val MAX_ARTIST_SOURCES = 80
    private const val MAX_TRACK_SOURCES = 240
    private const val MAX_PERSISTED_LYRICS = 120
    private const val CACHE_VERSION = 5

    private val cacheLock = Any()
    private var cacheEpoch = 0L

    fun currentCacheEpoch(): Long = synchronized(cacheLock) { cacheEpoch }

    @Volatile
    private var preferredAppleSource: LyricsSource? = null

    @Volatile
    private var preferredFallbackSource: LyricsSource? = null

    private val artistAppleSources = lruMap<String, LyricsSource>(MAX_ARTIST_SOURCES)
    private val artistFallbackSources = lruMap<String, LyricsSource>(MAX_ARTIST_SOURCES)
    private val trackSources = lruMap<String, LyricsSource>(MAX_TRACK_SOURCES)
    private val trackUrls = lruMap<String, String>(MAX_TRACK_SOURCES)
    private val trackIsrcs = lruMap<String, String>(MAX_TRACK_SOURCES)
    private val persistedLyrics = lruMap<String, StoredSongLyrics>(MAX_PERSISTED_LYRICS)
    private val sourceCooldownUntilMs = ConcurrentHashMap<LyricsSource, Long>()

    private fun hostFor(source: LyricsSource): String? = when (source) {
        LyricsSource.LRC_RED -> "lrc.red"
        LyricsSource.BINI_LYRICS -> "lyrics-api.binimum.org"
        LyricsSource.BETTER_LYRICS, LyricsSource.BETTER_LYRICS_PORTATO -> "lyrics-api.boidu.dev"
        LyricsSource.SIMP_MUSIC -> "api-lyrics.simpmusic.org"
        LyricsSource.UNISON -> "unison.boidu.dev"
        LyricsSource.LRCLIB -> "lrclib.net"
        else -> null
    }

    private fun isSourceCooled(source: LyricsSource, nowMs: Long = System.currentTimeMillis()): Boolean {
        if ((sourceCooldownUntilMs[source] ?: 0L) > nowMs) return true
        val host = hostFor(source) ?: return false
        return isLyricsHostBlocked(host)
    }

    /** Invoked after a provider or lyrics cache change so callers can persist & sync it. */
    @Volatile
    var onProviderCacheUpdated: ((providerJson: String, lyricsJson: String) -> Unit)? = null

    @Serializable
    private data class ProviderCachePayload(
        val version: Int = 1,
        val preferredApple: String? = null,
        val appleArtists: Map<String, String> = emptyMap(),
        val preferredFallback: String? = null,
        val fallbackArtists: Map<String, String> = emptyMap(),
        val tracks: Map<String, String> = emptyMap(),
        val trackUrls: Map<String, String> = emptyMap(),
        val trackIsrcs: Map<String, String> = emptyMap(),
    )

    @Serializable
    private data class StoredSyllable(
        val startMs: Long,
        val endMs: Long,
        val startChar: Int,
        val endChar: Int,
    )

    @Serializable
    private data class StoredWord(
        val startMs: Long,
        val endMs: Long,
        val text: String,
        val syllables: List<StoredSyllable> = emptyList(),
    )

    @Serializable
    private data class StoredLine(
        val timeMs: Long,
        val text: String,
        val words: List<StoredWord> = emptyList(),
        val sungUntilMs: Long? = null,
        val background: StoredLine? = null,
        val alignment: String = LyricAlignment.Start.name,
    )

    @Serializable
    private data class StoredSongLyrics(
        val key: String,
        val source: String,
        val lines: List<StoredLine>,
        val savedAtMs: Long,
    )

    @Serializable
    private data class LyricsCachePayload(
        val version: Int = 1,
        val entries: List<StoredSongLyrics> = emptyList(),
    )

    fun exportProviderCacheJson(): String = synchronized(cacheLock) {
        lyricsJson.encodeToString(
            ProviderCachePayload(
                version = CACHE_VERSION,
                preferredApple = preferredAppleSource?.name,
                appleArtists = artistAppleSources.mapValues { it.value.name },
                preferredFallback = preferredFallbackSource?.name,
                fallbackArtists = artistFallbackSources.mapValues { it.value.name },
                tracks = trackSources.mapValues { it.value.name },
                trackUrls = trackUrls.toMap(),
                trackIsrcs = trackIsrcs.toMap(),
            ),
        )
    }

    fun exportCachedLyricsJson(): String = synchronized(cacheLock) {
        lyricsJson.encodeToString(LyricsCachePayload(version = CACHE_VERSION, entries = persistedLyrics.values.toList()))
    }

    fun importProviderCache(
        providerJson: String?,
        lyricsCacheJson: String? = null,
        mergeIfUnchangedSince: Long? = null,
    ) {
        val providerPayload = if (!providerJson.isNullOrBlank()) {
            try {
                lyricsJson.decodeFromString(ProviderCachePayload.serializer(), providerJson)
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        val lyricsPayload = if (!lyricsCacheJson.isNullOrBlank()) {
            try {
                lyricsJson.decodeFromString(LyricsCachePayload.serializer(), lyricsCacheJson)
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        if (providerPayload == null && lyricsPayload == null) return
        val merge = mergeIfUnchangedSince != null
        synchronized(cacheLock) {
            if (merge && cacheEpoch != mergeIfUnchangedSince) return
            providerPayload?.let { payload ->
                if (!merge) {
                    preferredAppleSource = null
                    preferredFallbackSource = null
                    artistAppleSources.clear()
                    artistFallbackSources.clear()
                    trackSources.clear()
                    trackUrls.clear()
                    trackIsrcs.clear()
                }
                // Drop legacy v1 caches where non-Apple fallbacks shadowed Apple providers.
                if (payload.version >= CACHE_VERSION) {
                    if (preferredAppleSource == null) {
                        preferredAppleSource = payload.preferredApple
                            ?.let { name -> LyricsSource.entries.firstOrNull { it.name == name && !it.hidden && it.wordSynced } }
                    }
                    val existingAppleArtists = if (merge) artistAppleSources.toMap() else emptyMap()
                    if (merge) artistAppleSources.clear()
                    payload.appleArtists.forEach { (k, v) ->
                        LyricsSource.entries.firstOrNull { it.name == v && !it.hidden && it.wordSynced }
                            ?.let { artistAppleSources[k] = it }
                    }
                    existingAppleArtists.forEach { (k, v) -> artistAppleSources[k] = v }
                    if (preferredFallbackSource == null) {
                        preferredFallbackSource = payload.preferredFallback
                            ?.let { name -> LyricsSource.entries.firstOrNull { it.name == name && !it.hidden && !it.wordSynced } }
                    }
                    val existingFallbackArtists = if (merge) artistFallbackSources.toMap() else emptyMap()
                    if (merge) artistFallbackSources.clear()
                    payload.fallbackArtists.forEach { (k, v) ->
                        LyricsSource.entries.firstOrNull { it.name == v && !it.hidden && !it.wordSynced }
                            ?.let { artistFallbackSources[k] = it }
                    }
                    existingFallbackArtists.forEach { (k, v) -> artistFallbackSources[k] = v }
                    val existingTracks = if (merge) trackSources.toMap() else emptyMap()
                    if (merge) trackSources.clear()
                    payload.tracks.forEach { (k, v) ->
                        LyricsSource.entries.firstOrNull { it.name == v && !it.hidden }
                            ?.let { trackSources[k] = it }
                    }
                    existingTracks.forEach { (k, v) -> trackSources[k] = v }
                    val existingUrls = if (merge) trackUrls.toMap() else emptyMap()
                    if (merge) trackUrls.clear()
                    payload.trackUrls.forEach { (k, v) ->
                        if (k.isNotBlank() && v.isNotBlank()) trackUrls[k] = v
                    }
                    existingUrls.forEach { (k, v) -> trackUrls[k] = v }
                    val existingIsrcs = if (merge) trackIsrcs.toMap() else emptyMap()
                    if (merge) trackIsrcs.clear()
                    payload.trackIsrcs.forEach { (k, v) ->
                        if (k.isNotBlank() && v.isNotBlank()) trackIsrcs[k] = v
                    }
                    existingIsrcs.forEach { (k, v) -> trackIsrcs[k] = v }
                }
            }
            lyricsPayload?.let { payload ->
                val existingLyrics = if (merge) persistedLyrics.toMap() else emptyMap()
                persistedLyrics.clear()
                if (payload.version >= CACHE_VERSION) {
                    payload.entries.takeLast(MAX_PERSISTED_LYRICS).forEach { entry ->
                        if (entry.key.isNotBlank() && entry.lines.isNotEmpty()) {
                            persistedLyrics[entry.key] = entry
                        }
                    }
                }
                existingLyrics.forEach { (k, v) -> persistedLyrics[k] = v }
            }
        }
    }

    fun clearSyncedCache() {
        synchronized(cacheLock) {
            cacheEpoch++
            preferredAppleSource = null
            preferredFallbackSource = null
            artistAppleSources.clear()
            artistFallbackSources.clear()
            trackSources.clear()
            trackUrls.clear()
            trackIsrcs.clear()
            persistedLyrics.clear()
        }
        resultCache.clear()
        sourceCooldownUntilMs.clear()
        clearBlockedLyricsHosts()
    }

    internal fun trackStickySource(
        sequence: List<LyricsSource>,
        videoId: String,
        title: String,
        artist: String,
    ): LyricsSource? {
        val tKey = normalizedTrackKey(title, artist)
        return synchronized(cacheLock) {
            (videoId.takeIf { it.isNotBlank() }?.let { trackSources[it] } ?: trackSources[tKey])
        }?.takeIf { it in sequence }
    }

    private fun hasAppleSticky(
        sequence: List<LyricsSource>,
        videoId: String,
        title: String,
        artist: String,
    ): Boolean {
        val tKey = normalizedTrackKey(title, artist)
        val aKey = normalizedArtistKey(artist)
        val word = sequence.filter { it.wordSynced }
        return synchronized(cacheLock) {
            (videoId.takeIf { it.isNotBlank() }?.let { trackSources[it] }?.takeIf { it.wordSynced }
                ?: trackSources[tKey]?.takeIf { it.wordSynced }
                ?: artistAppleSources[aKey]
                ?: preferredAppleSource)
        }?.let { it in word } == true
    }

    private fun hasFallbackSticky(
        sequence: List<LyricsSource>,
        videoId: String,
        title: String,
        artist: String,
    ): Boolean {
        val tKey = normalizedTrackKey(title, artist)
        val aKey = normalizedArtistKey(artist)
        val standard = sequence.filterNot { it.wordSynced }
        return synchronized(cacheLock) {
            (videoId.takeIf { it.isNotBlank() }?.let { trackSources[it] }?.takeIf { !it.wordSynced }
                ?: trackSources[tKey]?.takeIf { !it.wordSynced }
                ?: artistFallbackSources[aKey]
                ?: preferredFallbackSource)
        }?.let { it in standard } == true
    }

    internal fun orderForLookup(
        sequence: List<LyricsSource>,
        videoId: String,
        title: String,
        artist: String,
    ): List<LyricsSource> {
        if (sequence.size <= 1) return sequence
        val trackKey = normalizedTrackKey(title, artist)
        val artistKey = normalizedArtistKey(artist)
        val (appleSticky, fallbackSticky) = synchronized(cacheLock) {
            val tSticky = videoId.takeIf { it.isNotBlank() }?.let { trackSources[it] } ?: trackSources[trackKey]
            val aSticky = tSticky?.takeIf { it.wordSynced } ?: artistAppleSources[artistKey] ?: preferredAppleSource
            val fSticky = tSticky?.takeIf { !it.wordSynced } ?: artistFallbackSources[artistKey] ?: preferredFallbackSource
            aSticky to fSticky
        }

        val now = System.currentTimeMillis()
        val rawWord = sequence.filter { it.wordSynced }
        // In default order (leading with LRC_RED), prioritize BetterLyrics first since it
        // serves full Apple TTML in one request (~1.8s) without LRC_RED search latency or
        // Cloudflare challenges on BiniLyrics.
        val defaultWordBase = if (rawWord.firstOrNull() == LyricsSource.LRC_RED && LyricsSource.BETTER_LYRICS in rawWord) {
            buildList {
                add(LyricsSource.BETTER_LYRICS)
                rawWord.forEach { if (it != LyricsSource.BETTER_LYRICS && it != LyricsSource.BINI_LYRICS) add(it) }
                if (LyricsSource.BINI_LYRICS in rawWord) add(LyricsSource.BINI_LYRICS)
            }
        } else {
            rawWord
        }
        val activeAppleSticky = appleSticky?.takeIf { it in defaultWordBase }
        val orderedWord = buildList {
            if (activeAppleSticky != null) add(activeAppleSticky)
            defaultWordBase.forEach { if (it != activeAppleSticky) add(it) }
        }
        val healthyWord = orderedWord.filterNot { isSourceCooled(it, now) }
        val cooledWord = orderedWord.filter { isSourceCooled(it, now) }

        val rawFallback = sequence.filterNot { it.wordSynced }
        val activeFallbackSticky = fallbackSticky?.takeIf { it in rawFallback }
        val orderedFallback = buildList {
            if (activeFallbackSticky != null) add(activeFallbackSticky)
            rawFallback.forEach { if (it != activeFallbackSticky) add(it) }
        }
        val healthyFallback = orderedFallback.filterNot { isSourceCooled(it, now) }
        val cooledFallback = orderedFallback.filter { isSourceCooled(it, now) }

        return healthyWord + cooledWord + healthyFallback + cooledFallback
    }

    internal fun persistedUrlFor(videoId: String, title: String, artist: String): String? {
        val tKey = normalizedTrackKey(title, artist)
        return synchronized(cacheLock) {
            videoId.takeIf { it.isNotBlank() }?.let { trackUrls[it] } ?: trackUrls[tKey]
        }
    }

    internal fun persistedIsrcFor(videoId: String, title: String, artist: String): String? {
        val tKey = normalizedTrackKey(title, artist)
        return synchronized(cacheLock) {
            videoId.takeIf { it.isNotBlank() }?.let { trackIsrcs[it] } ?: trackIsrcs[tKey]
        }
    }

    private fun persistedLyricsFor(
        videoId: String,
        title: String,
        artist: String,
        sequence: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
    ): Result? {
        val tKey = normalizedTrackKey(title, artist)
        val stored = synchronized(cacheLock) {
            (videoId.takeIf { it.isNotBlank() }?.let { persistedLyrics[it] } ?: persistedLyrics[tKey])
        } ?: return null
        val source = LyricsSource.entries.firstOrNull { it.name == stored.source && it in sequence } ?: return null
        val rawLines = stored.lines.map(::toLyricLine)
        val lines = cleanAndValidateLyrics(rawLines, title, artist) ?: return null
        if (lines.isEmpty()) return null
        // If user enabled syllable priority cleanly, only serve cached line-synced if no other provider was asked.
        if (prioritizeSyllableSync && sequence.any { it.wordSynced && it != source } && lines.none { it.isWordSynced }) {
            return null
        }
        return Result(source, lines)
    }

    private fun recordProviderHit(
        videoId: String,
        title: String,
        artist: String,
        winner: Result,
        resolvedUrl: String? = null,
        resolvedIsrc: String? = null,
    ) {
        val tKey = normalizedTrackKey(title, artist)
        val aKey = normalizedArtistKey(artist)
        val hasWordTiming = winner.lines.any { it.isWordSynced }
        val stored = StoredSongLyrics(
            key = videoId.ifBlank { tKey },
            source = winner.source.name,
            lines = winner.lines.map(::toStoredLine),
            savedAtMs = System.currentTimeMillis(),
        )
        synchronized(cacheLock) {
            if (winner.source.wordSynced && (hasWordTiming || winner.source == LyricsSource.BETTER_LYRICS || winner.source == LyricsSource.LRC_RED)) {
                preferredAppleSource = winner.source
                if (aKey.isNotBlank()) artistAppleSources[aKey] = winner.source
            } else if (!winner.source.wordSynced) {
                // Only update fallback cache so a non-Apple hit never shadows Apple timing for future tracks.
                preferredFallbackSource = winner.source
                if (aKey.isNotBlank()) artistFallbackSources[aKey] = winner.source
            }
            if (videoId.isNotBlank()) {
                trackSources[videoId] = winner.source
                if (!resolvedUrl.isNullOrBlank()) trackUrls[videoId] = resolvedUrl
                if (!resolvedIsrc.isNullOrBlank()) trackIsrcs[videoId] = resolvedIsrc
                persistedLyrics[videoId] = stored
            }
            if (tKey.isNotBlank()) {
                trackSources[tKey] = winner.source
                if (!resolvedUrl.isNullOrBlank()) trackUrls[tKey] = resolvedUrl
                if (!resolvedIsrc.isNullOrBlank()) trackIsrcs[tKey] = resolvedIsrc
                persistedLyrics[tKey] = stored.copy(key = tKey)
            }
        }
        onProviderCacheUpdated?.invoke(exportProviderCacheJson(), exportCachedLyricsJson())
    }

    private fun normalizedTrackKey(title: String, artist: String): String =
        "${title.trim().lowercase(Locale.ROOT)}|${artist.trim().lowercase(Locale.ROOT)}"

    private fun normalizedArtistKey(artist: String): String =
        artist.trim().lowercase(Locale.ROOT)

    private fun <K, V> lruMap(maxSize: Int): MutableMap<K, V> = object : LinkedHashMap<K, V>(maxSize, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<K, V>) = size > maxSize
    }

    private fun toStoredLine(line: LyricLine): StoredLine = StoredLine(
        timeMs = line.timeMs,
        text = line.text,
        words = line.words.map { w ->
            StoredWord(
                startMs = w.startMs,
                endMs = w.endMs,
                text = w.text,
                syllables = w.syllables.map { s -> StoredSyllable(s.startMs, s.endMs, s.startChar, s.endChar) },
            )
        },
        sungUntilMs = line.sungUntilMs,
        background = line.background?.let(::toStoredLine),
        alignment = line.alignment.name,
    )

    private fun toLyricLine(line: StoredLine): LyricLine = LyricLine(
        timeMs = line.timeMs,
        text = line.text,
        words = line.words.map { w ->
            LyricWord(
                startMs = w.startMs,
                endMs = w.endMs,
                text = w.text,
                syllables = w.syllables.map { s -> LyricSyllable(s.startMs, s.endMs, s.startChar, s.endChar) },
            )
        },
        sungUntilMs = line.sungUntilMs,
        background = line.background?.let(::toLyricLine),
        alignment = runCatching { LyricAlignment.valueOf(line.alignment) }.getOrDefault(LyricAlignment.Start),
    )

    /**
     * The one request made before the race: which recording is this?
     *
     * Skipped entirely when the source that answers it is switched off, and
     * given up on rather than waited out — see [IDENTIFY_TIMEOUT_MS]. What it
     * finds is remembered, so a track pays for this once rather than once per
     * lookup, and the hit is handed back so [BiniLyrics] need not search twice.
     */
    private suspend fun identify(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        sequence: List<LyricsSource>,
    ): BiniLyrics.Hit? {
        if (LyricsSource.BINI_LYRICS !in sequence) return null
        val hit = withTimeoutOrNull(IDENTIFY_TIMEOUT_MS) {
            runCatching { BiniLyrics.identify(title, artist, durationMs, album) }.getOrNull()
        }
        if (hit == null) return null
        remember(videoId, hit.isrc)
        return hit
    }

    /** How many recordings to keep in hand; see [isrcs]. */
    private const val REMEMBERED = 100

    /**
     * The recording behind a video id, once something has worked it out.
     *
     * Bounded, least-recently-used, and in memory only. This is a shortcut,
     * not a store: losing it costs one fuzzy match, which is what every lookup
     * did before any of this, and keeping it on disk would mean keeping a
     * wrong answer on disk too.
     */
    private val isrcs: MutableMap<String, String> = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(REMEMBERED, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, String>) = size > REMEMBERED
        },
    )

    private fun remember(videoId: String, isrc: String?) {
        if (isrc.isNullOrBlank() || videoId.isEmpty()) return
        isrcs.put(videoId, isrc)
    }

    /**
     * Documents fetched during one lookup, by URL, so two sources after the
     * same file make one request between them. That is the ordinary case, not
     * an edge: [BiniLyrics]' search answers with an [LrcRed] URL, and [LrcRed],
     * handed the ISRC that search found, asks for exactly that URL too.
     *
     * Each download runs in the lookup's own scope rather than the asking
     * source's, so the source that started it losing the race doesn't take
     * the other one's copy down with it; [cancel] ends whatever is left.
     */
    private class SharedDocuments(private val scope: CoroutineScope) {
        private val inFlight = ConcurrentHashMap<String, Deferred<String?>>()

        suspend fun get(url: String): String? =
            inFlight.computeIfAbsent(url) { scope.async(Dispatchers.IO) { lyricsGet(url) } }.await()

        fun cancel() = inFlight.values.forEach { it.cancel() }
    }
}
