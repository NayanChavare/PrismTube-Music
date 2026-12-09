package com.music.bitchord.data.lyrics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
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
        )
        resultCache[cacheKey]?.let { cached ->
            val expired = cached.winner == null &&
                System.currentTimeMillis() - cached.cachedAtMs > NEGATIVE_CACHE_TTL_MS
            if (!expired) {
                cached.sources.forEach { (source, res) -> onSourceResult?.invoke(source, res) }
                if (cached.winner != null && cached.winner.source !in cached.sources) {
                    onSourceResult?.invoke(cached.winner.source, cached.winner)
                }
                return cached.winner
            }
            resultCache.remove(cacheKey, cached)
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
        // Settled before anyone is asked for words, so every source that can
        // name the recording does. What the caller knows beats what we worked
        // out last time, and both beat asking again.
        val known = isrc?.takeIf { it.isNotBlank() } ?: isrcs[videoId]
        val hit = if (known == null) {
            identify(videoId, searchTitle, searchArtist, durationMs, album, sequence)
        } else {
            null
        }
        val recording = known ?: hit?.isrc?.takeIf { it.isNotBlank() }
        val documents = SharedDocuments(this)

        // Genius is a plain text web scraper. To preserve bandwidth and avoid rate-limiting,
        // it starts lazily and is only contacted if all higher-priority synced sources miss.
        val racing: List<Pair<LyricsSource, Deferred<Result?>>> = sequence.map { source ->
            val startMode = if (source == LyricsSource.GENIUS) kotlinx.coroutines.CoroutineStart.LAZY else kotlinx.coroutines.CoroutineStart.DEFAULT
            source to async(Dispatchers.IO, start = startMode) {
                shared.notifyStarted(source)
                try {
                    val found = fetch(
                        source,
                        videoId,
                        searchTitle,
                        searchArtist,
                        durationMs,
                        album,
                        recording,
                        hit,
                        documents::get,
                    )?.let { result(source, it) }
                    shared.notifyResult(source, found)
                    found
                } catch (cancelled: CancellationException) {
                    shared.notifyCancelled(source)
                    throw cancelled
                } catch (_: Exception) {
                    shared.notifyResult(source, null)
                    null
                }
            }
        }

        try {
            val winner = pick(racing.map { (source, job) -> source to suspend { job.await() } }, prioritizeSyllableSync)
            val snapshot = synchronized(shared.lock) { shared.results.toMap() }
            resultCache[cacheKey] = CachedLookup(winner, snapshot, System.currentTimeMillis())
            winner
        } finally {
            // Whoever lost the race is no longer worth waiting on, and
            // coroutineScope will not return while they are still running.
            racing.forEach { it.second.cancel() }
            documents.cancel()
        }
    }

    private data class CacheKey(
        val videoId: String,
        val title: String,
        val artist: String,
        val album: String?,
        val isrc: String?,
        val sequence: List<LyricsSource>,
        val prioritizeSyllableSync: Boolean,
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

    private const val NEGATIVE_CACHE_TTL_MS = 10 * 60_000L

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

    private const val RESULT_CACHE_SIZE = 32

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
    ): Result? {
        var lineSynced: Result? = null
        var plain: Result? = null
        for ((source, await) in racing) {
            // If we already found a line-synced or better result, skip Genius completely
            if ((lineSynced ?: plain) != null && source == LyricsSource.GENIUS) continue

            val found = runCatching { await() }.getOrNull() ?: continue
            if (found.lines.any { it.isWordSynced }) return found
            if (found.lines.any { it.timeMs > 0 }) {
                if (!prioritizeSyllableSync) return found
                if (lineSynced == null) lineSynced = found
            } else if (plain == null) {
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
        /** What [identify] already found, where it ran; saves a second search. */
        hit: BiniLyrics.Hit?,
        /** Fetches a document once per lookup, however many sources want it. */
        get: suspend (String) -> String?,
    ): List<LyricLine>? {
        val found = when (source) {
            LyricsSource.LRC_RED -> LrcRed.lyrics(title, artist, durationMs, isrc, get)
            LyricsSource.BETTER_LYRICS -> BetterLyrics.lyrics(title, artist, durationMs, album)
            LyricsSource.BETTER_LYRICS_PORTATO -> BetterLyrics.portato(title, artist, durationMs, album)
            LyricsSource.BINI_LYRICS ->
                (hit?.let { BiniLyrics.lyricsFor(it, get) }
                    ?: BiniLyrics.lyrics(title, artist, durationMs, album, isrc, get))
                    ?.also { remember(videoId, it.isrc) }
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
        // An instrumental's "pure music, please enjoy" is no lyrics, whoever relays it.
        return found?.takeUnless(KuGou::isInstrumentalNotice)
    }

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
