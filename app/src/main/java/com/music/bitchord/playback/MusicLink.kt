package com.music.bitchord.playback

import android.app.SearchManager
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.YtMusicRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.net.URLDecoder

/** Destinations within PrismTube Music addressed by top-level YTM URLs. */
enum class MusicTab {
    HOME,
    EXPLORE,
    LIBRARY,
    HISTORY,
    MOODS,
}

/** What an intent from outside the app turned out to be asking for. */
sealed interface LinkRequest {
    /** A song, by video id — `watch?v=` or a YTM episode URL. */
    data class Track(val videoId: String) : LinkRequest

    /** An album, playlist, podcast or artist page, by browse id. */
    data class Page(val browseId: String) : LinkRequest

    /** Structured fields supplied by Assistant / Android Auto voice intents. */
    data class VoiceSearchExtras(
        val focus: String? = null,
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val playlist: String? = null,
        val genre: String? = null,
    ) {
        val isEmpty: Boolean
            get() = focus.isNullOrBlank() && title.isNullOrBlank() && artist.isNullOrBlank() &&
                album.isNullOrBlank() && playlist.isNullOrBlank() && genre.isNullOrBlank()

        val hasSearchField: Boolean
            get() = !title.isNullOrBlank() || !artist.isNullOrBlank() ||
                !album.isNullOrBlank() || !playlist.isNullOrBlank() || !genre.isNullOrBlank()

        val isCollectionFocus: Boolean
            get() = focus == MusicLink.PLAYLIST_ENTRY_CONTENT_TYPE ||
                !playlist.isNullOrBlank() ||
                focus == MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE ||
                !album.isNullOrBlank()
    }

    /** Result of [MusicLink.resolveVoiceSearch], distinguishing playlists/albums from song matches. */
    data class ResolvedVoiceSearch(
        val songs: List<Song>,
        val collectionTitle: String? = null,
    )

    /** Words rather than an id: "play Blinding Lights", or a shared search URL. */
    data class Search(
        val query: String,
        val play: Boolean,
        val voice: VoiceSearchExtras? = null,
    ) : LinkRequest

    /** Top-level YTM tab or section destination (Home, Explore, Library, History, Moods). */
    data class Tab(val tab: MusicTab) : LinkRequest

    /** "Play music", with nothing said about what. */
    data object Resume : LinkRequest

    /**
     * An audio file another app asked to have played — "Open with" from a file
     * manager, a tapped attachment — by the `content://` or `file://` uri it
     * handed over. See [com.music.bitchord.data.LocalMediaRepository.songFromUri].
     */
    data class LocalFile(val uri: Uri) : LinkRequest
}

/**
 * Links and voice requests handed to PrismTube Music from elsewhere on the device.
 */
object MusicLink {

    private const val EXTRA_CONSUMED = "bitchord.linkConsumed"
    // Matches MediaStore.EXTRA_MEDIA_PLAYLIST / Playlists.ENTRY_CONTENT_TYPE without triggering
    // Android 17 deprecation warnings for the legacy MediaStore playlist table API.
    internal const val EXTRA_MEDIA_PLAYLIST = "android.intent.extra.playlist"
    internal const val PLAYLIST_ENTRY_CONTENT_TYPE = "vnd.android.cursor.item/playlist"
    internal const val VOICE_SEARCH_TIMEOUT_MS = 8_000L
    private const val MAX_VOICE_QUERY_CHARS = 200

    private const val YTM_HOST = "music.youtube.com"
    private val YTM_CUSTOM_SCHEMES = setOf("vnd.youtube.music", "vnd.youtube.music.launch")
    private val KNOWN_ACTION_SEGMENTS = setOf(
        "watch",
        "playlist",
        "browse",
        "channel",
        "podcast",
        "episode",
        "search",
        "explore",
        "library",
        "history",
        "moods_and_genres",
        "charts",
        "new_releases",
    )

    private val _pending = MutableStateFlow<LinkRequest?>(null)

