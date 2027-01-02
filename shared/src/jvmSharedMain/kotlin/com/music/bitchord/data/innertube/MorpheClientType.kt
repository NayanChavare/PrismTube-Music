package com.music.bitchord.data.innertube

/**
 * Pure Morphe spoofing client catalog mirroring
 * `app.morphe.extension.shared.spoof.ClientType` and `SpoofVideoStreamsPatch` (`v2.9.0`).
 *
 * Defaults to [TV_SABR] (Morphe's YouTube Music & YouTube default, signed-in) and steps
 * through the upstream music or video fallback chains if a stream is unavailable or refused.
 */
enum class MorpheClientType(
    val id: Int,
    val clientName: String,
    val displayName: String,
    val clientVersion: String,
    val deviceMake: String,
    val deviceModel: String,
    val osName: String,
    val osVersion: String,
    val androidSdkVersion: Int? = null,
    val clientPlatform: String? = null,
    val userAgent: String,
    val canLogin: Boolean = false,
    val requireLogin: Boolean = false,
    val supportsMultiAudioTracks: Boolean = false,
    val requireJS: Boolean = false,
    val requirePoToken: Boolean = false,
    val requireSABR: Boolean = false,
    val usePlayerEndpoint: Boolean = true,
    val userSelectable: Boolean = true,
) {
    TV_SABR(
        id = 7,
        clientName = "TVHTML5",
        displayName = "TV (SABR)",
        clientVersion = "7.20261007.13.00",
        deviceMake = "Sony",
        deviceModel = "PS4",
        osName = "PlayStation 4",
        osVersion = "",
        clientPlatform = "GAME_CONSOLE",
        userAgent = "Mozilla/5.0 (PS4; Leanback Shell) Gecko/20100101 Firefox/65.0 LeanbackShell/01.00.01.75 Sony PS4/ (PS4, , no, CH)",
        canLogin = true,
        supportsMultiAudioTracks = true,
        requireJS = true,
        requireSABR = true,
    ),
    TV_SABR_WII_U(
        id = 7,
        clientName = "TVHTML5",
        displayName = "TV Wii U (SABR)",
        clientVersion = "7.20261007.13.00",
        deviceMake = "Nintendo",
        deviceModel = "Wii U",
        osName = "Nintendo WiiU",
        osVersion = "",
        clientPlatform = "GAME_CONSOLE",
        userAgent = "Mozilla/5.0 (Nintendo WiiU) AppleWebKit/534.52 (KHTML, like Gecko) NX/2.1.0.8.23 NintendoBrowser/1.1.0.7579.EU",
        canLogin = true,
        supportsMultiAudioTracks = true,
        requireJS = true,
        requireSABR = true,
        userSelectable = false,
    ),
    TV_DASH(
        id = 7,
        clientName = "TVHTML5",
        displayName = "TV Downgraded (Direct)",
        clientVersion = "5.20150304",
        deviceMake = "Samsung",
        deviceModel = "SmartTV",
        osName = "Tizen",
        osVersion = "2.4.0",
        clientPlatform = "TV",
        userAgent = "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1",
        canLogin = true,
        supportsMultiAudioTracks = true,
        requireJS = true,
        userSelectable = true,
    ),
    TV_SIMPLY(
        id = 75,
        clientName = "TVHTML5_SIMPLY",
        displayName = "TV Simply",
        clientVersion = "1.1",
        deviceMake = "Sony",
        deviceModel = "PS4",
        osName = "PlayStation 4",
        osVersion = "",
        clientPlatform = "GAME_CONSOLE",
        userAgent = "Mozilla/5.0 (PS4; Leanback Shell) Gecko/20100101 Firefox/65.0 LeanbackShell/01.00.01.75 Sony PS4/ (PS4, , no, CH)",
        canLogin = true,
        supportsMultiAudioTracks = true,
        requireJS = true,
        requirePoToken = true,
    ),
    VISIONOS_1_02(
        id = 101,
        clientName = "VISIONOS",
        displayName = "visionOS 1.02",
        clientVersion = "1.02",
        deviceMake = "Apple",
        deviceModel = "RealityDevice14,1",
        osName = "visionOS",
        osVersion = "26.6.1",
        userAgent = "com.google.visionosyoutube/1.02 (RealityDevice14,1; U; CPU visionOS 26_6_1 like Mac OS X; en_US) gzip",
        supportsMultiAudioTracks = true,
    ),
    ANDROID_VR_SABR(
        id = 28,
        clientName = "ANDROID_VR",
        displayName = "Android VR (SABR)",
        clientVersion = "1.73.21",
        deviceMake = "Pico",
        deviceModel = "A8110",
        osName = "Android",
        osVersion = "10",
        androidSdkVersion = 29,
        userAgent = "com.google.android.apps.youtube.vr.pico/1.73.21 (Linux; U; Android 10; en_US; A8110 Build/5.13.7) gzip",
        supportsMultiAudioTracks = true,
        requireSABR = true,
    ),
    ANDROID_VR_DASH(
        id = 28,
        clientName = "ANDROID_VR",
        displayName = "Android VR",
        clientVersion = "1.64.34",
        deviceMake = "Pico",
        deviceModel = "A8110",
        osName = "Android",
        osVersion = "10",
        androidSdkVersion = 29,
        userAgent = "com.google.android.apps.youtube.vr.pico/1.64.34 (Linux; U; Android 10; en_US; A8110 Build/5.13.7) gzip",
        usePlayerEndpoint = false,
    ),
    ANDROID_VR_EXPERIMENTAL(
        id = 28,
        clientName = "ANDROID_VR",
        displayName = "Android VR Experimental",
        clientVersion = "1.91.10",
        deviceMake = "Pico",
        deviceModel = "A8110",
        osName = "Android",
        osVersion = "10",
        androidSdkVersion = 29,
        userAgent = "com.google.android.apps.youtube.vr.pico/1.91.10 (Linux; U; Android 10; en_US; A8110 Build/5.13.7) gzip",
        supportsMultiAudioTracks = true,
        requireSABR = true,
    ),
    ANDROID_XR_SABR(
        id = 28,
        clientName = "ANDROID_VR",
        displayName = "Android XR (SABR)",
        clientVersion = "1.73.21",
        deviceMake = "Samsung",
        deviceModel = "SM-I610",
        osName = "Android",
        osVersion = "14",
        androidSdkVersion = 34,
        userAgent = "com.google.android.apps.youtube.xr/1.73.21 (Linux; U; Android 14; en_US; SM-I610 Build/UML1.250710.002.A1) gzip",
        supportsMultiAudioTracks = true,
        requireSABR = true,
        userSelectable = false,
    ),
    ANDROID_XR_DASH(
        id = 28,
        clientName = "ANDROID_VR",
        displayName = "Android XR",
        clientVersion = "1.69.27",
        deviceMake = "Samsung",
        deviceModel = "SM-I610",
        osName = "Android",
        osVersion = "14",
        androidSdkVersion = 34,
        userAgent = "com.google.android.apps.youtube.xr/1.69.27 (Linux; U; Android 14; en_US; SM-I610 Build/UML1.250710.002.A1) gzip",
        usePlayerEndpoint = false,
        userSelectable = false,
    ),
    ANDROID_XR_EXPERIMENTAL(
        id = 28,
        clientName = "ANDROID_VR",
        displayName = "Android XR Experimental",
        clientVersion = "1.91.10",
        deviceMake = "Samsung",
        deviceModel = "SM-I610",
        osName = "Android",
        osVersion = "14",
        androidSdkVersion = 34,
        userAgent = "com.google.android.apps.youtube.xr/1.91.10 (Linux; U; Android 14; en_US; SM-I610 Build/UML1.250710.002.A1) gzip",
        supportsMultiAudioTracks = true,
        requireSABR = true,
        userSelectable = false,
    ),
    ANDROID_CREATOR(
        id = 14,
        clientName = "ANDROID_CREATOR",
        displayName = "Android Studio",
        clientVersion = "26.10.000",
        deviceMake = "Google",
        deviceModel = "Pixel 10 Pro XL",
        osName = "Android",
        osVersion = "16",
        androidSdkVersion = 36,
        userAgent = "com.google.android.apps.youtube.creator/26.10.000 (Linux; U; Android 16; en_US; Pixel 10 Pro XL Build/BD3A.251005.003.W3) gzip",
        canLogin = true,
        requireLogin = true,
    ),
    MWEB(
        id = 2,
        clientName = "MWEB",
        displayName = "Mobile Web (SABR)",
        clientVersion = "2.20261221.00.00",
        deviceMake = "Google",
        deviceModel = "K",
        osName = "Android",
        osVersion = "10",
        clientPlatform = "MOBILE",
        userAgent = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Mobile Safari/537.36",
        canLogin = false,
        supportsMultiAudioTracks = true,
        requireJS = true,
        requirePoToken = false,
        requireSABR = true,
    ),
    WEB(
        id = 1,
        clientName = "WEB",
        displayName = "Desktop Web (SABR)",
        clientVersion = "2.20261221.00.00",
        deviceMake = "",
        deviceModel = "",
        osName = "X11",
        osVersion = "",
        clientPlatform = "DESKTOP",
        userAgent = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36 Edg/158.0.0.0",
        canLogin = false,
        supportsMultiAudioTracks = true,
        requireJS = true,
        requirePoToken = false,
        requireSABR = true,
    ),
    ANDROID_MUSIC_REEL(
        id = 21,
        clientName = "ANDROID_MUSIC",
        displayName = "Android Music Reel",
        clientVersion = "9.05.52",
        deviceMake = "Google",
        deviceModel = "Pixel 9 Pro",
        osName = "Android",
        osVersion = "15",
        androidSdkVersion = 35,
        userAgent = "com.google.android.apps.youtube.music/9.05.52 (Linux; U; Android 15; en_US; Pixel 9 Pro Build/AP4A.250205.002) gzip",
        usePlayerEndpoint = false,
    ),
    ANDROID_MUSIC_NO_SDK(
        id = 21,
        clientName = "ANDROID_MUSIC",
        displayName = "Android Music No SDK",
        clientVersion = "7.12.52",
        deviceMake = "Google",
        deviceModel = "Pixel 9 Pro",
        osName = "Android",
        osVersion = "15",
        userAgent = "com.google.android.apps.youtube.music/7.12.52 (Linux; U; Android 15) gzip",
    );

    val isWebClient: Boolean get() = this == MWEB || this == WEB

    val usesGuideForVisitor: Boolean
        get() = this == TV_SABR || this == TV_SABR_WII_U || this == TV_DASH

    companion object {
        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36 Edg/158.0.0.0"

        val SELECTABLE_CLIENTS: List<MorpheClientType> = entries.filter { it.userSelectable }

        fun fromStorageKey(key: String?): MorpheClientType = when (key) {
            null, "", "auto", "morphe_music_reel" -> TV_SABR
            "morphe_music_no_sdk" -> ANDROID_MUSIC_NO_SDK
            "morphe_visionos" -> VISIONOS_1_02
            "morphe_visionos_1_06" -> VISIONOS_1_02
            "morphe_vr_pico" -> ANDROID_VR_DASH
            else -> entries.firstOrNull { it.name == key && it.userSelectable } ?: TV_SABR
        }

        /**
         * Music fallback chain matching Morphe `v2.9.0`
         * (`StreamingDataRequest.buildClientOrder` + `music/.../SpoofVideoStreamsPatch.java`):
         * `preferred` (+ `TV_SABR_WII_U` if `TV_SABR`), then
         * `[TV_SABR, VISIONOS_1_02, ANDROID_MUSIC_NO_SDK, ANDROID_MUSIC_REEL]`,
         * followed by secondary fallbacks (`TV_DASH`, `ANDROID_VR_DASH`, `TV_SIMPLY`,
         * `ANDROID_CREATOR`, `MWEB`, `WEB`, ...).
         * Skips all `TVHTML5` clients when signed-in TV cookies are rejected.
         */
        fun fallbackOrder(
            preferred: MorpheClientType,
            signedIn: Boolean = false,
            tvCookieRejected: Boolean = false,
        ): List<MorpheClientType> {
            val ordered = LinkedHashSet<MorpheClientType>()
            val skipTv = signedIn && tvCookieRejected
            if (!(skipTv && preferred.clientName.startsWith("TVHTML5"))) {
                ordered += preferred
                if (preferred == TV_SABR) {
                    ordered += TV_SABR_WII_U
                }
            }
            if (!skipTv) {
                ordered += TV_SABR
                ordered += TV_SABR_WII_U
            }
            ordered += VISIONOS_1_02
            ordered += ANDROID_MUSIC_NO_SDK
            ordered += ANDROID_MUSIC_REEL
            if (!skipTv) {
                ordered += TV_DASH
            }
            ordered += ANDROID_VR_DASH
            ordered += TV_SIMPLY
            if (signedIn) {
                ordered += ANDROID_CREATOR
            }
            ordered += MWEB
            ordered += WEB
            ordered += ANDROID_VR_SABR
            ordered += ANDROID_XR_SABR
            ordered += ANDROID_XR_DASH
            ordered += ANDROID_VR_EXPERIMENTAL
            ordered += ANDROID_XR_EXPERIMENTAL
            return ordered.toList()
        }

        /**
         * Video fallback chain matching Morphe `v2.9.0`
         * (`StreamingDataRequest.buildClientOrder` + `youtube/.../SpoofVideoStreamsPatch.java`):
         * `preferred` (+ `TV_SABR_WII_U` if `TV_SABR`), then
         * `[TV_SABR, ANDROID_CREATOR]` (when signed in),
         * followed by secondary fallbacks (`TV_DASH`, `VISIONOS_1_02`, `ANDROID_VR_DASH`,
         * `TV_SIMPLY`, `MWEB`, `WEB`, ...).
         * Skips all `TVHTML5` clients when signed-in TV cookies are rejected.
         */
        fun videoFallbackOrder(
            preferred: MorpheClientType,
            signedIn: Boolean = false,
            tvCookieRejected: Boolean = false,
        ): List<MorpheClientType> {
            val ordered = LinkedHashSet<MorpheClientType>()
            val skipTv = signedIn && tvCookieRejected
            if (!(skipTv && preferred.clientName.startsWith("TVHTML5"))) {
                ordered += preferred
                if (preferred == TV_SABR) {
                    ordered += TV_SABR_WII_U
                }
            }
            if (!skipTv) {
                ordered += TV_SABR
                ordered += TV_SABR_WII_U
            }
            if (signedIn) {
                ordered += ANDROID_CREATOR
            }
            if (!skipTv) {
                ordered += TV_DASH
            }
            ordered += VISIONOS_1_02
            ordered += ANDROID_VR_DASH
            ordered += TV_SIMPLY
            ordered += MWEB
            ordered += WEB
            ordered += ANDROID_VR_SABR
            ordered += ANDROID_XR_SABR
            ordered += ANDROID_XR_DASH
            ordered += ANDROID_VR_EXPERIMENTAL
            ordered += ANDROID_XR_EXPERIMENTAL
            return ordered.toList()
        }
    }
}
