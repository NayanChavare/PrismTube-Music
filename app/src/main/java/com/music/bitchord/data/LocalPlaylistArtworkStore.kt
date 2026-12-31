package com.music.bitchord.data

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Local-only custom cover art storage for offline and on-device playlists
 * (`local:offline:<id>` excluding Liked, and `local:playlist:<id>`). Never
 * syncs anything to YouTube Music.
 */
object LocalPlaylistArtworkStore {
    private const val PREF_NAME = "bitchord_local_playlist_art"
    private const val KEY_MAP = "covers_json"
    private const val DIR_NAME = "local_playlist_covers"
    private const val MAX_OUTPUT_PX = 1024

    private val lock = Any()
    private lateinit var prefs: SharedPreferences
    private lateinit var coverDir: File

    private val _covers = MutableStateFlow<Map<String, String>>(emptyMap())
    val covers: StateFlow<Map<String, String>> = _covers.asStateFlow()

    fun init(context: Context) {
        val appContext = context.applicationContext
        prefs = appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        coverDir = File(appContext.filesDir, DIR_NAME).apply { mkdirs() }
        synchronized(lock) {
            _covers.value = loadLocked()
        }
    }

    fun isEligible(browseId: String?): Boolean {
        if (browseId.isNullOrBlank()) return false
        if (browseId == OfflinePlaylists.PREFIX + OfflinePlaylists.LIKED_ID) return false
        return browseId.startsWith(OfflinePlaylists.PREFIX) || browseId.startsWith("local:playlist:")
    }

    fun coverFor(browseId: String?): String? {
        if (browseId.isNullOrBlank()) return null
        return _covers.value[browseId]
    }

    fun saveBitmap(context: Context, browseId: String, bitmap: Bitmap): String? {
        if (!isEligible(browseId)) return null
        ensureInit(context)
        val normalized = centerCropAndScale(bitmap, MAX_OUTPUT_PX)
        return try {
            writePngLocked(browseId, normalized)
        } finally {
            if (normalized !== bitmap && !normalized.isRecycled) {
                normalized.recycle()
            }
        }
    }

    fun saveImageUri(context: Context, browseId: String, sourceUri: Uri): String? {
        if (!isEligible(browseId)) return null
        ensureInit(context)
        val decoded = decodeUri(context, sourceUri) ?: return null
        return try {
            saveBitmap(context, browseId, decoded)
        } finally {
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    fun remove(browseId: String?) {
        if (browseId.isNullOrBlank() || !this::prefs.isInitialized) return
        synchronized(lock) {
            val file = fileFor(browseId)
            if (file.exists()) try { file.delete() } catch (_: Throwable) {}
            if (browseId !in _covers.value) return
            val next = _covers.value.toMutableMap().apply { remove(browseId) }
            _covers.value = next
            persistLocked(next)
        }
    }

    private fun ensureInit(context: Context) {
        if (!this::prefs.isInitialized) init(context)
    }

    private fun writePngLocked(browseId: String, bitmap: Bitmap): String? = synchronized(lock) {
        coverDir.mkdirs()
        val dest = fileFor(browseId)
        val tmp = File(coverDir, dest.name + ".tmp")
        val ok = runCatching {
            FileOutputStream(tmp).use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.flush()
            }
            if (dest.exists()) dest.delete()
            check(tmp.renameTo(dest))
        }.isSuccess
        if (!ok) {
            try { tmp.delete() } catch (_: Throwable) {}
            return null
        }
        val uriString = Uri.fromFile(dest).toString() + "?v=" + System.currentTimeMillis()
        val next = _covers.value + (browseId to uriString)
        _covers.value = next
        persistLocked(next)
        uriString
    }

    private fun fileFor(browseId: String): File {
        val safeName = browseId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(coverDir, "$safeName.png")
    }

    private fun loadLocked(): Map<String, String> {
        val raw = prefs.getString(KEY_MAP, null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            buildMap {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = obj.optString(key).takeIf { it.isNotBlank() } ?: continue
                    val path = Uri.parse(value).path ?: continue
                    if (File(path).exists()) put(key, value)
                }
            }
        }.getOrElse { emptyMap() }
    }

    private fun persistLocked(map: Map<String, String>) {
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        prefs.edit().putString(KEY_MAP, obj.toString()).apply()
    }

    private fun decodeUri(context: Context, uri: Uri): Bitmap? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width
                val h = info.size.height
                val minDim = minOf(w, h)
                if (minDim > MAX_OUTPUT_PX) {
                    val scale = MAX_OUTPUT_PX.toFloat() / minDim
                    decoder.setTargetSize(
                        (w * scale).toInt().coerceAtLeast(1),
                        (h * scale).toInt().coerceAtLeast(1),
                    )
                }
            }
        } else {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream)
            }
        }
    }.getOrNull()

    private fun centerCropAndScale(source: Bitmap, targetPx: Int): Bitmap {
        val size = minOf(source.width, source.height).coerceAtLeast(1)
        val left = (source.width - size) / 2
        val top = (source.height - size) / 2
        val out = Bitmap.createBitmap(targetPx, targetPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val srcRect = Rect(left, top, left + size, top + size)
        val dstRect = Rect(0, 0, targetPx, targetPx)
        canvas.drawBitmap(source, srcRect, dstRect, null)
        return out
    }
}
