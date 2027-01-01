package com.music.bitchord.data.innertube

import com.music.bitchord.data.Http
import com.music.bitchord.data.MonotonicClock
import com.music.bitchord.data.TrackLog
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import java.io.File
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Fetches YouTube's `player_ias` JavaScript bundle (from `/iframe_api`), extracts its
 * `signatureTimestamp`, caches it on disk, and delegates `n`/`sig` challenge solving to the
 * platform's Morphe `nsigsolver` JS runtime (WebView V8 `JavaScriptSandbox` + QuickJS fallback).
 */
object MorpheJavaScript {

    private const val TAG = "MorpheJS"
    private const val YOUTUBE_HOST = "://www.youtube.com/"
    private val YOUTUBE_FALLBACK_HOSTS = listOf(
        "://youtube.googleapis.com/",
        "://m.youtube.com/",
    )
    private const val IFRAME_API_URL = "https://www.youtube.com/iframe_api"
    private const val BASE_JS_URL_FORMAT =
        "https://www.youtube.com/s/player/%s/player_ias.vflset/en_US/base.js"
    private const val CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000
    private const val FRESH_DISK_TTL_MS = 6L * 60 * 60 * 1000L
    private val PLAYER_HASH_REGEX = Regex("""player\\/([a-z0-9]{8})\\/""")
    private val STS_REGEX = Regex("""signatureTimestamp[=:](\d+)""")
    private val N_PARAM_REGEX = Regex("""([?&]n=)([^&]+)""")
    private val S_CIPHER_S = Regex("""(?:^|&)s=([^&]+)""")
    private val S_CIPHER_SP = Regex("""(?:^|&)sp=([^&]+)""")
    private val S_CIPHER_URL = Regex("""(?:^|&)url=([^&]+)""")

    interface ChallengeSolver {
        /** Solves [nParams] and [sParams] challenges against [playerJs] identified by [playerHash]. */
        suspend fun solve(
            playerJs: String,
            playerHash: String,
            nParams: List<String>,
            sParams: List<String>,
        ): SolveResult?

        /** Releases idle JS runtimes when the OS asks the process to trim memory. */
        fun trimMemory(aggressive: Boolean = false) = Unit
    }

    data class SolveResult(
        val nSolutions: Map<String, String>,
        val sSolutions: Map<String, String>,
    )

    data class PlayerJsBundle(
        val hash: String,
        val code: String,
        val signatureTimestamp: Int?,
    )

    @Volatile
    private var cacheDir: File? = null

    @Volatile
    private var solver: ChallengeSolver? = null

    @Volatile
    private var cachedBundle: PlayerJsBundle? = null

    @Volatile
    private var lastFetchedAtMs: Long = 0L

    @Volatile
    private var cachedSts: Pair<Int, Long>? = null

    private val loadMutex = Mutex()
    private val nCache = ConcurrentHashMap<String, String>()
    private val sCache = ConcurrentHashMap<String, String>()
    private var cacheHash: String? = null

    fun init(dir: File, challengeSolver: ChallengeSolver) {
        cacheDir = File(dir, "morphe_player_js").apply { mkdirs() }
        solver = challengeSolver
    }

    /** Drops the multi-MB in-memory `base.js` string; disk cache & STS remain available. */
    fun trimMemory(aggressive: Boolean = false) {
        cachedBundle = null
        if (aggressive) {
            nCache.clear()
            sCache.clear()
        } else {
            if (nCache.size > 128) nCache.clear()
            if (sCache.size > 128) sCache.clear()
        }
        solver?.trimMemory(aggressive = aggressive)
    }

    suspend fun getSignatureTimestamp(): Int? {
        val now = MonotonicClock.nowMs()
        cachedBundle?.takeIf { now - lastFetchedAtMs < CACHE_TTL_MS }?.signatureTimestamp?.let { return it }
        cachedSts?.takeIf { now - it.second < CACHE_TTL_MS }?.first?.let { return it }
        readCachedStsFromDisk(now)?.let { sts ->
            cachedSts = sts to now
            return sts
        }
        return ensurePlayerJs()?.signatureTimestamp?.also { sts ->
            cachedSts = sts to MonotonicClock.nowMs()
            writeCachedStsToDisk(sts)
        }
    }

    suspend fun ensurePlayerJs(): PlayerJsBundle? {
        val now = MonotonicClock.nowMs()
        cachedBundle?.let { existing ->
            if (now - lastFetchedAtMs < CACHE_TTL_MS) return existing
        }
        return loadMutex.withLock {
            val recheck = MonotonicClock.nowMs()
            cachedBundle?.let { existing ->
                if (recheck - lastFetchedAtMs < CACHE_TTL_MS) return@withLock existing
            }
            val fetched = fetchOrLoadPlayerJs() ?: return@withLock null
            if (cacheHash != fetched.hash) {
                nCache.clear()
                sCache.clear()
                cacheHash = fetched.hash
            }
            cachedBundle = fetched
            lastFetchedAtMs = recheck
            fetched
        }
    }