    /** The outstanding request, or null. Cleared by [handled]. */
    val pending: StateFlow<LinkRequest?> = _pending.asStateFlow()

    /** Reads an incoming intent, and reports whether it carried a request. */
    fun consume(intent: Intent?): Boolean {
        if (intent == null || intent.getBooleanExtra(EXTRA_CONSUMED, false)) return false
        val request = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.let { uri ->
                if (uri.scheme == "content" || uri.scheme == "file") LinkRequest.LocalFile(uri) else parse(uri)
            }
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
                ?.let(::firstUrl)
                ?.let(::parseUrlString)
            MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH -> {
                val rawQuery = intent.getStringExtra(SearchManager.QUERY).orEmpty().trim()
                val focus = intent.getStringExtra(MediaStore.EXTRA_MEDIA_FOCUS)?.trim()?.takeIf { it.isNotEmpty() }
                val title = intent.getStringExtra(MediaStore.EXTRA_MEDIA_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
                val artist = intent.getStringExtra(MediaStore.EXTRA_MEDIA_ARTIST)?.trim()?.takeIf { it.isNotEmpty() }
                val album = intent.getStringExtra(MediaStore.EXTRA_MEDIA_ALBUM)?.trim()?.takeIf { it.isNotEmpty() }
                val playlist = intent.getStringExtra(EXTRA_MEDIA_PLAYLIST)?.trim()?.takeIf { it.isNotEmpty() }
                val genre = intent.getStringExtra(MediaStore.EXTRA_MEDIA_GENRE)?.trim()?.takeIf { it.isNotEmpty() }
                val voice = LinkRequest.VoiceSearchExtras(
                    focus = focus,
                    title = title,
                    artist = artist,
                    album = album,
                    playlist = playlist,
                    genre = genre,
                ).takeUnless { it.isEmpty }
                val query = rawQuery.ifEmpty {
                    when {
                        title != null && artist != null -> "$title $artist"
                        title != null -> title
                        album != null && artist != null -> "$album $artist"
                        playlist != null -> playlist
                        artist != null -> artist
                        genre != null -> genre
                        else -> ""
                    }
                }
                if (query.isEmpty() && voice?.hasSearchField != true) {
                    LinkRequest.Resume
                } else {
                    LinkRequest.Search(query, play = true, voice = voice)
                }
            }
            else -> null
        } ?: return false
        intent.putExtra(EXTRA_CONSUMED, true)
        _pending.value = request
        return true
    }

    /** Marks the outstanding request as handled so config changes never replay it. */
    fun handled() {
        _pending.value = null
    }

    /** Parses an Android [Uri] if it matches an official YouTube Music link shape. */
    fun parse(uri: Uri): LinkRequest? = parseUrlString(uri.toString())

    internal fun voiceExtrasFromBundle(extras: android.os.Bundle?): LinkRequest.VoiceSearchExtras? {
        extras ?: return null
        return LinkRequest.VoiceSearchExtras(
            focus = extras.getString(MediaStore.EXTRA_MEDIA_FOCUS)?.trim()?.takeIf { it.isNotEmpty() },
            title = extras.getString(MediaStore.EXTRA_MEDIA_TITLE)?.trim()?.takeIf { it.isNotEmpty() },
            artist = extras.getString(MediaStore.EXTRA_MEDIA_ARTIST)?.trim()?.takeIf { it.isNotEmpty() },
            album = extras.getString(MediaStore.EXTRA_MEDIA_ALBUM)?.trim()?.takeIf { it.isNotEmpty() },
            playlist = extras.getString(EXTRA_MEDIA_PLAYLIST)?.trim()?.takeIf { it.isNotEmpty() },
            genre = extras.getString(MediaStore.EXTRA_MEDIA_GENRE)?.trim()?.takeIf { it.isNotEmpty() },
        ).takeUnless { it.isEmpty }
    }

