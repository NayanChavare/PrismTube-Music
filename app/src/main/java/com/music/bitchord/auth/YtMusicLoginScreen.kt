package com.music.bitchord.auth

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewDatabase
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.music.bitchord.data.DebugLog as Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import com.music.bitchord.data.web.QuietWebChromeClient

private const val YOUTUBE_ORIGIN = "https://www.youtube.com"
private const val MOBILE_YOUTUBE_ORIGIN = "https://m.youtube.com"
private const val MUSIC_ORIGIN = "https://music.youtube.com"

private const val LOGIN_URL =
    "https://accounts.google.com/ServiceLogin" +
        "?ltmpl=music&service=youtube&passive=false" +
        "&continue=https%3A%2F%2Fmusic.youtube.com%2F"

private const val TAG = "BitChord"

/**
 * In-app Google sign-in for YouTube Music, and the way to change which channel
 * it listens as.
 *
 * [WebSessionMode.SIGN_IN] loads the standard Google web login with
 * `continue=music.youtube.com`. The user authenticates directly against
 * accounts.google.com (2FA, passkeys etc. all work — it's the real page). When
 * Google redirects back to music.youtube.com the listener confirms the profile
 * shown by the live page. This deliberately leaves a multiple-channel account
 * enough time to choose its Personal or Brand identity before anything is
 * saved. The browser's local Google cookies are cleared on the way in without
 * visiting Google's logout endpoint, so adding an account cannot invalidate a
 * previously saved session.
 *
 * [WebSessionMode.SWITCH_CHANNEL] keeps those cookies and opens YouTube Music
 * itself, so the listener can use the avatar menu's own Accounts list — the one
 * screen that authoritatively knows which channels exist and which is which.
 * Nothing is taken automatically there: the session is read when they say so,
 * by raising [captureRequest].
 *
 * Either way what is read is the page's own `ytcfg`, not a guess made later
 * from a server-side fetch. The credential itself never passes through app code.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun YtMusicLoginScreen(
    mode: WebSessionMode,
    /** Cookie snapshot to install before opening an existing account's channel picker. */
    initialCookie: String? = null,
    onCaptured: (CapturedSession) -> Unit,
    modifier: Modifier = Modifier,
    /**
     * Raise to take the session from the page as it stands. Ignored at its
     * initial value, so arriving on the screen doesn't capture anything.
     */
    captureRequest: Int = 0,
    /** Told when a capture was asked for and there was no session to take. */
    onCaptureUnavailable: () -> Unit = {},
    /** True once a signed-in YouTube Music page is available for confirmation. */
    onPageReady: (Boolean) -> Unit = {},
    /** Called automatically when [mode] is [WebSessionMode.SIGN_IN] and login completes on redirect. */
    onAutoCaptureStarted: () -> Unit = {},
    /** Called if silent auto-capture wasn't ready yet so confirmation button re-enables cleanly. */
    onAutoCaptureCancelled: () -> Unit = {},
    /** For a host that needs the WebView set up differently — the TV app, for its remote. */
    configureWebView: (WebView) -> Unit = {},
) {
    var webView by remember { mutableStateOf<WebView?>(null) }
    var autoCaptureSubmitted by remember(mode, initialCookie) { mutableStateOf(false) }
    var cookiesPrepared by remember(mode, initialCookie) { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose {
            val current = webView
            webView = null
            try {
                current?.stopLoading()
                current?.destroy()
            } catch (_: Throwable) {}
        }
    }
    val currentOnCaptured by rememberUpdatedState(onCaptured)
    val currentOnUnavailable by rememberUpdatedState(onCaptureUnavailable)
    val currentOnPageReady by rememberUpdatedState(onPageReady)
    val currentOnAutoCaptureStarted by rememberUpdatedState(onAutoCaptureStarted)
    val currentOnAutoCaptureCancelled by rememberUpdatedState(onAutoCaptureCancelled)

    LaunchedEffect(captureRequest) {
        if (captureRequest == 0) return@LaunchedEffect
        val view = webView
        if (view == null) currentOnUnavailable()
        else captureFrom(view, currentOnCaptured) {
            autoCaptureSubmitted = false
            currentOnUnavailable()
        }
    }

    AndroidView(
        modifier = modifier.fillMaxSize(),
        factory = { context ->
            WebView(context).apply {
                if (mode == WebSessionMode.SIGN_IN) {
                    clearCache(true)
                    clearHistory()
                    clearFormData()
                    try { WebViewDatabase.getInstance(context).clearHttpAuthUsernamePassword() } catch (_: Throwable) {}
                }
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = true
                // Remove embedded WebView marker (`; wv)`) so Google Login allows modern 2FA/passkeys.
                settings.userAgentString = settings.userAgentString
                    .replace("; wv)", ")")
                    .replace("Version/4.0 ", "")
                val viewInstance = this
                try {
                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(viewInstance, true)
                } catch (_: Throwable) {}
                webChromeClient = QuietWebChromeClient()
                configureWebView(this)

                webViewClient = object : WebViewClient() {
                    private fun isYouTubeHostUrl(url: String?): Boolean =
                        url?.startsWith(MUSIC_ORIGIN) == true ||
                            url?.startsWith(MOBILE_YOUTUBE_ORIGIN) == true ||
                            url?.startsWith(YOUTUBE_ORIGIN) == true

                    private fun isInteractiveSwitcherPage(url: String?): Boolean =
                        url != null && (
                            url.contains("channel_switcher") ||
                                url.contains("select_site") ||
                                url.contains("accounts.google.com") ||
                                url.contains("/signin")
                            )

                    private fun updateReady(view: WebView?, url: String?, finished: Boolean) {
                        val ready = cookiesPrepared && isYouTubeHostUrl(url)
                        currentOnPageReady(ready)
                        if (mode == WebSessionMode.SIGN_IN &&
                            cookiesPrepared &&
                            finished &&
                            ready &&
                            !autoCaptureSubmitted &&
                            !isInteractiveSwitcherPage(url) &&
                            view != null
                        ) {
                            val hasSid = runCatching {
                                val cm = CookieManager.getInstance()
                                listOfNotNull(url, MUSIC_ORIGIN, MOBILE_YOUTUBE_ORIGIN, YOUTUBE_ORIGIN)
                                    .mapNotNull { cm.getCookie(it) }
                                    .any { AuthStore.hasApiSid(it) }
                            }.getOrDefault(false)
                            if (hasSid) {
                                autoCaptureSubmitted = true
                                currentOnAutoCaptureStarted()
                                captureFrom(view, currentOnCaptured) {
                                    // Not ready yet (e.g. brand picker or delayed ytcfg); stay interactive.
                                    autoCaptureSubmitted = false
                                    currentOnAutoCaptureCancelled()
                                }
                            }
                        }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) =
                        updateReady(view, url, finished = true)

                    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) =
                        updateReady(view, url, finished = false)
                }

                webView = this
                val startLoad: () -> Unit = {
                    viewInstance.post {
                        if (webView === viewInstance) {
                            cookiesPrepared = true
                            viewInstance.loadUrl(if (mode == WebSessionMode.SIGN_IN) LOGIN_URL else "$MUSIC_ORIGIN/")
                        }
                    }
                }
                when {
                    mode == WebSessionMode.SIGN_IN -> BrowserSession.clearGoogleCookies(onComplete = startLoad)
                    initialCookie != null -> BrowserSession.installGoogleCookies(initialCookie, onComplete = startLoad)
                    else -> {
                        cookiesPrepared = true
                        loadUrl("$MUSIC_ORIGIN/")
                    }
                }
            }
        },
        onRelease = { view ->
            if (webView === view) webView = null
            try {
                view.stopLoading()
                view.destroy()
            } catch (_: Throwable) {}
        },
    )
}

