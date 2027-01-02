package com.music.bitchord.data

import android.content.Context
import android.util.Log
import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.DetailPage
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.LibraryState
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.SubscriptionState
import com.music.bitchord.data.model.UiState
import com.music.bitchord.ui.listenerCacheKeysOf
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Persistent + in-memory cache of remote detail pages (playlists, albums, artists).
 *
 * Scoped per listener identity (`accountId:profileId` or `guest`) so switching
 * accounts or channels never leaks another account's private playlists, and
 * signing out / removing an account purges only its cached pages.
 */
object DetailCache {

    private const val TAG = "BitChord"
    private const val DIR_NAME = "detail_cache"
    private const val MEMORY_LIMIT = 48
    private const val ARTIST_SCHEMA_VERSION = 2

    /** Opening the same complete, clean page within 5 minutes needs zero network round-trips. */
    const val FRESH_WINDOW_MS = 300_000L

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    private val writeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "detail-cache-io").apply { isDaemon = true }
    }

    @Volatile
    private var rootDir: File? = null

    private val memoryLock = Any()
    private val memory = object : LinkedHashMap<Pair<String, String>, CachedDetailEntry>(
        MEMORY_LIMIT + 1,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<Pair<String, String>, CachedDetailEntry>?,
        ): Boolean = size > MEMORY_LIMIT
    }

    /** Serializes writes per target file path so rapid updates remain ordered. */
    private val fileLocks = ConcurrentHashMap<String, Any>()

    data class CachedDetailEntry(
        val page: DetailPage,
        val firstPageFingerprint: String,
        val isComplete: Boolean,
        val owned: Boolean?,
        val cachedAtMs: Long,
        val dirty: Boolean = false,
    )

    fun init(context: Context) {
        if (rootDir != null) return
        rootDir = File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }
    }

    internal fun initForTesting(dir: File) {
        flushForTesting()
        synchronized(memoryLock) {
            memory.clear()
        }
        rootDir = dir.apply { mkdirs() }
    }

    fun trimMemory() {
        synchronized(memoryLock) {
            memory.clear()
        }
    }

    internal fun flushForTesting() {
        try { writeExecutor.submit { }.get() } catch (_: Throwable) {}
    }

    /** Returns true when this browse id belongs to a remote cacheable page. */
    fun isCacheableBrowseId(browseId: String): Boolean =
        browseId.isNotBlank() && !browseId.startsWith("local:")

    /** Computes a deterministic signature of Page 1 to detect whether a playlist/album changed. */
    fun firstPageFingerprint(
        page: DetailPage,
        pageOneSongs: List<Song> = (page.songs as? UiState.Success)?.data.orEmpty(),
    ): String {
        val sb = StringBuilder(512)
        sb.append(page.type.name).append('|')
            .append(page.title).append('|')
            .append(page.subtitle).append('|')
            .append(page.library?.saved).append('|')
            .append(page.continuation != null).append('|')
            .append(pageOneSongs.size).append('|')
        pageOneSongs.forEach { song ->
            sb.append(song.videoId)
            if (song.setVideoId != null) sb.append(':').append(song.setVideoId)
            sb.append(';')
        }
        if (page.type == BrowseType.ARTIST) {
            sb.append('|').append(page.sections.size)
            page.sections.forEach { shelf ->
                sb.append('|').append(shelf.title).append(':').append(shelf.items.size)
            }
        }
        return sha256Hex(sb.toString())
    }

    /**
     * Appends [incoming] continuation tracks onto [existing] without duplicating
     * entries that carry the same playlist `setVideoId` (or same `videoId` on
     * albums/tracklists without `setVideoId`).
     */
    fun mergeContinuationSongs(existing: List<Song>, incoming: List<Song>): List<Song> {
        if (incoming.isEmpty()) return existing
        if (existing.isEmpty()) return incoming
        val seen = existing.mapTo(HashSet(existing.size + incoming.size)) { it.dedupKey() }
        val extra = incoming.filter { seen.add(it.dedupKey()) }
        return if (extra.isEmpty()) existing else existing + extra
    }

    private fun Song.dedupKey(): String = setVideoId?.let { "set:$it" } ?: "vid:$videoId"

    fun isFresh(entry: CachedDetailEntry, nowMs: Long = System.currentTimeMillis()): Boolean =
        !entry.dirty &&
            entry.isComplete &&
            entry.page.songs is UiState.Success &&
            (nowMs - entry.cachedAtMs) in 0L..FRESH_WINDOW_MS

    fun get(scopeKey: String, browseId: String): CachedDetailEntry? {
        if (!isCacheableBrowseId(browseId)) return null
        val key = scopeKey to browseId
        synchronized(memoryLock) {
            memory[key]?.let { return it }
        }
        val file = cacheFile(scopeKey, browseId) ?: return null
        if (!file.exists()) return null
        val parsed = runCatching {
            val raw = file.readText(Charsets.UTF_8)
            val dto = json.decodeFromString<CachedDetailDto>(raw)
            val entry = dto.toEntry()
            if (entry.page.type == BrowseType.ARTIST && dto.schemaVersion < ARTIST_SCHEMA_VERSION) {
                try { file.delete() } catch (_: Throwable) {}
                return@runCatching null
            }
            entry
        }.onFailure {
            Log.w(TAG, "failed reading detail cache for $browseId: ${it.message}")
            try { file.delete() } catch (_: Throwable) {}
        }.getOrNull() ?: return null
        synchronized(memoryLock) {
            memory[key] = parsed
        }
        return parsed
    }

    fun put(
        scopeKey: String,
        page: DetailPage,
        firstPageFingerprint: String,
        isComplete: Boolean,
        owned: Boolean?,
        dirty: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (!isCacheableBrowseId(page.browseId)) return
        if (page.songs !is UiState.Success) return
        val entry = CachedDetailEntry(
            page = page,
            firstPageFingerprint = firstPageFingerprint,
            isComplete = isComplete,
            owned = owned,
            cachedAtMs = nowMs,
            dirty = dirty,
        )
        synchronized(memoryLock) {
            memory[scopeKey to page.browseId] = entry
        }
        persistAsync(scopeKey, page.browseId, entry)
    }

    /** Updates cached songs in place after a user edit inside PrismTube Music. */
    fun updateSongs(
        scopeKey: String,
        browseId: String,
        songs: List<Song>,
        isComplete: Boolean? = null,
        dirty: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val current = get(scopeKey, browseId) ?: return
        val updatedPage = current.page.copy(
            songs = UiState.Success(songs),
            continuation = if (isComplete == true) null else current.page.continuation,
        )
        // Recomputing fingerprint when small keeps Page-1 checks accurate; if large
        // (>100), marking dirty or refreshing keeps Page-1 alignment honest on next open.
        val nextFp = if (current.isComplete && songs.size <= 100 && !dirty) {
            firstPageFingerprint(updatedPage, songs)
        } else {
            current.firstPageFingerprint
        }
        put(
            scopeKey = scopeKey,
            page = updatedPage,
            firstPageFingerprint = nextFp,
            isComplete = isComplete ?: current.isComplete,
            owned = current.owned,
            dirty = dirty,
            nowMs = nowMs,
        )
    }

    fun updateMetadata(
        scopeKey: String,
        browseId: String,
        transform: (CachedDetailEntry) -> CachedDetailEntry,
    ) {
        val current = get(scopeKey, browseId) ?: return
        val updated = transform(current)
        synchronized(memoryLock) {
            memory[scopeKey to browseId] = updated
        }
        persistAsync(scopeKey, browseId, updated)
    }

    fun remove(scopeKey: String, browseId: String) {
        synchronized(memoryLock) {
            memory.remove(scopeKey to browseId)
        }
        val file = cacheFile(scopeKey, browseId) ?: return
        writeExecutor.execute {
            try { file.delete() } catch (_: Throwable) {}
        }
    }

    fun clearScope(scopeKey: String) {
        synchronized(memoryLock) {
            val iter = memory.keys.iterator()
            while (iter.hasNext()) {
                if (iter.next().first == scopeKey) iter.remove()
            }
        }
        val dir = scopeDir(scopeKey) ?: return
        writeExecutor.execute {
            try { dir.deleteRecursively() } catch (_: Throwable) {}
        }
    }

    fun clearAccount(accountId: String) {
        val matched = synchronized(memoryLock) {
            val allScopes = memory.keys.mapTo(HashSet()) { it.first }
            val victimScopes = listenerCacheKeysOf(allScopes, accountId).toSet()
            val iter = memory.keys.iterator()
            while (iter.hasNext()) {
                if (iter.next().first in victimScopes) iter.remove()
            }
            victimScopes
        }
        val root = rootDir ?: return
        writeExecutor.execute {
            matched.forEach { scope ->
                try { scopeDir(scope)?.deleteRecursively() } catch (_: Throwable) {}
            }
            val encodedPrefix = encodePart("$accountId:")
            try {
                root.listFiles().orEmpty().forEach { dir ->
                    if (dir.isDirectory && dir.name.startsWith(encodedPrefix)) {
                        dir.deleteRecursively()
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    private fun persistAsync(scopeKey: String, browseId: String, entry: CachedDetailEntry) {
        val file = cacheFile(scopeKey, browseId) ?: return
        writeExecutor.execute {
            val lock = fileLocks.computeIfAbsent(file.absolutePath) { Any() }
            synchronized(lock) {
                runCatching {
                    file.parentFile?.mkdirs()
                    val encoded = json.encodeToString(CachedDetailDto.from(entry))
                    val tmp = File(file.parentFile, "${file.name}.tmp")
                    tmp.writeText(encoded, Charsets.UTF_8)
                    if (!tmp.renameTo(file)) {
                        file.writeText(encoded, Charsets.UTF_8)
                        tmp.delete()
                    }
                }.onFailure {
                    Log.w(TAG, "failed writing detail cache for $browseId: ${it.message}")
                }
            }
        }
    }

    private fun scopeDir(scopeKey: String): File? {
        val root = rootDir ?: return null
        return File(root, encodePart(scopeKey))
    }

    private fun cacheFile(scopeKey: String, browseId: String): File? {
        val dir = scopeDir(scopeKey) ?: return null
        return File(dir, "${sha256Hex(browseId)}.json")
    }

    internal fun encodePart(raw: String): String =
        URLEncoder.encode(raw, "UTF-8")

    private fun sha256Hex(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xff
            if (v < 16) sb.append('0')
            sb.append(v.toString(16))
        }
        return sb.toString()
    }

    @Serializable
    private data class CachedDetailDto(
        val browseId: String,
        val title: String,
        val subtitle: String,
        val thumbnailUrl: String? = null,
        val type: String = BrowseType.OTHER.name,
        val continuation: String? = null,
        val songs: List<CachedSongDto> = emptyList(),
        val suggestedSongs: List<CachedSongDto> = emptyList(),
        val sections: List<CachedShelfDto> = emptyList(),
        val libraryPlaylistId: String? = null,
        val librarySaved: Boolean? = null,
        val description: String? = null,
        val subscriberCountText: String? = null,
        val monthlyListenerCount: String? = null,
        val subscriptionChannelId: String? = null,
        val subscriptionSubscribed: Boolean? = null,
        val firstPageFingerprint: String = "",
        val isComplete: Boolean = false,
        val owned: Boolean? = null,
        val cachedAtMs: Long = 0L,
        val dirty: Boolean = false,
        val schemaVersion: Int = 0,
    ) {
        fun toEntry(): CachedDetailEntry {
            val resolvedType = runCatching { BrowseType.valueOf(type) }.getOrDefault(BrowseType.OTHER)
            val lib = if (libraryPlaylistId != null && librarySaved != null) {
                LibraryState(libraryPlaylistId, librarySaved)
            } else {
                null
            }
            val sub = if (subscriptionChannelId != null && subscriptionSubscribed != null) {
                SubscriptionState(subscriptionChannelId, subscriptionSubscribed)
            } else {
                null
            }
            val page = DetailPage(
                browseId = browseId,
                title = title,
                subtitle = subtitle,
                thumbnailUrl = thumbnailUrl,
                songs = UiState.Success(songs.map { it.toSong() }),
                type = resolvedType,
                continuation = continuation,
                sections = sections.map { it.toShelf() },
                suggestedSongs = suggestedSongs.map { it.toSong() },
                library = lib,
                description = description,
                subscriberCountText = subscriberCountText,
                monthlyListenerCount = monthlyListenerCount,
                subscription = sub,
            )
            return CachedDetailEntry(
                page = page,
                firstPageFingerprint = firstPageFingerprint,
                isComplete = isComplete,
                owned = owned,
                cachedAtMs = cachedAtMs,
                dirty = dirty,
            )
        }

        companion object {
            fun from(entry: CachedDetailEntry): CachedDetailDto {
                val p = entry.page
                val songList = (p.songs as? UiState.Success)?.data.orEmpty()
                return CachedDetailDto(
                    browseId = p.browseId,
                    title = p.title,
                    subtitle = p.subtitle,
                    thumbnailUrl = p.thumbnailUrl,
                    type = p.type.name,
                    continuation = p.continuation,
                    songs = songList.map { CachedSongDto.from(it) },
                    suggestedSongs = p.suggestedSongs.map { CachedSongDto.from(it) },
                    sections = p.sections.map { CachedShelfDto.from(it) },
                    libraryPlaylistId = p.library?.playlistId,
                    librarySaved = p.library?.saved,
                    description = p.description,
                    subscriberCountText = p.subscriberCountText,
                    monthlyListenerCount = p.monthlyListenerCount,
                    subscriptionChannelId = p.subscription?.channelId,
                    subscriptionSubscribed = p.subscription?.subscribed,
                    firstPageFingerprint = entry.firstPageFingerprint,
                    isComplete = entry.isComplete,
                    owned = entry.owned,
                    cachedAtMs = entry.cachedAtMs,
                    dirty = entry.dirty,
                    schemaVersion = if (p.type == BrowseType.ARTIST) ARTIST_SCHEMA_VERSION else 0,
                )
            }
        }
    }

    @Serializable
    internal data class CachedArtistRefDto(
        val name: String,
        val browseId: String? = null,
    )

    @Serializable
    internal data class CachedSongDto(
        val videoId: String,
        val title: String,
        val artist: String,
        val thumbnailUrl: String? = null,
        val durationText: String? = null,
        val artistId: String? = null,
        val artists: List<CachedArtistRefDto> = emptyList(),
        val albumId: String? = null,
        val albumName: String? = null,
        val isVideo: Boolean = false,
        val isVideoOrigin: Boolean = isVideo,
        val setVideoId: String? = null,
        val isExplicit: Boolean? = null,
        val sourceQuality: String? = null,
        val sourceHiRes: Boolean = false,
        val trackNumber: Int? = null,
        val localDateAddedSeconds: Long? = null,
    ) {
        fun toSong(): Song = Song(
            videoId = videoId,
            title = title,
            artist = artist,
            thumbnailUrl = thumbnailUrl,
            durationText = durationText,
            artistId = artistId,
            artists = artists.map { ArtistRef(it.name, it.browseId) },
            albumId = albumId,
            albumName = albumName,
            isVideo = isVideo,
            isVideoOrigin = isVideoOrigin,
            setVideoId = setVideoId,
            trackNumber = trackNumber,
            localDateAddedSeconds = localDateAddedSeconds,
            sourceQuality = sourceQuality,
            sourceHiRes = sourceHiRes,
            isExplicit = isExplicit,
        )

        companion object {
            fun from(s: Song): CachedSongDto = CachedSongDto(
                videoId = s.videoId,
                title = s.title,
                artist = s.artist,
                thumbnailUrl = s.thumbnailUrl,
                durationText = s.durationText,
                artistId = s.artistId,
                artists = s.artists.map { CachedArtistRefDto(it.name, it.browseId) },
                albumId = s.albumId,
                albumName = s.albumName,
                isVideo = s.isVideo,
                isVideoOrigin = s.isVideoOrigin,
                setVideoId = s.setVideoId,
                isExplicit = s.isExplicit,
                sourceQuality = s.sourceQuality,
                sourceHiRes = s.sourceHiRes,
                trackNumber = s.trackNumber,
                localDateAddedSeconds = s.localDateAddedSeconds,
            )
        }
    }

    @Serializable
    internal data class CachedShelfItemDto(
        val title: String,
        val subtitle: String,
        val thumbnailUrl: String? = null,
        val videoId: String? = null,
        val browseId: String? = null,
        val isVideo: Boolean = false,
    )

    @Serializable
    internal data class CachedShelfDto(
        val title: String,
        val items: List<CachedShelfItemDto> = emptyList(),
        val subtitle: String = "",
        val moreBrowseId: String? = null,
        val moreParams: String? = null,
        val layout: String = ShelfLayout.CARDS.name,
    ) {
        fun toShelf(): HomeShelf = HomeShelf(
            title = title,
            items = items.map {
                ShelfItem(
                    title = it.title,
                    subtitle = it.subtitle,
                    thumbnailUrl = it.thumbnailUrl,
                    videoId = it.videoId,
                    browseId = it.browseId,
                    isVideo = it.isVideo,
                )
            },
            subtitle = subtitle,
            moreBrowseId = moreBrowseId,
            moreParams = moreParams,
            layout = runCatching { ShelfLayout.valueOf(layout) }.getOrDefault(ShelfLayout.CARDS),
        )

        companion object {
            fun from(s: HomeShelf): CachedShelfDto = CachedShelfDto(
                title = s.title,
                items = s.items.map {
                    CachedShelfItemDto(
                        title = it.title,
                        subtitle = it.subtitle,
                        thumbnailUrl = it.thumbnailUrl,
                        videoId = it.videoId,
                        browseId = it.browseId,
                        isVideo = it.isVideo,
                    )
                },
                subtitle = s.subtitle,
                moreBrowseId = s.moreBrowseId,
                moreParams = s.moreParams,
                layout = s.layout.name,
            )
        }
    }
}
