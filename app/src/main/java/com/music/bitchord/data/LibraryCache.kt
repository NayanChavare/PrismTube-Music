package com.music.bitchord.data

import android.content.Context
import android.util.Log
import com.music.bitchord.data.model.LibraryPage
import com.music.bitchord.ui.listenerCacheKeysOf
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Persistent + in-memory cache of the signed-in listener's [LibraryPage].
 *
 * Scoped per listener identity (`accountId:profileId`) so opening the Library tab
 * renders saved playlists, albums, artists, and liked tracks instantaneously on
 * cold start while fresh library data syncs in the background.
 */
object LibraryCache {

    private const val TAG = "BitChord"
    private const val DIR_NAME = "library_cache"

    /** Background refreshes older than 5 minutes run silently without blanking the UI. */
    const val FRESH_WINDOW_MS = 300_000L

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    private val writeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "library-cache-io").apply { isDaemon = true }
    }

    @Volatile
    private var rootDir: File? = null

    private val memory = ConcurrentHashMap<String, CachedLibraryEntry>()
    private val fileLocks = ConcurrentHashMap<String, Any>()
    private val opSeq = AtomicLong(0L)
    @Volatile
    private var allClearedAt = 0L
    private val accountClearedAt = ConcurrentHashMap<String, Long>()
    private val pendingClearAll = AtomicInteger(0)
    private val pendingClearAccount = ConcurrentHashMap<String, AtomicInteger>()

    data class CachedLibraryEntry(
        val page: LibraryPage,
        val cachedAtMs: Long,
        val dirty: Boolean = false,
        /** Full set of synced liked video IDs (including pages past page 1). */
        val likedIds: Set<String> = emptySet(),
    )

    fun init(context: Context) {
        if (rootDir != null) return
        rootDir = File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }
    }

    /** Clears the in-memory copy; entries remain persisted on disk. */
    fun trimMemory() {
        memory.clear()
    }

    internal fun initForTesting(dir: File) {
        flushForTesting()
        memory.clear()
        allClearedAt = 0L
        accountClearedAt.clear()
        pendingClearAll.set(0)
        pendingClearAccount.clear()
        rootDir = dir.apply { mkdirs() }
    }

    internal fun flushForTesting() {
        try { writeExecutor.submit { }.get() } catch (_: Throwable) {}
    }

    fun isFresh(entry: CachedLibraryEntry, nowMs: Long = System.currentTimeMillis()): Boolean =
        !entry.dirty &&
            !entry.page.isEmpty &&
            (nowMs - entry.cachedAtMs) in 0L..FRESH_WINDOW_MS

    private fun accountOf(scopeKey: String): String = scopeKey.substringBefore(':', "")

    fun get(scopeKey: String): CachedLibraryEntry? {
        if (scopeKey.isBlank()) return null
        memory[scopeKey]?.let { return it }
        if (pendingClearAll.get() > 0 || (pendingClearAccount[accountOf(scopeKey)]?.get() ?: 0) > 0) {
            return null
        }
        val file = cacheFile(scopeKey) ?: return null
        if (!file.exists()) return null
        val parsed = runCatching {
            val raw = file.readText(Charsets.UTF_8)
            json.decodeFromString<CachedLibraryDto>(raw).toEntry()
        }.onFailure {
            Log.w(TAG, "failed reading library cache: ${it.message}")
            try { file.delete() } catch (_: Throwable) {}
        }.getOrNull() ?: return null
        if (memory.size >= 16 && !memory.containsKey(scopeKey)) {
            val oldest = memory.entries.minByOrNull { it.value.cachedAtMs }?.key
            if (oldest != null) memory.remove(oldest)
        }
        memory[scopeKey] = parsed
        return parsed
    }

    fun put(
        scopeKey: String,
        page: LibraryPage,
        dirty: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        likedIds: Set<String>? = null,
    ) {
        if (scopeKey.isBlank() || page.isEmpty) return
        val storedPage = if (page.likedContinuation != null) page.copy(likedContinuation = null) else page
        val existingIds = memory[scopeKey]?.likedIds.orEmpty()
        val resolvedLikedIds = buildSet {
            addAll(likedIds ?: existingIds)
            storedPage.likedSongs.forEach { add(it.videoId) }
        }
        val entry = CachedLibraryEntry(
            page = storedPage,
            cachedAtMs = nowMs,
            dirty = dirty,
            likedIds = resolvedLikedIds,
        )
        val seq = opSeq.incrementAndGet()
        if (memory.size >= 16 && !memory.containsKey(scopeKey)) {
            val oldest = memory.entries.minByOrNull { it.value.cachedAtMs }?.key
            if (oldest != null) memory.remove(oldest)
        }
        memory[scopeKey] = entry
        persistAsync(scopeKey, entry, seq)
    }

    /** Merges newly synced or newly liked video IDs into the cached entry and persists. */
    fun addLikedIds(scopeKey: String, ids: Set<String>) {
        if (scopeKey.isBlank() || ids.isEmpty()) return
        val current = get(scopeKey) ?: return
        val merged = current.likedIds + ids
        if (merged.size == current.likedIds.size) return
        val updated = current.copy(likedIds = merged)
        val seq = opSeq.incrementAndGet()
        memory[scopeKey] = updated
        persistAsync(scopeKey, updated, seq)
    }

    /** Removes an unliked video ID from the cached liked set so cold starts don't restore it. */
    fun removeLikedId(scopeKey: String, videoId: String) {
        if (scopeKey.isBlank() || videoId.isBlank()) return
        val current = get(scopeKey) ?: return
        val nextIds = current.likedIds - videoId
        val nextSongs = current.page.likedSongs.filterNot { it.videoId == videoId }
        if (nextIds.size == current.likedIds.size && nextSongs.size == current.page.likedSongs.size) return
        val updated = current.copy(
            page = current.page.copy(likedSongs = nextSongs),
            likedIds = nextIds,
        )
        val seq = opSeq.incrementAndGet()
        memory[scopeKey] = updated
        persistAsync(scopeKey, updated, seq)
    }

    fun markDirty(scopeKey: String) {
        val current = get(scopeKey) ?: return
        val updated = current.copy(dirty = true)
        val seq = opSeq.incrementAndGet()
        memory[scopeKey] = updated
        persistAsync(scopeKey, updated, seq)
    }

    fun clearAccount(accountId: String) {
        val clearSeq = opSeq.incrementAndGet()
        accountClearedAt.merge(accountId, clearSeq, ::maxOf)
        val victimScopes = listenerCacheKeysOf(memory.keys.toSet(), accountId).toSet()
        victimScopes.forEach { memory.remove(it) }
        val root = rootDir ?: return
        val encodedPrefix = DetailCache.encodePart("$accountId:")
        val pending = pendingClearAccount.computeIfAbsent(accountId) { AtomicInteger(0) }
        pending.incrementAndGet()
        writeExecutor.execute {
            try {
                victimScopes.forEach { scope -> try { cacheFile(scope)?.delete() } catch (_: Throwable) {} }
                try {
                    root.listFiles().orEmpty().forEach { file ->
                        if (file.name.startsWith(encodedPrefix)) file.delete()
                    }
                } catch (_: Throwable) {}
            } finally {
                pending.decrementAndGet()
            }
        }
    }

    fun clearAll() {
        allClearedAt = opSeq.incrementAndGet()
        memory.clear()
        val root = rootDir ?: return
        pendingClearAll.incrementAndGet()
        writeExecutor.execute {
            try {
                try {
                    root.listFiles().orEmpty().forEach { it.delete() }
                } catch (_: Throwable) {}
            } finally {
                pendingClearAll.decrementAndGet()
            }
        }
    }

    private fun persistAsync(scopeKey: String, entry: CachedLibraryEntry, writeSeq: Long) {
        val file = cacheFile(scopeKey) ?: return
        val account = accountOf(scopeKey)
        writeExecutor.execute {
            val invalidatedAt = maxOf(allClearedAt, accountClearedAt[account] ?: 0L)
            if (writeSeq <= invalidatedAt) return@execute
            val lock = fileLocks.computeIfAbsent(file.absolutePath) { Any() }
            synchronized(lock) {
                runCatching {
                    file.parentFile?.mkdirs()
                    val encoded = json.encodeToString(CachedLibraryDto.from(entry))
                    val tmp = File(file.parentFile, "${file.name}.tmp")
                    tmp.writeText(encoded, Charsets.UTF_8)
                    if (!tmp.renameTo(file)) {
                        file.writeText(encoded, Charsets.UTF_8)
                        tmp.delete()
                    }
                }.onFailure {
                    Log.w(TAG, "failed writing library cache: ${it.message}")
                }
            }
        }
    }

    private fun cacheFile(scopeKey: String): File? {
        val root = rootDir ?: return null
        return File(root, "${DetailCache.encodePart(scopeKey)}.json")
    }

    @Serializable
    private data class CachedLibraryDto(
        val likedSongs: List<DetailCache.CachedSongDto> = emptyList(),
        val librarySongs: List<DetailCache.CachedSongDto> = emptyList(),
        val shelves: List<DetailCache.CachedShelfDto> = emptyList(),
        val likedIds: List<String> = emptyList(),
        val cachedAtMs: Long = 0L,
        val dirty: Boolean = false,
    ) {
        fun toEntry(): CachedLibraryEntry = CachedLibraryEntry(
            page = LibraryPage(
                likedSongs = likedSongs.map { it.toSong() },
                librarySongs = librarySongs.map { it.toSong() },
                shelves = shelves.map { it.toShelf() },
                likedContinuation = null,
            ),
            cachedAtMs = cachedAtMs,
            dirty = dirty,
            likedIds = likedIds.toSet(),
        )

        companion object {
            fun from(entry: CachedLibraryEntry): CachedLibraryDto = CachedLibraryDto(
                likedSongs = entry.page.likedSongs.map { DetailCache.CachedSongDto.from(it) },
                librarySongs = entry.page.librarySongs.map { DetailCache.CachedSongDto.from(it) },
                shelves = entry.page.shelves.map { DetailCache.CachedShelfDto.from(it) },
                likedIds = entry.likedIds.toList(),
                cachedAtMs = entry.cachedAtMs,
                dirty = entry.dirty,
            )
        }
    }
}
