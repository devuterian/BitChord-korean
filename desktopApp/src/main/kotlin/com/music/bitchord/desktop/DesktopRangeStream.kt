package com.music.bitchord.desktop

import com.music.bitchord.data.innertube.StreamResolver
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Reads a remote file in bounded windows rather than as one open-ended request. */
internal class DesktopRangeStream(
    private val url: String,
    private val headers: Map<String, String> = emptyMap(),
    private val windowBytes: Int = DEFAULT_WINDOW,
) {

    /** Total length in bytes, or -1 until the first response has stated one. */
    var length: Long = -1L
        private set

    private var position = 0L
    private var window = ByteArray(0)

    /** Where [window] starts in the file; -1 when nothing is held. */
    private var windowStart = -1L

    /** Where the next read will come from. */
    fun position(): Long = position

    fun seek(offset: Long) {
        position = offset.coerceAtLeast(0)
    }

    /**
     * Fills up to [count] bytes at the current position, returning how many — or -1 at the end of
     * the file.
     */
    fun read(into: ByteArray, count: Int): Int {
        if (count <= 0) return 0
        if (length >= 0 && position >= length) return -1
        if (!holds(position) && !fetchWindowFor(position)) return -1
        val offset = (position - windowStart).toInt()
        val available = window.size - offset
        if (available <= 0) return -1
        val taken = minOf(count, available)
        System.arraycopy(window, offset, into, 0, taken)
        position += taken
        return taken
    }

    private fun holds(at: Long): Boolean =
        windowStart >= 0 && at >= windowStart && at < windowStart + window.size

    /** Fetches the window containing [at]. */
    private fun fetchWindowFor(at: Long): Boolean {
        // Servers may cap a response below our window size. Aligning down would then keep
        // requesting the same short prefix, even after a seek beyond it.
        val start = at
        val end = start + windowBytes - 1
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(20))
            .header("Range", "bytes=$start-$end")
            .header("Accept", "*/*")
            // Anything else would arrive compressed and the byte offsets the caller is counting in
            // would stop meaning anything.
            .header("Accept-Encoding", "identity")
        headers.forEach { (name, value) ->
            if (!name.equals("Range", true) && !name.equals("Accept-Encoding", true)) {
                runCatching { request.header(name, value) }
            }
        }

        val response = runCatching {
            client.send(request.GET().build(), HttpResponse.BodyHandlers.ofByteArray())
        }.getOrNull() ?: return false
        if (response.statusCode() !in 200..299) {
            // A URL cleared before playback has been refused mid-track: tell the resolver, as the
            // phone's ChunkedDataSource does, so it forgets it and benches the client that minted it.
            StreamResolver.onPlaybackRefused(url, response.statusCode())
            return false
        }

        val body = response.body()
        if (response.statusCode() == 206) {
            val stated = response.headers().firstValue("content-range").orElse(null) ?: return false
            val range = DesktopContentRange.parse(stated) ?: return false
            if (at !in range.first..range.last || range.size != body.size.toLong()) return false
            // A '*' total says nothing about where the file ends, even on a short response.
            val total = range.total ?: length
            if (total >= 0 && range.last >= total) return false
            windowStart = range.first
            length = total
        } else {
            windowStart = 0
            length = body.size.toLong()
        }
        window = body
        return holds(at)
    }

    private companion object {
        /** Comfortably inside what Google will serve. */
        const val DEFAULT_WINDOW = 512 * 1024

        val client: HttpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build()
    }
}

/** An inclusive byte range, shared by windowed playback and resumable downloads. */
internal data class DesktopContentRange(val first: Long, val last: Long, val total: Long?) {
    val size: Long get() = last - first + 1

    companion object {
        private val pattern = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)

        fun parse(header: String): DesktopContentRange? {
            val match = pattern.matchEntire(header.trim()) ?: return null
            val (start, end, length) = match.destructured
            val first = start.toLongOrNull() ?: return null
            val last = end.toLongOrNull() ?: return null
            val total = if (length == "*") null else length.toLongOrNull() ?: return null
            if (last < first || last >= (total ?: Long.MAX_VALUE)) return null
            return DesktopContentRange(first, last, total)
        }
    }
}
