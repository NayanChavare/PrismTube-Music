package com.music.bitchord.data

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.IntentCompat
import androidx.core.content.pm.PackageInfoCompat
import com.music.bitchord.BuildConfig
import com.music.bitchord.data.DebugLog as Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * BitChord ships as a sideloaded APK off GitHub Releases rather than through
 * a store, so there's nothing to push an update notice on its own — this
 * polls the repo's "latest release" once per launch and compares its tag
 * against the running build.
 *
 * The update itself is also handled here: the release's `.apk` asset is
 * downloaded into the app's cache and handed to the system package installer,
 * so the whole round trip stays inside the app instead of bouncing out to a
 * browser.
 */
object AppUpdateChecker {

    data class UpdateInfo(
        val version: String,
        val releaseUrl: String,
        val apkUrl: String?,
        /** SHA-256 GitHub published for the asset, without the `sha256:` prefix. */
        val apkSha256: String? = null,
        val apkSize: Long? = null,
        /** The release's own Markdown body, shown as this update's "what's new". */
        val notes: String?,
    )

    internal data class UpdateAsset(
        val name: String,
        val url: String,
        val sha256: String?,
        val size: Long?,
    )

    internal data class ReleaseEntry(
        val version: String,
        val notes: String?,
        val release: JsonObject,
    )

    private const val CACHE_SUBDIR = "updates"
    private const val ACTION_INSTALL_STATUS = "com.music.bitchord.action.UPDATE_INSTALL_STATUS"
    private const val INSTALL_REQUEST_CODE = 0x5054
    private val HOTFIX_TOKEN_REGEX = Regex("^(?:hotfix|hf|patch)(\\d*)$", RegexOption.IGNORE_CASE)
    private val TRAILING_DIGITS_REGEX = Regex("(\\d+)$")

    private const val RELEASES_URL =
        "https://api.github.com/repos/NayanChavare/PrismTube-Music/releases?per_page=50"

    private val json = Json { ignoreUnknownKeys = true }
    internal val installerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _available = MutableStateFlow<UpdateInfo?>(null)
    val available = _available.asStateFlow()

    /** Where this update's APK download currently stands, for the dialog's progress row. */
    sealed interface DownloadState {
        data object Idle : DownloadState
        data class Downloading(val fraction: Float) : DownloadState
        data class Ready(val file: File) : DownloadState
        data object Installing : DownloadState
        data class Failed(val message: String) : DownloadState
    }

    private val _download = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val download = _download.asStateFlow()

    @Volatile
    private var downloadJob: Job? = null

    /** Set from the UI thread when the user cancels; polled between network reads. */
    @Volatile
    private var downloadCancelled = false

    @Volatile
    private var activeInstallSessionId: Int? = null

    @Volatile
    private var sessionCallbackRegistered = false

    private val sessionLock = Any()