    /** Deobfuscates a single URL's `n` throttling parameter if present. */
    suspend fun deobfuscateUrlN(url: String): String? {
        val match = N_PARAM_REGEX.find(url) ?: return url
        val range = match.groups[2]?.range ?: return url
        val encodedN = match.groupValues[2]
        val decodedN = decodeUrl(encodedN)
        val bundle = ensurePlayerJs() ?: return null
        val solved = solveChallenge(bundle, listOf(decodedN), emptyList()).first[decodedN]
            ?: return null
        return url.replaceRange(range, solved)
    }

    /**
     * Resolves a batch of direct `url` or `signatureCipher` strings cleanly via a single
     * Morphe JS solver batch pass.
     */
    suspend fun deobfuscateUrls(
        rawUrls: List<String?>,
        signatureCiphers: List<String?>,
    ): List<String?> {
        val bundle = ensurePlayerJs() ?: return List(rawUrls.size) { null }
        val rawNList = ArrayList<String>(rawUrls.size)
        val rawSList = ArrayList<String>(rawUrls.size)
        val rawBaseList = arrayOfNulls<String>(rawUrls.size)
        val spParamList = arrayOfNulls<String>(rawUrls.size)

        for (i in rawUrls.indices) {
            val cipher = signatureCiphers.getOrNull(i)
            val baseUrl = if (!cipher.isNullOrBlank()) {
                val urlEncoded = S_CIPHER_URL.find(cipher)?.groupValues?.get(1)
                val sEncoded = S_CIPHER_S.find(cipher)?.groupValues?.get(1)
                val sp = S_CIPHER_SP.find(cipher)?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: "sig"
                if (urlEncoded != null && sEncoded != null) {
                    spParamList[i] = sp
                    rawSList += decodeUrl(sEncoded)
                    decodeUrl(urlEncoded)
                } else {
                    null
                }
            } else {
                rawUrls[i]
            }
            rawBaseList[i] = baseUrl
            if (baseUrl != null) {
                N_PARAM_REGEX.find(baseUrl)?.groupValues?.get(2)?.let { enc ->
                    rawNList += decodeUrl(enc)
                }
            }
        }

        val (nMap, sMap) = solveChallenge(bundle, rawNList.distinct(), rawSList.distinct())
        var sCursor = 0
        return rawBaseList.indices.map { i ->
            val base = rawBaseList[i] ?: return@map null
            var result = base
            val cipher = signatureCiphers.getOrNull(i)
            if (!cipher.isNullOrBlank() && spParamList[i] != null) {
                val rawS = rawSList.getOrNull(sCursor++) ?: return@map null
                val solvedS = sMap[rawS] ?: return@map null
                val sep = if ('?' in result) "&" else "?"
                result = "$result$sep${spParamList[i]}=$solvedS"
            }
            val nMatch = N_PARAM_REGEX.find(result)
            if (nMatch != null) {
                val range = nMatch.groups[2]?.range ?: return@map null
                val enc = nMatch.groupValues[2]
                val rawN = decodeUrl(enc)
                val solvedN = nMap[rawN] ?: return@map null
                result = result.replaceRange(range, solvedN)
            }
            result
        }
    }

    private suspend fun solveChallenge(
        bundle: PlayerJsBundle,
        nInputs: List<String>,
        sInputs: List<String>,
    ): Pair<Map<String, String>, Map<String, String>> {
        val missingN = nInputs.filter { !nCache.containsKey(it) }
        val missingS = sInputs.filter { !sCache.containsKey(it) }
        if (missingN.isNotEmpty() || missingS.isNotEmpty()) {
            val activeSolver = solver
            if (activeSolver != null) {
                val solved = activeSolver.solve(bundle.code, bundle.hash, missingN, missingS)
                if (solved != null) {
                    if (nCache.size >= 512) nCache.clear()
                    if (sCache.size >= 512) sCache.clear()
                    nCache.putAll(solved.nSolutions)
                    sCache.putAll(solved.sSolutions)
                }
            } else {
                TrackLog.w(TAG, "No ChallengeSolver installed")
            }
        }
        val outN = nInputs.mapNotNull { key -> nCache[key]?.let { key to it } }.toMap()
        val outS = sInputs.mapNotNull { key -> sCache[key]?.let { key to it } }.toMap()
        return outN to outS
    }

