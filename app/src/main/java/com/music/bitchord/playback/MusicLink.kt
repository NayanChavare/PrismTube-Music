package com.music.bitchord.playback

import android.app.SearchManager
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

    /** Words rather than an id: "play Blinding Lights", or a shared search URL. */
    data class Search(val query: String, val play: Boolean) : LinkRequest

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
                val query = intent.getStringExtra(SearchManager.QUERY).orEmpty().trim()
                if (query.isEmpty()) LinkRequest.Resume else LinkRequest.Search(query, play = true)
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
