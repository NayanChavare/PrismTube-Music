package com.music.bitchord.data.innertube

import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Synthesizes an in-memory MPEG-DASH `type="dynamic"` manifest (`live-dash:///<videoId>.mpd`)
 * from YouTube `TV_DASH` / `adaptiveFormats` live streams when a client omits `hlsManifestUrl`
 * and `dashManifestUrl` (such as signed-in `TVHTML5`).
 */
object LiveDashProtocol {
    private const val TAG = "MorpheSpoof"
    private const val URI_PREFIX = "live-dash:///"
    private const val MAX_REMEMBERED = 32
    private const val DEFAULT_SEGMENT_DURATION_MS = 5_000L
    private const val PROBE_READ_BYTES = 32_768L

    private val manifests = ConcurrentHashMap<String, ByteArray>()

    private val prober by lazy {
        Http.client.newBuilder()
            .callTimeout(6L, TimeUnit.SECONDS)
            .build()
    }

    private val isoUtc: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)

    data class Registration(
        val manifestUri: String,
        val loudnessDb: Double?,
    )

    fun uriFor(videoId: String): String = "$URI_PREFIX$videoId.mpd"

    fun isLiveDashUri(uri: String): Boolean = uri.startsWith(URI_PREFIX)

    fun manifestBytesForUri(uri: String): ByteArray? {
        if (!isLiveDashUri(uri)) return null
        val key = uri.substringBefore('?').substringBefore('#')
        return manifests[key]
    }

    fun forget(videoId: String) {
        manifests.remove(uriFor(videoId))
    }

    fun clearAll() {
        manifests.clear()
    }

    /**
     * Probes YouTube's live edge (`X-Head-Seqnum`, `X-Head-Time-Ms`) using [formats], verifies that
     * `&sq=<anchor>` segment downloads return HTTP 200 with readable bytes, and registers a dynamic
     * DASH MPD under `live-dash:///<videoId>.mpd`.
     */
    fun probeAndRegister(
        videoId: String,
        clientName: String,
        formats: List<MorpheStreamResolver.MorpheFormat>,
        headers: Map<String, String>,
    ): Registration? {
        val audioGroup = selectAudioContainerGroup(formats)
        val videoGroup = selectVideoContainerGroup(formats)
        val primary = audioGroup.maxByOrNull { it.bitrate } ?: videoGroup.maxByOrNull { it.bitrate } ?: return null
        val probeBase = stripSeqParams(primary.url)

        val headProbe = probeLiveHead(probeBase, headers)
        if (headProbe == null || headProbe.headSeq == null) {
            TrackLog.w(
                TAG,
                "live $clientName $videoId head probe missing X-Head-Seqnum (code=${headProbe?.code})",
                about = videoId,
            )
            return null
        }

        val anchorSeq = (headProbe.headSeq - 3L).coerceAtLeast(0L)
        val segCheck = verifySegmentReadable(probeBase, anchorSeq, headers)
            ?: verifySegmentReadable(probeBase, (headProbe.headSeq - 1L).coerceAtLeast(0L), headers)
        if (segCheck == null) {
            TrackLog.w(TAG, "live $clientName $videoId sq=$anchorSeq probe failed", about = videoId)
            return null
        }

        val usedAnchor = segCheck.seq
        val effectiveHeadSeq = maxOf(headProbe.headSeq, segCheck.headSeq ?: headProbe.headSeq)
        val effectiveHeadTimeMs = segCheck.headTimeMs ?: headProbe.headTimeMs
        val segDurMs = resolveSegmentDurationMs(primary)
        val parsedStartMs = extractMp4SegmentStartMs(segCheck.prefix)
        val ptoMs = parsedStartMs
            ?: effectiveHeadTimeMs?.let { (it - (effectiveHeadSeq - usedAnchor + 1L) * segDurMs).coerceAtLeast(0L) }
            ?: (usedAnchor * segDurMs)

        val nowMs = System.currentTimeMillis()
        val headOffsetSegs = (effectiveHeadSeq - usedAnchor + 1L).coerceAtLeast(1L)
        val availabilityStartMs = nowMs - headOffsetSegs * segDurMs
        val dvrDepthSec = (primary.maxDvrDurationSec.takeIf { it > 0 } ?: 300).coerceIn(60, 1800)

        val xml = buildDynamicMpd(
            audioFormats = audioGroup,
            videoFormats = videoGroup,
            segDurMs = segDurMs,
            startNumber = usedAnchor,
            presentationTimeOffsetMs = ptoMs,
            availabilityStartTimeMs = availabilityStartMs,
            timeShiftBufferDepthSec = dvrDepthSec,
        )

        val uri = uriFor(videoId)
        if (manifests.size >= MAX_REMEMBERED) manifests.clear()
        manifests[uri] = xml.toByteArray(Charsets.UTF_8)

        TrackLog.d(
            TAG,
            "live DASH MPD ready for $videoId via $clientName (sq=$usedAnchor/$effectiveHeadSeq, dur=${segDurMs}ms, pto=${ptoMs}ms, mp4Pto=${parsedStartMs != null}, v=${videoGroup.size}, a=${audioGroup.size})",
            about = videoId,
        )
        val loudness = audioGroup.firstNotNullOfOrNull { it.loudnessDb } ?: formats.firstNotNullOfOrNull { it.loudnessDb }
        return Registration(manifestUri = uri, loudnessDb = loudness)
    }

    internal fun buildDynamicMpd(
        audioFormats: List<MorpheStreamResolver.MorpheFormat>,
        videoFormats: List<MorpheStreamResolver.MorpheFormat>,
        segDurMs: Long,
        startNumber: Long,
        presentationTimeOffsetMs: Long,
        availabilityStartTimeMs: Long,
        timeShiftBufferDepthSec: Int = 300,
    ): String {
        val ast = isoUtc.format(Instant.ofEpochMilli(availabilityStartTimeMs))
        return buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\"\n")
            append("     type=\"dynamic\"\n")
            append("     profiles=\"urn:mpeg:dash:profile:isoff-live:2011\"\n")
            append("     availabilityStartTime=\"").append(ast).append("\"\n")
            append("     minBufferTime=\"PT2S\"\n")
            append("     timeShiftBufferDepth=\"PT").append(timeShiftBufferDepthSec).append("S\"\n")
            append("     suggestedPresentationDelay=\"PT10S\">\n")
            append("  <Period id=\"0\" start=\"PT0S\">\n")
            var setId = 0
            if (audioFormats.isNotEmpty()) {
                val baseMime = audioFormats.first().mimeType.substringBefore(';').trim()
                append("    <AdaptationSet id=\"").append(setId++).append("\" mimeType=\"")
                    .append(xmlEscape(baseMime)).append("\" contentType=\"audio\" subsegmentAlignment=\"true\">\n")
                for (fmt in audioFormats.distinctBy { it.itag }) {
                    val codecs = extractCodecs(fmt.mimeType)
                    append("      <Representation id=\"").append(fmt.itag)
                        .append("\" bandwidth=\"").append(fmt.bitrate.coerceAtLeast(1))
                        .append("\"")
                    if (!codecs.isNullOrBlank()) {
                        append(" codecs=\"").append(xmlEscape(codecs)).append("\"")
                    }
                    append(">\n")
                    appendSegmentTemplate(
                        baseUrl = stripSeqParams(fmt.url),
                        segDurMs = segDurMs,
                        startNumber = startNumber,
                        ptoMs = presentationTimeOffsetMs,
                    )
                    append("      </Representation>\n")
                }
                append("    </AdaptationSet>\n")
            }
            if (videoFormats.isNotEmpty()) {
                val baseMime = videoFormats.first().mimeType.substringBefore(';').trim()
                append("    <AdaptationSet id=\"").append(setId).append("\" mimeType=\"")
                    .append(xmlEscape(baseMime)).append("\" contentType=\"video\" subsegmentAlignment=\"true\">\n")
                for (fmt in videoFormats.distinctBy { it.itag }.sortedBy { it.height }) {
                    val codecs = extractCodecs(fmt.mimeType)
                    append("      <Representation id=\"").append(fmt.itag)
                        .append("\" bandwidth=\"").append(fmt.bitrate.coerceAtLeast(1))
                        .append("\"")
                    if (fmt.width > 0) append(" width=\"").append(fmt.width).append("\"")
                    if (fmt.height > 0) append(" height=\"").append(fmt.height).append("\"")
                    if (!codecs.isNullOrBlank()) {
                        append(" codecs=\"").append(xmlEscape(codecs)).append("\"")
                    }
                    append(">\n")
                    appendSegmentTemplate(
                        baseUrl = stripSeqParams(fmt.url),
                        segDurMs = segDurMs,
                        startNumber = startNumber,
                        ptoMs = presentationTimeOffsetMs,
                    )
                    append("      </Representation>\n")
                }
                append("    </AdaptationSet>\n")
            }
            append("  </Period>\n")
            append("</MPD>\n")
        }
    }

    private fun StringBuilder.appendSegmentTemplate(
        baseUrl: String,
        segDurMs: Long,
        startNumber: Long,
        ptoMs: Long,
    ) {
        val sep = if ('?' in baseUrl) "&amp;" else "?"
        val media = "${xmlEscape(baseUrl)}${sep}sq=\$Number$"
        append("        <SegmentTemplate timescale=\"1000\" duration=\"").append(segDurMs)
            .append("\" startNumber=\"").append(startNumber)
            .append("\" presentationTimeOffset=\"").append(ptoMs)
            .append("\" media=\"").append(media).append("\"/>\n")
    }

    private data class HeadProbe(val code: Int, val headSeq: Long?, val headTimeMs: Long?)
    private data class SegmentCheck(val seq: Long, val headSeq: Long?, val headTimeMs: Long?, val prefix: ByteArray)

    private fun probeLiveHead(baseUrl: String, headers: Map<String, String>): HeadProbe? {
        val candidates = listOf(appendParam(baseUrl, "headm", "4"), baseUrl)
        var lastCode = -1
        for (url in candidates) {
            val req = Request.Builder().url(url).apply {
                headers.forEach { (k, v) -> header(k, v) }
            }.build()
            try {
                prober.newCall(req).execute().use { resp ->
                    lastCode = resp.code
                    val headSeq = resp.header("X-Head-Seqnum")?.toLongOrNull()
                    val headTimeMs = resp.header("X-Head-Time-Ms")?.toLongOrNull()
                    if (headSeq != null) {
                        return HeadProbe(resp.code, headSeq, headTimeMs)
                    }
                }
            } catch (_: Throwable) {}
        }
        return if (lastCode >= 0) HeadProbe(lastCode, null, null) else null
    }

    private fun verifySegmentReadable(
        baseUrl: String,
        seq: Long,
        headers: Map<String, String>,
    ): SegmentCheck? {
        val url = appendParam(baseUrl, "sq", seq.toString())
        val req = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        return runCatching {
            prober.newCall(req).execute().use { resp ->
                if (resp.code !in 200..299) return@use null
                val src = resp.body.source()
                src.request(PROBE_READ_BYTES)
                val count = minOf(src.buffer.size, PROBE_READ_BYTES)
                if (count <= 0L) return@use null
                val prefix = src.buffer.clone().readByteArray(count)
                SegmentCheck(
                    seq = seq,
                    headSeq = resp.header("X-Head-Seqnum")?.toLongOrNull(),
                    headTimeMs = resp.header("X-Head-Time-Ms")?.toLongOrNull(),
                    prefix = prefix,
                )
            }
        }.getOrNull()
    }

    private fun selectAudioContainerGroup(formats: List<MorpheStreamResolver.MorpheFormat>): List<MorpheStreamResolver.MorpheFormat> {
        val audio = formats.filter { it.isAudio }
        if (audio.isEmpty()) return emptyList()
        val preferred = audio.filter { !it.isDubbedAudio }.ifEmpty { audio }
        val mp4 = preferred.filter { it.mimeType.startsWith("audio/mp4", ignoreCase = true) }
        if (mp4.isNotEmpty()) return mp4
        return preferred.filter { it.mimeType.startsWith("audio/webm", ignoreCase = true) }
            .ifEmpty { preferred.take(1) }
    }

    private fun selectVideoContainerGroup(formats: List<MorpheStreamResolver.MorpheFormat>): List<MorpheStreamResolver.MorpheFormat> {
        val video = formats.filter { it.isVideo && it.height > 0 }
        if (video.isEmpty()) return emptyList()
        val mp4Avc = video.filter {
            it.mimeType.startsWith("video/mp4", ignoreCase = true) &&
                it.mimeType.contains("avc1", ignoreCase = true)
        }
        val chosen = when {
            mp4Avc.isNotEmpty() -> mp4Avc
            else -> video.filter { it.mimeType.startsWith("video/mp4", ignoreCase = true) }
                .ifEmpty { video.filter { it.mimeType.startsWith("video/webm", ignoreCase = true) } }
                .ifEmpty { video }
        }
        return chosen.groupBy { it.height }
            .values
            .map { group -> group.maxBy { it.bitrate } }
            .filter { it.height <= 1080 }
            .ifEmpty { chosen.distinctBy { it.height }.take(2) }
    }

    private fun resolveSegmentDurationMs(format: MorpheStreamResolver.MorpheFormat): Long {
        if (format.targetDurationSec > 0) return format.targetDurationSec * 1000L
        val durParam = format.url.toHttpUrlOrNull()?.queryParameter("dur")?.toDoubleOrNull()
        if (durParam != null && durParam > 0.0) return (durParam * 1000.0).toLong().coerceAtLeast(1_000L)
        return DEFAULT_SEGMENT_DURATION_MS
    }

    private fun stripSeqParams(url: String): String {
        if ("sq=" !in url && "headm=" !in url) return url
        val parsed = url.toHttpUrlOrNull() ?: return url
        return parsed.newBuilder()
            .removeAllQueryParameters("sq")
            .removeAllQueryParameters("headm")
            .build()
            .toString()
    }

    private fun appendParam(url: String, key: String, value: String): String {
        val sep = if ('?' in url) '&' else '?'
        return "$url$sep$key=$value"
    }

    private fun extractCodecs(mimeType: String): String? {
        val match = CODEC_REGEX.find(mimeType) ?: return null
        return match.groupValues[1].trim().ifBlank { null }
    }

    private fun xmlEscape(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    /**
     * Parses `mdhd.timescale` (under `moov/trak/mdia/mdhd`) and `tfdt.baseMediaDecodeTime`
     * (under `moof/traf/tfdt`) from an initialized fMP4 live segment, returning the segment start
     * timestamp in milliseconds or `null` if not found / non-MP4.
     */
    internal fun extractMp4SegmentStartMs(bytes: ByteArray): Long? {
        if (bytes.size < 16) return null
        var timescale: Long? = null
        var decodeTime: Long? = null

        scanBoxes(bytes, 0, bytes.size) { type, contentStart, contentEnd ->
            when (type) {
                "moov" -> scanBoxes(bytes, contentStart, contentEnd) { t2, s2, e2 ->
                    if (t2 == "trak" && timescale == null) {
                        scanBoxes(bytes, s2, e2) { t3, s3, e3 ->
                            if (t3 == "mdia" && timescale == null) {
                                scanBoxes(bytes, s3, e3) { t4, s4, e4 ->
                                    if (t4 == "mdhd" && timescale == null) {
                                        timescale = parseMdhdTimescale(bytes, s4, e4)
                                    }
                                }
                            }
                        }
                    }
                }
                "moof" -> scanBoxes(bytes, contentStart, contentEnd) { t2, s2, e2 ->
                    if (t2 == "traf" && decodeTime == null) {
                        scanBoxes(bytes, s2, e2) { t3, s3, e3 ->
                            if (t3 == "tfdt" && decodeTime == null) {
                                decodeTime = parseTfdtDecodeTime(bytes, s3, e3)
                            }
                        }
                    }
                }
            }
        }

        val ts = timescale ?: return null
        val dt = decodeTime ?: return null
        if (ts <= 0L || dt < 0L) return null
        return ((dt.toDouble() * 1000.0) / ts.toDouble()).toLong()
    }

    private inline fun scanBoxes(
        bytes: ByteArray,
        start: Int,
        end: Int,
        onBox: (type: String, contentStart: Int, contentEnd: Int) -> Unit,
    ) {
        var pos = start
        while (pos + 8 <= end) {
            val size32 = readU32(bytes, pos)
            val type = String(bytes, pos + 4, 4, Charsets.ISO_8859_1)
            val headerSize: Int
            val totalSize: Long
            when (size32) {
                1L -> {
                    if (pos + 16 > end) return
                    headerSize = 16
                    totalSize = readU64(bytes, pos + 8)
                }
                0L -> {
                    headerSize = 8
                    totalSize = (end - pos).toLong()
                }
                else -> {
                    headerSize = 8
                    totalSize = size32
                }
            }
            if (totalSize < headerSize) return
            val boxEnd = minOf(end.toLong(), pos.toLong() + totalSize).toInt()
            onBox(type, pos + headerSize, boxEnd)
            if (boxEnd <= pos) return
            pos = boxEnd
        }
    }

    private fun parseMdhdTimescale(bytes: ByteArray, start: Int, end: Int): Long? {
        if (start + 4 > end) return null
        val version = bytes[start].toInt() and 0xFF
        val offset = when (version) {
            0 -> start + 4 + 8
            1 -> start + 4 + 16
            else -> return null
        }
        if (offset + 4 > end) return null
        return readU32(bytes, offset).takeIf { it > 0L }
    }

    private fun parseTfdtDecodeTime(bytes: ByteArray, start: Int, end: Int): Long? {
        if (start + 4 > end) return null
        val version = bytes[start].toInt() and 0xFF
        val valStart = start + 4
        return when (version) {
            0 -> if (valStart + 4 <= end) readU32(bytes, valStart) else null
            1 -> if (valStart + 8 <= end) readU64(bytes, valStart) else null
            else -> null
        }
    }

    private fun readU32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFF) shl 24) or
            ((b[o + 1].toLong() and 0xFF) shl 16) or
            ((b[o + 2].toLong() and 0xFF) shl 8) or
            (b[o + 3].toLong() and 0xFF)

    private fun readU64(b: ByteArray, o: Int): Long =
        (readU32(b, o) shl 32) or readU32(b, o + 4)

    private val CODEC_REGEX = Regex("""codecs\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
}