    suspend fun check() = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder().url(RELEASES_URL).build()
            val body = Http.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null else response.body.string()
            } ?: return@runCatching
            val entries = json.parseToJsonElement(body).jsonArray
                .mapNotNull { it as? JsonObject }
                .filter { obj ->
                    obj["draft"]?.jsonPrimitive?.booleanOrNull != true &&
                        obj["prerelease"]?.jsonPrimitive?.booleanOrNull != true
                }
                .mapNotNull { obj ->
                    val tag = obj["tag_name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    ReleaseEntry(
                        version = tag.removePrefix("v"),
                        notes = obj["body"]?.jsonPrimitive?.contentOrNull,
                        release = obj,
                    )
                }
            val latestEntry = entries.maxWithOrNull { a, b -> compareVersions(a.version, b.version) }
                ?: return@runCatching
            val latest = latestEntry.version
            if (!isNewer(latest, BuildConfig.VERSION_NAME)) return@runCatching
            val url = latestEntry.release["html_url"]?.jsonPrimitive?.contentOrNull ?: return@runCatching
            val asset = selectUpdateApk(
                latestEntry.release,
                Build.SUPPORTED_ABIS.toList(),
                BuildConfig.UPDATE_APK_PREFIX,
            )
            val combinedNotes = combineReleaseNotes(
                releases = entries,
                installedVersion = BuildConfig.VERSION_NAME,
                latestVersion = latest,
            )
            _available.value = UpdateInfo(
                version = latest,
                releaseUrl = url,
                apkUrl = asset?.url,
                apkSha256 = asset?.sha256,
                apkSize = asset?.size,
                notes = combinedNotes,
            )
        }
    }

    /**
     * Combines release bodies for every published release strictly newer than
     * [installedVersion] up to and including [latestVersion], newest first.
     * A single release returns its body verbatim; multiple releases get a
     * version heading and horizontal rule between them.
     */
    internal fun combineReleaseNotes(
        releases: List<ReleaseEntry>,
        installedVersion: String,
        latestVersion: String,
    ): String? {
        val inRange = releases
            .filter { entry ->
                isNewer(entry.version, installedVersion) &&
                    !isNewer(entry.version, latestVersion) &&
                    !entry.notes.isNullOrBlank()
            }
            .distinctBy { parseVersion(it.version) }
            .sortedWith { a, b -> compareVersions(b.version, a.version) }
        return when (inRange.size) {
            0 -> null
            1 -> inRange.first().notes?.trim()
            else -> inRange.joinToString("\n\n---\n\n") { entry ->
                "### v${entry.version.removePrefix("v")}\n\n${entry.notes?.trim().orEmpty()}"
            }
        }
    }

    /**
     * Wipes any APK left over from a previous run. Called once at cold start
     * so a downloaded update is only ever "Install Now" for the session that
     * downloaded it — the next launch starts clean rather than trying to work
     * out whether a leftover file is still good.
     */
    suspend fun clearCache(context: Context) = withContext(Dispatchers.IO) {
        // The download outlives the dialog, so this can run in a process that
        // is still downloading, holds a finished APK for "Install Now", or is
        // actively committing an install session: leave all three alone.
        if (downloadJob?.isActive == true ||
            _download.value is DownloadState.Ready ||
            _download.value is DownloadState.Installing
        ) return@withContext
        clearCacheFiles(context)
    }

    internal fun clearCacheFiles(context: Context) {
        try {
            val dir = File(context.cacheDir, CACHE_SUBDIR)
            dir.listFiles()?.forEach { it.delete() }
        } catch (_: Throwable) {}
    }

    /**
     * One release carries the phone app and the TV app, each as a universal
     * APK plus per-ABI splits:
     *
     *     BitChord-v1.8.apk     BitChord-v1.8_arm64-v8a.apk     ...
     *     BitChordTV-v1.8.apk   BitChordTV-v1.8_arm64-v8a.apk   ...
     *
     * so this app's APKs are the ones named with its own
     * [BuildConfig.UPDATE_APK_PREFIX] — "BitChord-" never matches a TV file,
     * since the prefix ends at the hyphen. The universal build (no `_ABI`
     * suffix) is taken first, as it installs anywhere; failing that, the split
     * for this device's ABI. A release with neither leaves
     * [UpdateInfo.apkUrl] null and the UI falls back to opening the releases
     * page.
     */
    /**
     * Pick this device's APK: its own ABI split first, then the universal file.
     * Every asset's published digest and size travel with it so the download
     * can be verified before the installer sees it.
     */
    internal fun selectUpdateApk(
        release: JsonObject,
        supportedAbis: List<String>,
        prefix: String,
    ): UpdateAsset? {
        val apks = release["assets"]?.jsonArray
            ?.mapNotNull { it as? JsonObject }
            ?.mapNotNull { asset ->
                val name = asset["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val ours = name.startsWith(prefix, ignoreCase = true) &&
                    name.endsWith(".apk", ignoreCase = true) &&
                    asset["state"]?.jsonPrimitive?.contentOrNull == "uploaded"
                if (!ours) return@mapNotNull null
                val digest = asset["digest"]?.jsonPrimitive?.contentOrNull
                    ?.removePrefix("sha256:")
                    ?.takeIf { it.length == 64 }
                val size = asset["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                UpdateAsset(name, url, digest, size)
            }
            .orEmpty()

        supportedAbis.forEach { abi ->
            apks.firstOrNull { it.name.substringBeforeLast('.').endsWith("_$abi", ignoreCase = true) }
                ?.let { return it }
        }
        return apks.firstOrNull { asset ->
            asset.name.substringBeforeLast('.').substringAfter(prefix).none { it == '_' }
        }
    }

    /**
     * Streams the current update's APK into the app cache, reporting progress
     * through [download]. A finished file survives a cancelled dialog: until
     * the state is reset, "Install Now" comes straight back without a second
     * download.
     */
    suspend fun downloadApk(context: Context): Unit = withContext(Dispatchers.IO) {
        val info = _available.value ?: return@withContext
        val url = info.apkUrl ?: return@withContext
        downloadCancelled = false
        _download.value = DownloadState.Downloading(0f)

        runCatching {
            val dir = File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
            // Drop anything left over from an earlier attempt, and write into
            // a `.part` temp file so an interrupted stream never appears ready.
            dir.listFiles()?.forEach { it.delete() }
            val target = File(dir, "ptmusic-${info.version}.apk")
            val partFile = File(dir, "${target.name}.part")

            val request = Request.Builder().url(url).build()
            val digest = MessageDigest.getInstance("SHA-256")
            var readTotal = 0L
            Http.client.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "Download failed: HTTP ${response.code}" }
                val body = response.body
                val total = body.contentLength().takeIf { it > 0 }

                body.byteStream().use { input ->
                    partFile.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (downloadCancelled) {
                                partFile.delete()
                                _download.value = DownloadState.Idle
                                return@withContext
                            }
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            readTotal += read
                            total?.let {
                                _download.value =
                                    DownloadState.Downloading((readTotal.toFloat() / it).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
            val failure = verifyDownloadedApk(
                context = context.applicationContext,
                file = partFile,
                expectedSize = info.apkSize,
                actualSize = readTotal,
                expectedSha256 = info.apkSha256,
                actualSha256 = actual,
            )
            if (failure != null || !partFile.renameTo(target)) {
                // Never leave a file that failed verification where a later
                // install could pick it up.
                partFile.delete()
                target.delete()
                error(failure ?: "Could not finalize downloaded APK")
            }
            _download.value = DownloadState.Ready(target)
        }.onFailure { error ->
            _download.value = if (downloadCancelled) {
                DownloadState.Idle
            } else {
                DownloadState.Failed(error.message ?: "Download failed")
            }
        }
    }

    /**
     * Launches [downloadApk] on [installerScope] so the transfer survives
     * closing the dialog, serializing behind any cancelled download still
     * winding down so two jobs never race on the `.part` file.
     */
    fun startDownload(context: Context) {
        if (downloadJob?.isActive == true) return
        val appContext = context.applicationContext
        val previous = downloadJob
        downloadJob = installerScope.launch {
            previous?.join()
            downloadApk(appContext)
        }
    }

    /** Stops an in-flight download; the next read loop sees this and bails. */
    fun cancelDownload() {
        downloadCancelled = true
    }

    /** Back to square one after a failure, so the dialog offers Download again. */
    fun resetDownload() {
        _download.value = DownloadState.Idle
    }

    /**
     * Re-verifies [file], streams it into Android's [PackageInstaller] session,
     * and removes the cached APK immediately after commit so update files do not
     * remain on storage.
     */
    fun installApk(context: Context, file: File) {
        if (_download.value is DownloadState.Installing) return
        val appContext = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !appContext.packageManager.canRequestPackageInstalls()
        ) {
            val opened = runCatching {
                appContext.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                        .setData(Uri.parse("package:${appContext.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.isSuccess
            if (opened) return
        }

        val info = _available.value
        _download.value = DownloadState.Installing
        installerScope.launch {
            var session: PackageInstaller.Session? = null
            var committed = false
            try {
                val failure = verifyDownloadedApk(
                    context = appContext,
                    file = file,
                    expectedSize = info?.apkSize,
                    actualSize = null,
                    expectedSha256 = info?.apkSha256,
                    actualSha256 = null,
                )
                if (failure != null) {
                    file.delete()
                    _download.value = DownloadState.Failed(failure)
                    return@launch
                }

                val installer = appContext.packageManager.packageInstaller
                ensureSessionCallback(appContext, installer)
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(appContext.packageName)
                }
                val sessionId = installer.createSession(params)
                activeInstallSessionId = sessionId
                session = installer.openSession(sessionId)
                file.inputStream().use { input ->
                    session.openWrite("update.apk", 0L, file.length()).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                        session.fsync(output)
                    }
                }
                val callbackIntent = Intent(appContext, UpdateInstallReceiver::class.java).apply {
                    action = ACTION_INSTALL_STATUS
                }
                val pendingFlags = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0) or
                    PendingIntent.FLAG_UPDATE_CURRENT
                val statusIntent = PendingIntent.getBroadcast(
                    appContext,
                    INSTALL_REQUEST_CODE,
                    callbackIntent,
                    pendingFlags,
                )
                session.commit(statusIntent.intentSender)
                committed = true
                // System PackageInstaller holds its own staged copy after commit,
                // so wipe our cached APK right away regardless of install outcome.
                clearCacheFiles(appContext)
            } catch (error: Throwable) {
                Log.w("BitChord", "Failed to stage update APK: ${error.message}")
                activeInstallSessionId = null
                if (!committed) try { session?.abandon() } catch (_: Throwable) {}
                clearCacheFiles(appContext)
                _download.value = DownloadState.Failed(error.message ?: "Couldn’t start installer")
            } finally {
                try { session?.close() } catch (_: Throwable) {}
            }
        }
    }

    private fun ensureSessionCallback(appContext: Context, installer: PackageInstaller) {
        synchronized(sessionLock) {
            if (sessionCallbackRegistered) return
            sessionCallbackRegistered = true
            val handler = Handler(Looper.getMainLooper())
            installer.registerSessionCallback(
                object : PackageInstaller.SessionCallback() {
                    override fun onCreated(sessionId: Int) = Unit
                    override fun onBadgingChanged(sessionId: Int) = Unit
                    override fun onActiveChanged(sessionId: Int, active: Boolean) = Unit
                    override fun onProgressChanged(sessionId: Int, progress: Float) = Unit
                    override fun onFinished(sessionId: Int, success: Boolean) {
                        if (sessionId != activeInstallSessionId) return
                        activeInstallSessionId = null
                        if (success) {
                            onInstallSucceeded(appContext)
                        } else if (_download.value is DownloadState.Installing) {
                            onInstallAborted(appContext)
                        }
                    }
                },
                handler,
            )
        }
    }

    /**
     * Reconciles [DownloadState.Installing] when returning to the app: if Android's
     * [PackageInstaller] session is still open/installing, keeps showing Installing; if
     * the system prompt vanished silently without an abort broadcast, returns to Idle.
     */
    fun refreshInstallState(context: Context) {
        if (_download.value !is DownloadState.Installing) return
        val sessionId = activeInstallSessionId ?: return
        val appContext = context.applicationContext
        val sessionAlive = runCatching {
            appContext.packageManager.packageInstaller.getSessionInfo(sessionId) != null
        }.getOrDefault(false)
        if (!sessionAlive && _download.value is DownloadState.Installing) {
            activeInstallSessionId = null
            _download.value = DownloadState.Idle
        }
    }

    internal fun onUserPromptDispatched(context: Context) {
        // System PackageInstaller holds its own staged copy once committed, so remove
        // our cache file now, but keep DownloadState.Installing while installation runs.
        clearCacheFiles(context)
    }

    internal fun onInstallSucceeded(context: Context) {
        activeInstallSessionId = null
        clearCacheFiles(context)
        _download.value = DownloadState.Idle
        _available.value = null
    }

    internal fun onInstallAborted(context: Context) {
        activeInstallSessionId = null
        clearCacheFiles(context)
        if (_download.value !is DownloadState.Failed) {
            _download.value = DownloadState.Idle
        }
    }

    internal fun onInstallFailed(context: Context, message: String) {
        activeInstallSessionId = null
        clearCacheFiles(context)
        _download.value = DownloadState.Failed(message)
    }

    /**
     * Verifies a downloaded update APK on disk before surfacing it as ready or
     * handing it to [PackageInstaller]: non-empty file, exact asset size and
     * SHA-256 (when published), matching package name, non-downgrade version
     * code, and matching signing certificate fingerprint.
     */
    private fun verifyDownloadedApk(
        context: Context,
        file: File,
        expectedSize: Long?,
        actualSize: Long?,
        expectedSha256: String?,
        actualSha256: String?,
    ): String? {
        if (!file.isFile || !file.exists()) return "Downloaded APK is missing"
        val size = actualSize ?: file.length()
        if (size <= 0L) return "Downloaded APK is empty"
        if (expectedSize != null && size != expectedSize) {
            return "Downloaded APK size does not match the release"
        }
        val sha256 = actualSha256 ?: computeSha256(file)
        if (expectedSha256 != null && !expectedSha256.equals(sha256, ignoreCase = true)) {
            return "Downloaded APK failed its SHA-256 check"
        }

        val pm = context.packageManager
        val flags = signingQueryFlags()
        val archive = runCatching { pm.getPackageArchiveInfo(file.absolutePath, flags) }.getOrNull()
            ?: return "Downloaded APK archive could not be read"
        if (!isExpectedPackage(archive.packageName, context.packageName)) {
            return "Downloaded APK is not ${context.packageName}"
        }
        val installed = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull()
            ?: return "Could not inspect installed app signature"

        val archiveVersionCode = PackageInfoCompat.getLongVersionCode(archive)
        val installedVersionCode = PackageInfoCompat.getLongVersionCode(installed)
        if (!isCompatibleVersionCode(archiveVersionCode, installedVersionCode)) {
            return "Downloaded APK is older than the installed version"
        }
        val installedSigners = installed.extractSignerSha256()
        val archiveSigners = archive.extractSignerSha256()
        if (!haveMatchingSigners(installedSigners, archiveSigners)) {
            return "Downloaded APK signature does not match the installed app"
        }
        return null
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    @Suppress("DEPRECATION")
    private fun signingQueryFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            PackageManager.GET_SIGNATURES
        }

    @Suppress("DEPRECATION")
    private fun PackageInfo.extractSignerSha256(): Set<String> {
        val rawSignatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            signingInfo?.let { info ->
                info.apkContentsSigners?.takeIf { it.isNotEmpty() }
                    ?: info.signingCertificateHistory
            }.orEmpty().ifEmpty { signatures.orEmpty() }
        } else {
            signatures.orEmpty()
        }
        if (rawSignatures.isEmpty()) return emptySet()
        val digest = MessageDigest.getInstance("SHA-256")
        return rawSignatures.mapTo(LinkedHashSet()) { sig ->
            digest.digest(sig.toByteArray()).joinToString("") { "%02x".format(Locale.ROOT, it) }
        }
    }

    /** Whether a downloaded APK's package is the one installed; an unreadable archive is not. */
    internal fun isExpectedPackage(archivePackage: String?, ownPackage: String): Boolean =
        archivePackage != null && archivePackage == ownPackage

    internal fun isCompatibleVersionCode(archiveVersionCode: Long, installedVersionCode: Long): Boolean =
        archiveVersionCode >= installedVersionCode

    internal fun haveMatchingSigners(installedSha256: Set<String>, archiveSha256: Set<String>): Boolean =
        installedSha256.isNotEmpty() && archiveSha256.isNotEmpty() && installedSha256.any { it in archiveSha256 }

    /**
     * Parsed version tuple supporting standard `X.Y.Z`, 4-digit hotfix `X.Y.Z.N`,
     * hyphen hotfix suffixes (`-hotfixN`, `-hfN`, `-patchN`), and prereleases ordered as
     * `alpha` (0) < `beta` / generic pre-release (1) < `rc` (2) < final/hotfix (3).
     */
    private data class ParsedVersion(
        val parts: List<Int>,
        val stageRank: Int,
        val stageNum: Int = 0,
    )

    private fun parseVersion(raw: String): ParsedVersion {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V")
        val dash = cleaned.indexOf('-')
        val base = if (dash >= 0) cleaned.substring(0, dash) else cleaned
        val parts = base.split(".").map { it.toIntOrNull() ?: 0 }.toMutableList()
        if (dash < 0) return ParsedVersion(parts, stageRank = STAGE_FINAL)

        val suffixTokens = cleaned.substring(dash + 1)
            .split('-', '.')
            .filter { it.isNotBlank() }
            .toMutableList()
        val firstHotfix = suffixTokens.firstOrNull()?.let { HOTFIX_TOKEN_REGEX.matchEntire(it) }
        if (firstHotfix != null) {
            while (parts.size < 3) parts.add(0)
            parts.add(firstHotfix.groupValues[1].toIntOrNull() ?: 1)
            suffixTokens.removeAt(0)
        }
        if (suffixTokens.isEmpty()) {
            return ParsedVersion(parts = parts, stageRank = STAGE_FINAL)
        }
        val stageToken = suffixTokens.last().lowercase(Locale.ROOT)
        val stageRank = when {
            stageToken.startsWith("alpha") -> STAGE_ALPHA
            stageToken.startsWith("rc") -> STAGE_RC
            else -> STAGE_BETA
        }
        val stageNum = TRAILING_DIGITS_REGEX.find(stageToken)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return ParsedVersion(parts = parts, stageRank = stageRank, stageNum = stageNum)
    }

    private fun compareVersions(a: String, b: String): Int {
        val pa = parseVersion(a)
        val pb = parseVersion(b)
        for (i in 0 until maxOf(pa.parts.size, pb.parts.size)) {
            val x = pa.parts.getOrElse(i) { 0 }
            val y = pb.parts.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        if (pa.stageRank != pb.stageRank) return pa.stageRank.compareTo(pb.stageRank)
        return pa.stageNum.compareTo(pb.stageNum)
    }

    /**
     * Numeric, dot-separated comparison — "1.10" outranks "1.9", hotfixes
     * ("3.5.2.1" or "3.5.2-hotfix1") outrank "3.5.2", and prereleases order as
     * alpha < beta < rc < final ("3.5.2-beta10" > "3.5.2-beta9").
     */
    internal fun isNewer(latest: String, current: String): Boolean =
        compareVersions(latest, current) > 0

    private const val STAGE_ALPHA = 0
    private const val STAGE_BETA = 1
    private const val STAGE_RC = 2
    private const val STAGE_FINAL = 3
}

/**
 * Handles [PackageInstaller] session callbacks so user confirmations open cleanly
 * and cached APK files / download states are reset immediately afterward.
 */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val appContext = context.applicationContext
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = IntentCompat.getParcelableExtra(
                    intent,
                    Intent.EXTRA_INTENT,
                    Intent::class.java,
                )
                if (confirmIntent != null) {
                    runCatching {
                        confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        appContext.startActivity(confirmIntent)
                        AppUpdateChecker.onUserPromptDispatched(appContext)
                    }.onFailure { error ->
                        Log.w("BitChord", "Failed to launch update installer prompt: ${error.message}")
                        AppUpdateChecker.onInstallFailed(
                            appContext,
                            error.message ?: "Couldn’t open system installer",
                        )
                    }
                } else {
                    AppUpdateChecker.onInstallFailed(appContext, "System installer returned no confirmation screen")
                }
            }
            PackageInstaller.STATUS_SUCCESS -> AppUpdateChecker.onInstallSucceeded(appContext)
            PackageInstaller.STATUS_FAILURE_ABORTED -> AppUpdateChecker.onInstallAborted(appContext)
            else -> {
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    ?.takeIf { it.isNotBlank() }
                    ?: "Update failed (status $status)"
                AppUpdateChecker.onInstallFailed(appContext, message)
            }
        }
    }
}

/**
 * Deletes any remaining cached update APKs immediately once Android finishes
 * replacing the package, covering both in-app and external upgrades.
 */
class UpdateReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        val appContext = context.applicationContext
        AppUpdateChecker.installerScope.launch {
            try {
                AppUpdateChecker.onInstallSucceeded(appContext)
            } finally {
                pending.finish()
            }
        }
    }
}