/**
 * Takes the session from [view], if it is holding one.
 *
 * @return whether there was one to take. False means the cookie jar has no
 *   signing secret in it yet — the page is mid-login, or is not a YouTube page
 *   at all — and the caller should leave the screen open rather than saving
 *   something that cannot sign a request. See [AuthStore.hasApiSid].
 */
private fun captureFrom(
    view: WebView,
    onCaptured: (CapturedSession) -> Unit,
    onUnavailable: () -> Unit,
) {
    val cookieManager = CookieManager.getInstance()
    val candidateOrigins = listOfNotNull(
        view.url?.takeIf { it.startsWith("https://") },
        MUSIC_ORIGIN,
        MOBILE_YOUTUBE_ORIGIN,
        YOUTUBE_ORIGIN,
    ).distinct()
    val cookies = candidateOrigins
        .mapNotNull { origin -> cookieManager.getCookie(origin) }
        .firstOrNull { AuthStore.hasApiSid(it) }
    if (cookies == null) {
        Log.w(TAG, "confirmation requested without SAPISID cookies for ${candidateOrigins.firstOrNull()}")
        onUnavailable()
        return
    }
    // Flushed here rather than left to the WebView's own schedule: the screen
    // is usually closing in the next frame, and a cookie jar written after
    // that is a jar the next sign-in reads instead of this one.
    cookieManager.flush()

    view.evaluateJavascript(YTCFG_PROBE) { raw ->
        val config = raw.parseConfig()
        val loggedIn = config?.get("loggedIn").let {
            it is JsonPrimitive && it.content.equals("true", ignoreCase = true)
        }
        if (config == null || !loggedIn) {
            Log.w(TAG, "confirmation requested before the page exposed a signed-in identity")
            onUnavailable()
            return@evaluateJavascript
        }
        val pageId = config.string("pageId")
        val clientName = config.string("clientName")
        val rawVersion = config.string("clientVersion")
        // www.youtube.com (WEB) / m.youtube.com (MWEB) report 2.x clientVersion; never leak that
        // into Innertube's WEB_REMIX (1.x) calls or music.youtube.com endpoints return HTTP 404.
        val remixVersion = rawVersion?.takeIf {
            clientName == "WEB_REMIX" || it.startsWith("1.")
        }
        onCaptured(
            CapturedSession(
                cookie = cookies,
                // A delegated identity is the most specific answer the live
                // page can give. Otherwise normalise its DATASYNC_ID.
                dataSyncId = pageId ?: normalizeDataSyncId(config.string("dataSyncId")),
                pageId = pageId,
                authUser = config.string("authUser"),
                visitorData = config.string("visitorData"),
                clientVersion = remixVersion,
                loggedIn = true,
            ),
        )
    }
}

