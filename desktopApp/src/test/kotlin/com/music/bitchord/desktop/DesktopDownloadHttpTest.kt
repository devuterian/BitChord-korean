package com.music.bitchord.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.CookieJar
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class DesktopDownloadHttpTest {
    @Test
    fun `downloads never send the JVM cookie handler's cookies`() {
        assertEquals(CookieJar.NO_COOKIES, DesktopDownloadHttp.client.cookieJar)
    }

    @Test
    fun `download requests ask for raw bytes from the resume offset`() {
        val request = DesktopDownloadHttp.request("https://example.com/a.flac", "UA", mapOf("X-Stream" to "1"), rangeFrom = 10)

        assertEquals("bytes=10-", request.header("Range"))
        assertEquals("identity", request.header("Accept-Encoding"))
        assertEquals("1", request.header("X-Stream"))
        assertNull(request.header("Cookie"))
    }

    @Test
    fun `stream headers cannot change the encoding of a resumed download`() {
        val request = DesktopDownloadHttp.request(
            "https://example.com/a.flac", "UA", mapOf("accept-encoding" to "gzip"), rangeFrom = 10,
        )
        assertEquals("identity", request.header("Accept-Encoding"))
    }

    @Test
    fun `resume follows capped responses to the actual end of the file`() = partialServer { stream, file ->
        Files.writeString(file, "ab")
        val progress = mutableListOf<Long>()
        DesktopDownloadManager.saveDirect(stream, file) { downloaded, _ -> progress += downloaded }
        assertEquals("abcdef", Files.readString(file))
        assertEquals(6L, progress.last())
    }

    @Test
    fun `resume rejects the wrong offset before touching the partial file`() = partialServer(Reply.WRONG_START) { stream, file ->
        Files.writeString(file, "ab")
        assertFailsWith<IOException> {
            DesktopDownloadManager.saveDirect(stream, file) { _, _ -> }
        }
        assertEquals("ab", Files.readString(file))
    }

    @Test
    fun `a server ignoring Range replaces rather than appends to a partial file`() = partialServer(Reply.FULL) { stream, file ->
        Files.writeString(file, "old-data")
        DesktopDownloadManager.saveDirect(stream, file) { _, _ -> }
        assertEquals("abcdef", Files.readString(file))
    }

    @Test
    fun `an unknown total cannot certify a download as complete`() = partialServer(Reply.UNKNOWN) { stream, file ->
        Files.writeString(file, "ab")
        assertFailsWith<IOException> {
            DesktopDownloadManager.saveDirect(stream, file) { _, _ -> }
        }
        assertEquals("ab", Files.readString(file))
    }

    private enum class Reply { CAPPED, WRONG_START, FULL, UNKNOWN }

    private fun partialServer(reply: Reply = Reply.CAPPED, test: suspend (DesktopStream, Path) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val file = Files.createTempFile("bitchord-resume", ".part")
        server.createContext("/media") { exchange ->
            if (reply == Reply.FULL) {
                exchange.sendResponseHeaders(200, 6)
                exchange.responseBody.use { it.write("abcdef".toByteArray()) }
                return@createContext
            }
            val from = if (reply == Reply.WRONG_START) 0 else exchange.requestHeaders.getFirst("Range")
                ?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull() ?: 0
            if (from !in 0..5) {
                exchange.sendResponseHeaders(416, -1)
                exchange.close()
                return@createContext
            }
            val to = minOf(from + 1, 5)
            val bytes = "abcdef".substring(from, to + 1).toByteArray()
            val total = if (reply == Reply.UNKNOWN) "*" else "6"
            exchange.responseHeaders.add("Content-Range", "bytes $from-$to/$total")
            exchange.sendResponseHeaders(206, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            runBlocking { test(DesktopStream("http://127.0.0.1:${server.address.port}/media"), file) }
        } finally {
            server.stop(0)
            Files.deleteIfExists(file)
        }
    }
}
