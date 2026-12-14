package com.music.bitchord.data.lyrics

import com.music.bitchord.data.Http
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Shared plumbing for the lyric providers.
 *
 * They are raced or chained by [LyricsRepository], so a provider that hangs or
 * sits behind a Cloudflare challenge must not hold up every subsequent song.
 * [HOST_COOLDOWN_MS] briefly skips hosts returning challenges/5xx errors while
 * leaving genuine `404` track misses unpenalized.
 */
private const val LYRICS_TIMEOUT_SECONDS = 8L
private const val HOST_COOLDOWN_MS = 60_000L

internal const val LYRICS_AGENT = "PrismTube-Music/3.6 (https://github.com/NayanChavare/PrismTube-Music)"

val lyricsJson = Json { ignoreUnknownKeys = true; isLenient = true }

private val blockedHostUntilMs = ConcurrentHashMap<String, Long>()

internal fun isLyricsHostBlocked(host: String): Boolean =
    (blockedHostUntilMs[host] ?: 0L) > System.currentTimeMillis()

internal fun clearBlockedLyricsHosts() {
    blockedHostUntilMs.clear()
}

private val client by lazy {
    // Derived from the shared client, so the connection pool and DNS stay
    // common — only the deadline differs.
    Http.client.newBuilder()
        .callTimeout(LYRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .connectTimeout(3, TimeUnit.SECONDS)
        .build()
}

/** Body of a successful GET, or null for any miss, challenge, or network failure. */
internal fun lyricsGet(url: String): String? {
    val host = url.toHttpUrlOrNull()?.host
    val now = System.currentTimeMillis()
    if (host != null && (blockedHostUntilMs[host] ?: 0L) > now) {
        return null
    }
    return runCatching {
        val request = Request.Builder().url(url)
            .header("User-Agent", LYRICS_AGENT)
            .header("Accept", "application/json")
            .build()
        client.newCall(request).execute().use { response ->
            val code = response.code
            if (code == 404) {
                return null
            }
            if (!response.isSuccessful) {
                val isHtmlChallenge = response.header("Content-Type")?.contains("text/html", ignoreCase = true) == true
                if (host != null && (code == 307 || code == 308 || code == 429 || code >= 500 || (code == 403 && isHtmlChallenge))) {
                    blockedHostUntilMs[host] = System.currentTimeMillis() + HOST_COOLDOWN_MS
                }
                return null
            }
            val body = response.body.string()
            val trimmed = body.trimStart()
            if (host != null &&
                (trimmed.startsWith("<!DOCTYPE", ignoreCase = true) || trimmed.startsWith("<html", ignoreCase = true)) &&
                ("cloudflare" in body || "__cf_" in body || "Just a moment" in body)
            ) {
                blockedHostUntilMs[host] = System.currentTimeMillis() + HOST_COOLDOWN_MS
                return null
            }
            if (host != null) blockedHostUntilMs.remove(host)
            body
        }
    }.getOrNull()
}
