package com.music.bitchord.data.innertube

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.webkit.CookieManager
import com.music.bitchord.BuildConfig
import com.music.bitchord.data.MonotonicClock
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.innertube.potoken.PoTokenGenerator
import com.music.bitchord.data.innertube.potoken.PoTokenWebView
import com.music.bitchord.data.settings.AppSettings

/**
 * Installs Android platform bindings for the pure Morphe signed-in stream engine:
 * clock, track logger, WebView BotGuard PoToken minter, V8/QuickJS challenge solver,
 * and Settings > Miscellaneous spoof client preferences.
 */
object AndroidStreamHooks {

    /** Before anything logs or resolves. */
    fun installEarly() {
        MonotonicClock.nowMs = SystemClock::elapsedRealtime
        if (BuildConfig.DEBUG) {
            TrackLog.echo = { level, tag, message, error ->
                when (level) {
                    'D' -> Log.d(tag, message, error)
                    'I' -> Log.i(tag, message, error)
                    'W' -> Log.w(tag, message, error)
                    else -> Log.e(tag, message, error)
                }
            }
        }
        TrackLog.sourcesLine = { "sources: youtube (morphe)" }
        TrackLog.headerLines = {
            listOf(
                "build: ${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_TYPE})",
                "device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}",
            )
        }
        StreamResolver.maxKbps = { AppSettings.effectiveAudioQuality.maxKbps }
        StreamResolver.premiumAudio = { AppSettings.youtubePremiumAudio.value }
        MorpheStreamResolver.preferredClient = { AppSettings.spoofClientType.value }
        MorpheStreamResolver.spoofingEnabled = { AppSettings.spoofVideoStreams.value }
    }

    fun initMorphe(context: Context) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences("morphe_spoof_config", Context.MODE_PRIVATE)
        val webViewSupported by lazy { runCatching { CookieManager.getInstance() }.isSuccess }
        val poTokens = PoTokenGenerator(
            createMinter = { PoTokenWebView.getNewPoTokenGenerator(app) },
            available = { webViewSupported },
        )
        MorpheStreamResolver.init(
            filesDir = app.filesDir,
            configStore = object : MorpheStreamResolver.ConfigStore {
                override fun getString(key: String): String? = prefs.getString(key, null)
                override fun putString(key: String, value: String) = prefs.edit().putString(key, value).apply()
            },
            poTokens = poTokens,
            jsSolver = MorpheJsEngineSolver(app),
        )
    }
}