/**
 * The identity of the page as the page itself has it.
 *
 * Returns an object rather than a string so the WebView serialises it — a
 * probe that stringified its own result would come back double-encoded. A page
 * without `ytcfg` (an error page, a redirect that hasn't landed) returns null,
 * which is a fine answer and not an error.
 */
private const val YTCFG_PROBE = """
(function () {
  try {
    var cfg = window.ytcfg;
    if (!cfg) return null;
    var data = cfg.data_ || {};
    var get = function (key) {
      var value = cfg.get ? cfg.get(key) : undefined;
      if (value === undefined || value === null || value === '') {
        value = data[key];
      }
      return (value === undefined || value === null || value === '') ? null : String(value);
    };
    var rawLoggedIn = (cfg.get ? cfg.get('LOGGED_IN') : undefined);
    if (rawLoggedIn === undefined || rawLoggedIn === null) rawLoggedIn = data['LOGGED_IN'];
    return {
      loggedIn: String(rawLoggedIn === true || rawLoggedIn === 'true'),
      pageId: get('DELEGATED_SESSION_ID'),
      dataSyncId: get('DATASYNC_ID'),
      authUser: get('SESSION_INDEX'),
      visitorData: get('VISITOR_DATA'),
      clientName: get('INNERTUBE_CLIENT_NAME'),
      clientVersion: get('INNERTUBE_CLIENT_VERSION')
    };
  } catch (e) {
    return null;
  }
})()
"""

private val json = Json { ignoreUnknownKeys = true }

/** The probe's result, or null for anything that isn't the object it promises. */
private fun String?.parseConfig(): JsonObject? =
    this?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
