package com.hentaipark.hentai_park

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class VideoTimestampChapter(
    val timeMs: Long,
    val title: String,
)

private val TIMESTAMP_TOKEN_REGEX = Regex(
    """(?:^|[\s(\[【（,，;；\-—·|])((?:\d{1,2}:)?\d{1,2}:\d{2})(?=[\s)\]】）,，;；\-—·:|]|$)""",
)

private val CLOCK_LINE_TRIM_CHARS = charArrayOf('-', '–', '—', ':', '：', '|', '·', ' ')

internal fun parseVideoTimestamps(text: String, durationMs: Long): List<VideoTimestampChapter> {
    if (text.isBlank()) return emptyList()
    val found = LinkedHashMap<Long, VideoTimestampChapter>()
    for (rawLine in text.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty()) continue
        val match = TIMESTAMP_TOKEN_REGEX.find(line) ?: continue
        val tokenGroup = match.groups[1] ?: continue
        val timeMs = parseClockParts(tokenGroup.value) ?: continue
        if (durationMs > 0L && timeMs > durationMs) continue
        if (found.containsKey(timeMs)) continue
        val before = line.substring(0, tokenGroup.range.first).trim { it.isWhitespace() || it in CLOCK_LINE_TRIM_CHARS }
        val after = line.substring(tokenGroup.range.last + 1).trim { it.isWhitespace() || it in CLOCK_LINE_TRIM_CHARS }
        val title = when {
            after.isNotEmpty() && before.isNotEmpty() -> "$before $after"
            after.isNotEmpty() -> after
            before.isNotEmpty() -> before
            else -> formatVideoClock(timeMs)
        }
        found[timeMs] = VideoTimestampChapter(timeMs = timeMs, title = title)
    }
    return found.values.sortedBy { it.timeMs }
}

private fun parseClockParts(token: String): Long? {
    val parts = token.split(':')
    return when (parts.size) {
        2 -> {
            val mm = parts[0].toLongOrNull() ?: return null
            val ss = parts[1].toLongOrNull() ?: return null
            if (mm < 0L || ss !in 0L..59L) return null
            (mm * 60L + ss) * 1000L
        }
        3 -> {
            val hh = parts[0].toLongOrNull() ?: return null
            val mm = parts[1].toLongOrNull() ?: return null
            val ss = parts[2].toLongOrNull() ?: return null
            if (hh < 0L || mm !in 0L..59L || ss !in 0L..59L) return null
            ((hh * 3600L) + (mm * 60L) + ss) * 1000L
        }
        else -> null
    }
}

internal fun parseClockInput(raw: String): Long? {
    val cleaned = raw.trim()
    if (cleaned.isEmpty()) return null
    if (cleaned.all { it.isDigit() }) {
        val seconds = cleaned.toLongOrNull() ?: return null
        return if (seconds >= 0L) seconds * 1000L else null
    }
    return parseClockParts(cleaned)
}