    private fun fetchOrLoadPlayerJs(): PlayerJsBundle? {
        val dir = cacheDir
        // Reuse fresh on-disk player JS within FRESH_DISK_TTL_MS without hitting youtube.com/iframe_api on every launch.
        if (dir != null) {
            val latest = dir.listFiles { f -> f.name.startsWith("player_js_") && f.name.endsWith(".js") }
                ?.maxByOrNull { it.lastModified() }
            if (latest != null && System.currentTimeMillis() - latest.lastModified() < FRESH_DISK_TTL_MS) {
                val hash = latest.name.removePrefix("player_js_").removeSuffix(".js")
                val code = runCatching { latest.readText() }.getOrNull()
                if (!code.isNullOrBlank()) {
                    val sts = STS_REGEX.find(code)?.groupValues?.get(1)?.toIntOrNull()
                    return PlayerJsBundle(hash, code, sts)
                }
            }
        }

        val iframeText = httpGetYouTubeText(IFRAME_API_URL)
        val liveHash = iframeText?.let { PLAYER_HASH_REGEX.find(it)?.groupValues?.get(1) }

        if (liveHash != null && dir != null) {
            val cachedFile = File(dir, "player_js_$liveHash.js")
            if (cachedFile.isFile) {
                val code = runCatching { cachedFile.readText() }.getOrNull()
                if (!code.isNullOrBlank()) {
                    try { cachedFile.setLastModified(System.currentTimeMillis()) } catch (_: Throwable) {}
                    val sts = STS_REGEX.find(code)?.groupValues?.get(1)?.toIntOrNull()
                    return PlayerJsBundle(liveHash, code, sts)
                }
            }
        }

        val targetHash = liveHash ?: run {
            val cached = dir?.listFiles { f -> f.name.startsWith("player_js_") && f.name.endsWith(".js") }
                ?.maxByOrNull { it.lastModified() }
            if (cached != null) {
                val hash = cached.name.removePrefix("player_js_").removeSuffix(".js")
                val code = runCatching { cached.readText() }.getOrNull()
                if (!code.isNullOrBlank()) {
                    val sts = STS_REGEX.find(code)?.groupValues?.get(1)?.toIntOrNull()
                    return PlayerJsBundle(hash, code, sts)
                }
            }
            return null
        }

        val playerUrl = BASE_JS_URL_FORMAT.format(targetHash)
        val code = httpGetYouTubeText(playerUrl) ?: return null
        val sts = STS_REGEX.find(code)?.groupValues?.get(1)?.toIntOrNull()
        if (dir != null) {
            try {
                val out = File(dir, "player_js_$targetHash.js")
                val tmp = File(dir, "player_js_$targetHash.js.tmp")
                tmp.writeText(code)
                tmp.renameTo(out)
                dir.listFiles { f ->
                    f.name.startsWith("player_js_") && f.name != out.name
                }?.forEach { it.delete() }
            } catch (_: Throwable) {}
        }
        TrackLog.d(TAG, "loaded player JS $targetHash (sts=$sts, len=${code.length})")
        sts?.let {
            cachedSts = it to MonotonicClock.nowMs()
            writeCachedStsToDisk(it)
        }
        return PlayerJsBundle(targetHash, code, sts)
    }

    private fun readCachedStsFromDisk(nowMs: Long): Int? {
        val file = cacheDir?.let { File(it, "player_sts.txt") } ?: return null
        if (!file.isFile) return null
        val parts = runCatching { file.readText().trim().split(':') }.getOrNull() ?: return null
        val sts = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val savedWallMs = parts.getOrNull(1)?.toLongOrNull() ?: return null
        if (System.currentTimeMillis() - savedWallMs !in 0L..CACHE_TTL_MS) return null
        cachedSts = sts to nowMs
        return sts
    }

    private fun writeCachedStsToDisk(sts: Int) {
        val dir = cacheDir ?: return
        try {
            File(dir, "player_sts.txt").writeText("$sts:${System.currentTimeMillis()}")
        } catch (_: Throwable) {}
    }

    /**
     * Fetches a `www.youtube.com` resource, falling back to `youtube.googleapis.com`
     * and `m.youtube.com` when networks block `www.youtube.com` (Morphe #6865).
     */
    private fun httpGetYouTubeText(url: String): String? {
        httpGetText(url)?.takeIf { it.isNotBlank() }?.let { return it }
        for (fallbackHost in YOUTUBE_FALLBACK_HOSTS) {
            val altUrl = url.replace(YOUTUBE_HOST, fallbackHost)
            if (altUrl != url) {
                httpGetText(altUrl)?.takeIf { it.isNotBlank() }?.let { return it }
            }
        }
        return null
    }

    private fun httpGetText(url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", MorpheClientType.DESKTOP_USER_AGENT)
            .build()
        Http.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) null else resp.body.string()
        }
    }.getOrNull()

    private fun decodeUrl(value: String): String =
        runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
}
