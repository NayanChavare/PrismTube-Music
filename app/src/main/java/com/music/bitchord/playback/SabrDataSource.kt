package com.music.bitchord.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.music.bitchord.data.innertube.LiveDashProtocol
import com.music.bitchord.data.innertube.SabrProtocol
import java.io.IOException

/**
 * Media3 [DataSource] that serves Morphe `sabr://` UMP streams and synthesized `live-dash:///`
 * MPD manifests seamlessly alongside ordinary HTTP/file streams via [httpUpstream].
 */
@UnstableApi
class SabrDataSource(
    private val httpUpstream: DataSource,
) : DataSource {

    private var activeHandle: SabrProtocol.StreamHandle? = null
    private var activeManifest: ByteArray? = null
    private var activeUri: Uri? = null
    private var position = 0L
    private var bytesRemaining = 0L
    private var openedHttp = false

    override fun addTransferListener(transferListener: TransferListener) {
        httpUpstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val uriString = dataSpec.uri.toString()
        val manifestBytes = LiveDashProtocol.manifestBytesForUri(uriString)
        if (manifestBytes != null) {
            activeManifest = manifestBytes
            activeUri = dataSpec.uri
            position = dataSpec.position.coerceIn(0L, manifestBytes.size.toLong())
            val available = (manifestBytes.size.toLong() - position).coerceAtLeast(0L)
            bytesRemaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                available
            } else {
                minOf(available, dataSpec.length)
            }
            return bytesRemaining
        }
        val handle = SabrProtocol.handleForUri(uriString)
        if (handle == null) {
            openedHttp = true
            activeUri = dataSpec.uri
            return httpUpstream.open(dataSpec)
        }

        activeHandle = handle
        activeUri = dataSpec.uri
        position = dataSpec.position
        val total = handle.format.contentLength
        val available = if (total > 0L) (total - position).coerceAtLeast(0L) else C.LENGTH_UNSET.toLong()
        bytesRemaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
            available
        } else if (available == C.LENGTH_UNSET.toLong()) {
            dataSpec.length
        } else {
            minOf(available, dataSpec.length)
        }
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (openedHttp) return httpUpstream.read(buffer, offset, length)
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val manifest = activeManifest
        if (manifest != null) {
            val wanted = minOf(length.toLong(), bytesRemaining).toInt()
            if (wanted <= 0) return C.RESULT_END_OF_INPUT
            System.arraycopy(manifest, position.toInt(), buffer, offset, wanted)
            position += wanted
            bytesRemaining -= wanted
            return wanted
        }
        val handle = activeHandle ?: return C.RESULT_END_OF_INPUT

        val wanted = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            minOf(length.toLong(), bytesRemaining).toInt()
        }
        val read = try {
            handle.readRange(position, wanted, buffer, offset)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("SABR stream read error", e)
        }
        if (read < 0) return C.RESULT_END_OF_INPUT
        position += read
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining -= read
        }
        return read
    }

    override fun getUri(): Uri? = if (openedHttp) httpUpstream.uri else activeUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (openedHttp) httpUpstream.responseHeaders else emptyMap()

    override fun close() {
        activeUri = null
        activeHandle?.closeStream()
        activeHandle = null
        activeManifest = null
        if (openedHttp) {
            openedHttp = false
            httpUpstream.close()
        }
    }

    class Factory(
        private val httpFactory: DataSource.Factory,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = SabrDataSource(httpFactory.createDataSource())
    }
}