    /**
     * Resolves a voice search request shared by both the Activity intent path
     * ([consume]) and Media3's [PlaybackService] callback.
     */
    internal suspend fun resolveVoiceSearch(
        query: String?,
        voice: LinkRequest.VoiceSearchExtras?,
        cachedSongs: (String) -> List<Song>? = { null },
    ): LinkRequest.ResolvedVoiceSearch {
        val focus = voice?.focus
        val title = voice?.title.orEmpty()
        val artist = voice?.artist.orEmpty()
        val album = voice?.album.orEmpty()
        val playlist = voice?.playlist.orEmpty()
        val genre = voice?.genre.orEmpty()
        val trimmed = query?.trim().orEmpty()

        // Prefer matching a user playlist when Assistant specifies playlist focus.
        if (focus == PLAYLIST_ENTRY_CONTENT_TYPE || playlist.isNotEmpty()) {
            val target = playlist.ifEmpty { trimmed }
            if (target.isNotEmpty()) {
                val matched = runCatching {
                    withTimeoutOrNull(VOICE_SEARCH_TIMEOUT_MS) {
                        val playlists = YtMusicRepository.userPlaylists().getOrNull().orEmpty()
                        val hit = playlists.firstOrNull { it.title.equals(target, ignoreCase = true) }
                            ?: playlists.firstOrNull { it.title.contains(target, ignoreCase = true) }
                        hit?.let {
                            val songs = YtMusicRepository.browseSongs("VL${it.playlistId}").getOrNull()?.songs
                                ?: YtMusicRepository.browseSongs(it.playlistId).getOrNull()?.songs
                            if (!songs.isNullOrEmpty()) LinkRequest.ResolvedVoiceSearch(songs, it.title) else null
                        }
                    }
                }.getOrNull()
                if (matched != null) return matched
            }
        }

        // Prefer album tracklist when Assistant specifies album focus.
        if (focus == MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE || album.isNotEmpty()) {
            val albumQuery = listOf(album.ifEmpty { trimmed }, artist).filter { it.isNotEmpty() }.joinToString(" ")
            if (albumQuery.isNotEmpty()) {
                val matched = runCatching {
                    withTimeoutOrNull(VOICE_SEARCH_TIMEOUT_MS) {
                        val hit = YtMusicRepository.search(albumQuery, SearchFilter.ALBUMS).getOrNull()
                            ?.filterIsInstance<SearchResult.Browse>()
                            ?.firstOrNull()?.item
                        hit?.let {
                            val songs = YtMusicRepository.browseSongs(it.browseId).getOrNull()?.songs
                            if (!songs.isNullOrEmpty()) LinkRequest.ResolvedVoiceSearch(songs, it.title) else null
                        }
                    }
                }.getOrNull()
                if (matched != null) return matched
            }
        }

        val effectiveQuery = when {
            title.isNotEmpty() && artist.isNotEmpty() -> "$title $artist"
            title.isNotEmpty() -> title
            album.isNotEmpty() && artist.isNotEmpty() -> "$album $artist"
            playlist.isNotEmpty() -> playlist
            artist.isNotEmpty() -> artist
            genre.isNotEmpty() -> genre
            else -> trimmed
        }.take(MAX_VOICE_QUERY_CHARS)
        if (effectiveQuery.isEmpty()) return LinkRequest.ResolvedVoiceSearch(emptyList())

        val cached = cachedSongs(effectiveQuery)
        if (!cached.isNullOrEmpty()) return LinkRequest.ResolvedVoiceSearch(cached)

        val songs = try {
            withTimeoutOrNull(VOICE_SEARCH_TIMEOUT_MS) {
                YtMusicRepository.search(effectiveQuery, SearchFilter.SONGS).getOrNull()
                    ?.mapNotNull {
                        when (it) {
                            is SearchResult.Track -> it.song
                            is SearchResult.TopTrack -> it.song
                            else -> null
                        }
                    }
                    ?.distinctBy { it.videoId }
            } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        return LinkRequest.ResolvedVoiceSearch(songs)
    }

    /**
     * Parses only official YouTube Music URLs (`music.youtube.com`, `vnd.youtube.music`,
     * `vnd.youtube.music.launch`) and rejects non-Music YouTube links (`youtube.com`,
     * `youtu.be`, `shorts`, `embed`).
     */
    internal fun parseUrlString(rawUrl: String): LinkRequest? {
        val trimmed = rawUrl.trim()
        if (trimmed.equals("vnd.youtube.music://", ignoreCase = true) ||
            trimmed.equals("vnd.youtube.music.launch://", ignoreCase = true) ||
            trimmed.equals("vnd.youtube.music.launch:", ignoreCase = true)
        ) {
            return LinkRequest.Tab(MusicTab.HOME)
        }
        val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = parsed.scheme?.lowercase() ?: return null
        val host = parsed.host?.lowercase()?.takeIf { it.isNotBlank() }

        val rawSegments = parsed.rawPath
            .orEmpty()
            .split('/')
            .filter { it.isNotEmpty() }
            .map { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }

        val segments = when {
            scheme == "http" || scheme == "https" -> {
                if (host != YTM_HOST) return null
                rawSegments
            }
            scheme in YTM_CUSTOM_SCHEMES -> {
                when {
                    host == null || host == YTM_HOST -> rawSegments
                    host in KNOWN_ACTION_SEGMENTS -> listOf(host) + rawSegments
                    else -> rawSegments
                }
            }
            else -> return null
        }

        val queryParams = parseQuery(parsed.rawQuery)
        val listId = queryParams["list"].orEmpty().trim()
        val videoId = queryParams["v"].orEmpty().trim()

        return when (segments.firstOrNull()?.lowercase()) {
            "watch" -> track(videoId) ?: playlist(listId)
            "playlist" -> playlist(listId)
            "browse", "channel" -> segments.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                ?.let(LinkRequest::Page)
            "podcast" -> playlist(listId)
                ?: segments.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let(LinkRequest::Page)
            "episode" -> track(videoId) ?: segments.getOrNull(1)?.let(::track)
            "search" -> queryParams["q"]?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { LinkRequest.Search(it, play = false) }
            "explore" -> LinkRequest.Tab(MusicTab.EXPLORE)
            "library" -> LinkRequest.Tab(MusicTab.LIBRARY)
            "history" -> LinkRequest.Tab(MusicTab.HISTORY)
            "moods_and_genres" -> LinkRequest.Tab(MusicTab.MOODS)
            "charts" -> LinkRequest.Page("FEmusic_charts")
            "new_releases" -> LinkRequest.Page("FEmusic_new_releases")
            null -> {
                track(videoId)
                    ?: playlist(listId)
                    ?: queryParams["q"]?.trim()?.takeIf { it.isNotEmpty() }
                        ?.let { LinkRequest.Search(it, play = false) }
                    ?: if (scheme in YTM_CUSTOM_SCHEMES || segments.isEmpty()) {
                        LinkRequest.Tab(MusicTab.HOME)
                    } else {
                        null
                    }
            }
            else -> track(videoId) ?: playlist(listId)
        }
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = if (eq >= 0) pair.substring(0, eq) else pair
            val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
            val decodedKey = runCatching { URLDecoder.decode(key, "UTF-8") }.getOrDefault(key)
            val decodedVal = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
            if (decodedKey.isNotEmpty() && decodedKey !in map) {
                map[decodedKey] = decodedVal
            }
        }
        return map
    }

    private fun track(videoId: String): LinkRequest.Track? =
        videoId.trim().takeIf { it.isNotEmpty() }?.let(LinkRequest::Track)

    private fun playlist(listId: String): LinkRequest.Page? {
        if (listId.isEmpty()) return null
        return LinkRequest.Page(if (listId.startsWith("VL")) listId else "VL$listId")
    }

    internal fun firstUrl(text: String): String? =
        URL_IN_TEXT.find(text)?.value?.trimEnd('.', ',', ';', ')', ']', '!', '?')

    private val URL_IN_TEXT = Regex("""(?:https?://|vnd\.youtube\.music(?:\.launch)?://)\S+""")
}
