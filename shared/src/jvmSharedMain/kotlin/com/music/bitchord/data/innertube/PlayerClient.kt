package com.music.bitchord.data.innertube

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/**
 * Resolves the Morphe spoof client identity headers and safe googlevideo byte-range ceiling
 * for any resolved stream URL.
 */
data class PlayerClient(
    val clientName: String,
    val clientVersion: String,
    val userAgent: String,
    val origin: String? = null,
) {
    val referer: String? get() = origin?.let { "$it/" }

    fun mediaHeaders(): Map<String, String> = buildMap {
        put("User-Agent", userAgent)
        origin?.let { put("Origin", it) }
        referer?.let { put("Referer", it) }
    }

    companion object {
        private const val YOUTUBE_ORIGIN = "https://www.youtube.com"

        /**
         * Matches a googlevideo stream URL back to its Morphe [MorpheClientType] headers
         * (`c=` / `cver=` query parameters).
         */
        fun forStreamUrl(url: String): PlayerClient {
            val parsed = url.toHttpUrlOrNull()
                ?: return MorpheClientType.VISIONOS_1_02.toPlayerClient()
            val name = parsed.queryParameter("c")?.uppercase(Locale.ROOT)
                ?: return MorpheClientType.VISIONOS_1_02.toPlayerClient()
            val version = parsed.queryParameter("cver")

            val matched = MorpheClientType.entries.firstOrNull {
                it.clientName.equals(name, ignoreCase = true) &&
                    (version == null || it.clientVersion == version)
            } ?: MorpheClientType.entries.firstOrNull {
                it.clientName.equals(name, ignoreCase = true)
            }
            if (matched != null) return matched.toPlayerClient()

            if (name == "WEB_REMIX") {
                return PlayerClient(
                    clientName = "WEB_REMIX",
                    clientVersion = version ?: "1.20260707.12.00",
                    userAgent = MorpheClientType.DESKTOP_USER_AGENT,
                    origin = "https://music.youtube.com",
                )
            }
            return MorpheClientType.TV_SABR.toPlayerClient()
        }

        private fun MorpheClientType.toPlayerClient(): PlayerClient = PlayerClient(
            clientName = clientName,
            clientVersion = clientVersion,
            userAgent = userAgent,
            origin = if (isWebClient || clientName.startsWith("TVHTML5")) YOUTUBE_ORIGIN else null,
        )

        /** Safe single byte-range ceiling per Morphe client to avoid CDN throttling/refusal. */
        fun rangeBytesFor(url: String): Long {
            val parsed = url.toHttpUrlOrNull() ?: return Long.MAX_VALUE
            if (!parsed.host.endsWith("googlevideo.com")) return Long.MAX_VALUE
            val name = parsed.queryParameter("c")?.uppercase(Locale.ROOT)
            return if (name == "ANDROID_VR" || name?.startsWith("TVHTML5_SIMPLY") == true) {
                NARROW_RANGE_BYTES
            } else {
                RANGE_BYTES
            }
        }

        private const val RANGE_BYTES = 1024L * 1024
        private const val NARROW_RANGE_BYTES = 512L * 1024
    }
}
