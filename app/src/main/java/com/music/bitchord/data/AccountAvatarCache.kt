package com.music.bitchord.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Persistent on-disk cache for signed-in Google/YouTube Music profile photos.
 *
 * Stored under `filesDir/account_avatars` rather than Coil's evictable HTTP
 * cache so the user's avatar renders instantaneously from local disk on cold
 * start and is only re-fetched when the remote URL changes.
 */
object AccountAvatarCache {

    private const val TAG = "BitChord"
    private const val DIR_NAME = "account_avatars"
    private const val MAX_AVATAR_BYTES = 5L * 1024L * 1024L

    @Volatile
    private var rootDir: File? = null

    private val urlMemory = ConcurrentHashMap<String, String>()

    fun init(context: Context) {
        if (rootDir != null) return
        rootDir = File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }
    }

    internal fun initForTesting(dir: File) {
        urlMemory.clear()
        rootDir = dir.apply { mkdirs() }
    }

    /** Returns a `file://` URI for the cached avatar of [accountId]/[profileId], or null. */
    fun cachedUri(accountId: String, profileId: String): String? {
        val file = imageFile(accountId, profileId) ?: return null
        return file.takeIf { it.isFile && it.length() > 0L }?.toURI()?.toString()
    }

    /** Returns the remote URL last cached for [accountId]/[profileId], or null. */
    fun cachedRemoteUrl(accountId: String, profileId: String): String? {
        val key = filePrefix(accountId, profileId)
        urlMemory[key]?.let { return it }
        val file = urlFile(accountId, profileId) ?: return null
        if (!file.isFile) return null
        return runCatching { file.readText(Charsets.UTF_8).trim().ifBlank { null } }
            .getOrNull()
            ?.also {
                if (urlMemory.size >= 32 && !urlMemory.containsKey(key)) urlMemory.clear()
                urlMemory[key] = it
            }
    }

    /**
     * Ensures [remoteUrl] is saved locally for [accountId]/[profileId].
     * Returns the `file://` URI if cached (existing or freshly fetched), or null on failure.
     */
    suspend fun ensureCached(accountId: String, profileId: String, remoteUrl: String?): String? {
        val normalizedUrl = remoteUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (normalizedUrl.startsWith("file:")) return normalizedUrl
        val img = imageFile(accountId, profileId) ?: return null
        val meta = urlFile(accountId, profileId) ?: return null
        val key = filePrefix(accountId, profileId)

        if (img.isFile && img.length() > 0L && cachedRemoteUrl(accountId, profileId) == normalizedUrl) {
            return img.toURI().toString()
        }

        return withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder().url(normalizedUrl).build()
                Http.client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        Log.w(TAG, "avatar fetch failed (${response.code})")
                        return@withContext img.takeIf { it.isFile && it.length() > 0L }?.toURI()?.toString()
                    }
                    val body = response.body
                    val contentLength = body.contentLength()
                    if (contentLength > MAX_AVATAR_BYTES) {
                        Log.w(TAG, "avatar rejected: too large ($contentLength bytes)")
                        return@withContext img.takeIf { it.isFile && it.length() > 0L }?.toURI()?.toString()
                    }
                    val bytes = body.bytes()
                    if (bytes.isEmpty() || bytes.size > MAX_AVATAR_BYTES) {
                        return@withContext img.takeIf { it.isFile && it.length() > 0L }?.toURI()?.toString()
                    }
                    val dir = img.parentFile?.apply { mkdirs() } ?: return@withContext null
                    val tmp = File(dir, "${img.name}.tmp")
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(img)) {
                        img.writeBytes(bytes)
                        tmp.delete()
                    }
                    meta.writeText(normalizedUrl, Charsets.UTF_8)
                    urlMemory[key] = normalizedUrl
                    img.toURI().toString()
                }
            }.onFailure {
                Log.w(TAG, "avatar cache write failed: ${it.message}")
            }.getOrNull() ?: img.takeIf { it.isFile && it.length() > 0L }?.toURI()?.toString()
        }
    }

    /** Removes all cached avatar files belonging to [accountId]. */
    fun clearAccount(accountId: String) {
        val dir = rootDir ?: return
        val prefix = "${hash(accountId)}_"
        urlMemory.keys.removeAll { it.startsWith(prefix) }
        dir.listFiles { file -> file.name.startsWith(prefix) }?.forEach { file ->
            try { file.delete() } catch (_: Throwable) {}
        }
    }

    private fun imageFile(accountId: String, profileId: String): File? =
        rootDir?.let { File(it, "${filePrefix(accountId, profileId)}.img") }

    private fun urlFile(accountId: String, profileId: String): File? =
        rootDir?.let { File(it, "${filePrefix(accountId, profileId)}.url") }

    private fun filePrefix(accountId: String, profileId: String): String =
        "${hash(accountId)}_${hash(profileId)}"

    private fun hash(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
        .take(16)
}