internal fun findActiveChapter(
    chapters: List<VideoTimestampChapter>,
    positionMs: Long,
): VideoTimestampChapter? {
    if (chapters.isEmpty()) return null
    return chapters.lastOrNull { it.timeMs <= positionMs }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class SeekThumbnailExtractor(
    private val mediaUri: String,
) {
    private enum class Mode { UNINITIALIZED, DIRECT, HLS_SEGMENTS, UNSUPPORTED }

    private data class HlsSegment(
        val startMs: Long,
        val endMs: Long,
        val uri: String,
    )

    private val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private val cache = LruCache<Long, Bitmap>(24)

    @Volatile
    private var closed = false
    private var mode = Mode.UNINITIALIZED
    private var retriever: MediaMetadataRetriever? = null
    private var segments: List<HlsSegment> = emptyList()
    private var consecutiveFailures = 0

    private fun bucketStepFor(durationMs: Long): Long {
        if (durationMs <= 0L) return 2000L
        return (durationMs / 120L).coerceIn(1000L, 5000L)
    }

    private fun quantize(timeMs: Long, durationMs: Long): Long {
        val step = bucketStepFor(durationMs)
        val clamped = if (durationMs > 0L) timeMs.coerceIn(0L, durationMs) else timeMs.coerceAtLeast(0L)
        return (clamped / step) * step
    }

    fun cachedOrNearest(timeMs: Long, durationMs: Long): Bitmap? {
        if (closed) return null
        val step = bucketStepFor(durationMs)
        val bucket = quantize(timeMs, durationMs)
        cache.get(bucket)?.let { return it }
        val maxDistance = step * 3L
        var bestKey: Long? = null
        var bestDistance = Long.MAX_VALUE
        val snap = cache.snapshot()
        for (key in snap.keys) {
            val d = abs(key - bucket)
            if (d <= maxDistance && d < bestDistance) {
                bestDistance = d
                bestKey = key
            }
        }
        return bestKey?.let { snap[it] }
    }

    suspend fun frameAt(timeMs: Long, durationMs: Long): Bitmap? {
        if (closed) return null
        val bucket = quantize(timeMs, durationMs)
        cache.get(bucket)?.let { return it }
        return withContext(dispatcher) {
            if (closed) return@withContext null
            cache.get(bucket)?.let { return@withContext it }
            try {
                ensureInitialized()
                if (closed || mode == Mode.UNSUPPORTED) return@withContext null
                val bitmap = when (mode) {
                    Mode.DIRECT -> extractDirect(bucket)
                    Mode.HLS_SEGMENTS -> extractFromHls(bucket)
                    else -> null
                }
                if (bitmap != null && !closed) {
                    consecutiveFailures = 0
                    cache.put(bucket, bitmap)
                    bitmap
                } else {
                    consecutiveFailures++
                    if (consecutiveFailures >= 3) {
                        mode = Mode.UNSUPPORTED
                    }
                    null
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                consecutiveFailures++
                if (consecutiveFailures >= 3) {
                    mode = Mode.UNSUPPORTED
                }
                null
            }
        }
    }

    fun close() {
        closed = true
        CoroutineScope(dispatcher).launch {
            runCatching { retriever?.release() }
            retriever = null
            segments = emptyList()
        }
    }

    private fun ensureInitialized() {
        if (mode != Mode.UNINITIALIZED || closed) return
        val parsed = runCatching { Uri.parse(mediaUri) }.getOrNull()
        val path = parsed?.path.orEmpty()
        val looksLikeHls = path.endsWith(".m3u8", ignoreCase = true)
        if (looksLikeHls) {
            val loaded = parseHlsSegments(mediaUri, depth = 0)
            if (!loaded.isNullOrEmpty()) {
                segments = loaded
                mode = Mode.HLS_SEGMENTS
            } else {
                mode = Mode.UNSUPPORTED
            }
            return
        }

        val r = MediaMetadataRetriever()
        val ok = runCatching {
            setSource(r, mediaUri)
        }.isSuccess
        if (ok) {
            retriever = r
            mode = Mode.DIRECT
            return
        }
        runCatching { r.release() }

        // Fallback: extensionless local proxy or remote URL that returns #EXTM3U
        val scheme = parsed?.scheme?.lowercase().orEmpty()
        if ((scheme == "http" || scheme == "https") && probeIsHls(mediaUri)) {
            val loaded = parseHlsSegments(mediaUri, depth = 0)
            if (!loaded.isNullOrEmpty()) {
                segments = loaded
                mode = Mode.HLS_SEGMENTS
                return
            }
        }
        mode = Mode.UNSUPPORTED
    }

    private fun setSource(r: MediaMetadataRetriever, targetUri: String) {
        val uri = Uri.parse(targetUri)
        if (uri.scheme == "file" && !uri.path.isNullOrEmpty()) {
            r.setDataSource(uri.path)
        } else {
            r.setDataSource(targetUri, emptyMap())
        }
    }

    private fun extractDirect(bucketMs: Long): Bitmap? {
        val r = retriever ?: return null
        return extractScaledFrame(r, bucketMs * 1000L)
    }

    private fun extractFromHls(bucketMs: Long): Bitmap? {
        if (segments.isEmpty()) return null
        val seg = findSegment(bucketMs) ?: return null
        val r = MediaMetadataRetriever()
        return try {
            setSource(r, seg.uri)
            val offsetUs = (bucketMs - seg.startMs).coerceAtLeast(0L) * 1000L
            extractScaledFrame(r, offsetUs) ?: extractScaledFrame(r, 0L)
        } finally {
            runCatching { r.release() }
        }
    }

    private fun findSegment(timeMs: Long): HlsSegment? {
        if (segments.isEmpty()) return null
        if (timeMs <= segments.first().startMs) return segments.first()
        if (timeMs >= segments.last().endMs) return segments.last()
        var low = 0
        var high = segments.lastIndex
        while (low <= high) {
            val mid = (low + high) ushr 1
            val seg = segments[mid]
            when {
                timeMs < seg.startMs -> high = mid - 1
                timeMs >= seg.endMs -> low = mid + 1
                else -> return seg
            }
        }
        return segments[low.coerceIn(segments.indices)]
    }

    private fun extractScaledFrame(r: MediaMetadataRetriever, timeUs: Long): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            return r.getScaledFrameAtTime(
                timeUs,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                320,
                180,
            )
        }
        val raw = r.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
        val w = raw.width
        val h = raw.height
        if (w <= 320 && h <= 180) return raw
        val scale = minOf(320f / w.coerceAtLeast(1), 180f / h.coerceAtLeast(1))
        val targetW = (w * scale).toInt().coerceAtLeast(1)
        val targetH = (h * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(raw, targetW, targetH, true)
        if (scaled !== raw) raw.recycle()
        return scaled
    }

    private fun probeIsHls(targetUrl: String): Boolean = runCatching {
        val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 3000
            readTimeout = 3000
            instanceFollowRedirects = true
        }
        try {
            val buf = ByteArray(512)
            val count = conn.inputStream.use { it.read(buf) }
            if (count <= 0) false
            else String(buf, 0, count, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U")
        } finally {
            conn.disconnect()
        }
    }.getOrDefault(false)

    private fun readTextFromUri(targetUri: String): String? = runCatching {
        val parsed = Uri.parse(targetUri)
        if (parsed.scheme == "file" && !parsed.path.isNullOrEmpty()) {
            File(parsed.path!!).readText(Charsets.UTF_8)
        } else {
            val conn = (URL(targetUri).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 4000
                instanceFollowRedirects = true
            }
            try {
                if (conn.responseCode !in 200..299) null
                else conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }
    }.getOrNull()

    private fun resolveUri(base: String, ref: String): String {
        return runCatching { URI(base).resolve(ref).toString() }.getOrElse { ref }
    }

    private fun parseHlsSegments(playlistUrl: String, depth: Int): List<HlsSegment>? {
        if (closed || depth > 2) return null
        val text = readTextFromUri(playlistUrl) ?: return null
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.none { it.startsWith("#EXTM3U") }) return null

        // If encrypted with anything other than NONE, skip thumbnail extraction gracefully.
        for (line in lines) {
            if (line.startsWith("#EXT-X-KEY:") && !line.contains("METHOD=NONE", ignoreCase = true)) {
                return null
            }
        }

        // Check for master playlist variants (#EXT-X-STREAM-INF)
        val variants = mutableListOf<Pair<Long, String>>()
        for (i in lines.indices) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val bw = Regex("""BANDWIDTH=(\d+)""").find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: Long.MAX_VALUE
                var j = i + 1
                while (j < lines.size && lines[j].startsWith("#")) j++
                if (j < lines.size) {
                    variants.add(bw to resolveUri(playlistUrl, lines[j]))
                }
            }
        }
        if (variants.isNotEmpty()) {
            val chosen = variants.minByOrNull { it.first } ?: variants.first()
            return parseHlsSegments(chosen.second, depth + 1)
        }

        val out = mutableListOf<HlsSegment>()
        var currentStartMs = 0L
        var pendingDurationMs = -1L
        for (line in lines) {
            when {
                line.startsWith("#EXTINF:") -> {
                    val secText = line.removePrefix("#EXTINF:").substringBefore(',').trim()
                    val sec = secText.toDoubleOrNull()
                    pendingDurationMs = if (sec != null && sec > 0.0) (sec * 1000.0).roundToLong() else -1L
                }
                line.startsWith("#") -> Unit
                pendingDurationMs > 0L -> {
                    val segUri = resolveUri(playlistUrl, line)
                    val endMs = currentStartMs + pendingDurationMs
                    out.add(HlsSegment(startMs = currentStartMs, endMs = endMs, uri = segUri))
                    currentStartMs = endMs
                    pendingDurationMs = -1L
                }
            }
        }
        return out
    }
}
