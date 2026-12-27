package com.music.bitchord.desktop

import com.music.bitchord.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The download queue's bookkeeping.
 *
 * The transfer itself is not exercised — that reaches the network and writes to the listener's own
 * Music folder — so these pin the part that decides what is queued, in what order, and what a
 * cancel does to it.
 */
class DesktopDownloadQueueTest {

    // Reject locally before the resolver can contact a real source.
    private fun song(id: String) = Song(
        videoId = id, title = "Track $id", artist = "Artist", thumbnailUrl = "", localPath = "local",
    )

    @AfterTest
    fun tearDown() {
        DesktopDownloadQueue.cancelAll()
    }

    @Test
    fun `a track is queued once however many times it is asked for`() {
        DesktopDownloadQueue.enqueue(song("a"))
        DesktopDownloadQueue.enqueue(song("a"))
        assertEquals(1, DesktopDownloadQueue.active.value.count { it.key == "a" })
    }

    @Test
    fun `the queue keeps the order it was asked in`() {
        listOf("a", "b", "c").forEach { DesktopDownloadQueue.enqueue(song(it)) }
        val order = DesktopDownloadQueue.active.value.values
            .sortedBy(DesktopDownloadItem::sequence)
            .map { it.song.videoId }
        assertEquals(listOf("a", "b", "c"), order.take(3))
    }

    @Test
    fun `a cancelled track leaves the manager rather than sitting in it`() {
        DesktopDownloadQueue.enqueue(song("gone"))
        assertTrue("gone" in DesktopDownloadQueue.active.value)
        DesktopDownloadQueue.cancel("gone")
        assertFalse("gone" in DesktopDownloadQueue.active.value)
    }

    @Test
    fun `cancel all empties the queue`() {
        listOf("a", "b", "c").forEach { DesktopDownloadQueue.enqueue(song(it)) }
        DesktopDownloadQueue.cancelAll()
        assertTrue(DesktopDownloadQueue.active.value.isEmpty())
    }

    @Test
    fun `a blank id is not something that can be downloaded`() {
        DesktopDownloadQueue.enqueue(song(""))
        assertFalse("" in DesktopDownloadQueue.active.value)
    }

    // Local tracks fail before any source is contacted or any file is opened.
    private suspend fun failedTracks(vararg ids: String): List<DesktopDownloadItem> {
        ids.forEach { DesktopDownloadQueue.enqueue(song(it).copy(localPath = "local")) }
        val rows = withTimeout(5000) {
            DesktopDownloadQueue.active.first { active ->
                ids.all { active[it]?.state is DesktopDownloadState.Failed }
            }
        }
        return ids.map(rows::getValue)
    }

    @Test
    fun `batch retry preserves request order and ignores cancelled and stale rows`() = runBlocking {
        val failed = failedTracks("first", "removed", "last")
        DesktopDownloadQueue.cancel("removed")
        DesktopDownloadQueue.retryFailed(failed.reversed())
        val retried = withTimeout(5000) {
            DesktopDownloadQueue.active.first { active ->
                listOf("first", "last").all { id ->
                    val row = active[id]
                    row != null && row.sequence > failed.last().sequence && row.state is DesktopDownloadState.Failed
                }
            }
        }
        assertFalse("removed" in retried)
        assertTrue(retried.getValue("first").sequence < retried.getValue("last").sequence)
        DesktopDownloadQueue.retryFailed(failed)
        assertEquals(retried, DesktopDownloadQueue.active.value)
    }

    @Test
    fun `batch retry skips tracks that had not failed when the button was shown`() = runBlocking {
        val (failed, queued, running) = failedTracks("failed", "queued", "running")
        DesktopDownloadQueue.retryFailed(listOf(
            failed,
            queued.copy(state = DesktopDownloadState.Queued),
            running.copy(state = DesktopDownloadState.Running(0.5f)),
        ))
        val active = DesktopDownloadQueue.active.value
        assertTrue(active.getValue("failed").sequence > running.sequence)
        assertEquals(queued, active["queued"])
        assertEquals(running, active["running"])
    }

    @Test
    fun `the summary line says what the queue is doing`() {
        assertEquals("Nothing downloading", summary(total = 0, failed = 0, busy = false))
        assertEquals("1 track", summary(total = 1, failed = 0, busy = true))
        assertEquals("4 tracks", summary(total = 4, failed = 0, busy = true))
        assertEquals("1 download failed", summary(total = 1, failed = 1, busy = false))
        assertEquals("3 downloads failed", summary(total = 3, failed = 3, busy = false))
        // Still going, so the count is what matters rather than the failures behind it.
        assertEquals("5 tracks", summary(total = 5, failed = 1, busy = true))
    }

    @Test
    fun `four transfers run at once, matching Android`() {
        assertEquals(4, DesktopDownloadQueue.WORKERS)
    }

    @Test
    fun `a second retry while queued cannot hide the pending download`() = runBlocking {
        val track = song("double-retry")
        // Observe the queued row synchronously, before the worker gets to claim it.
        val observer = launch(Dispatchers.Unconfined) {
            val before = DesktopDownloadQueue.active.first { track.videoId in it }.getValue(track.videoId)
            DesktopDownloadQueue.retry(track.videoId)
            val after = DesktopDownloadQueue.active.value[track.videoId]
            DesktopDownloadQueue.cancel(track.videoId)
            assertEquals(before, after)
        }
        DesktopDownloadQueue.enqueue(track)
        observer.join()
    }

    @Test
    fun `a cancelled transfer cannot fail its replacement`() = runBlocking {
        // A local track fails immediately without contacting a source or touching disk.
        val track = song("replace")
        val replacement = track.copy(title = "Replacement")
        withTimeout(5_000) {
            val observer = launch(Dispatchers.Unconfined) {
                DesktopDownloadQueue.active.first { it[track.videoId]?.state is DesktopDownloadState.Running }
                DesktopDownloadQueue.cancel(track.videoId)
                DesktopDownloadQueue.enqueue(replacement)
                val failed = DesktopDownloadQueue.active.first { it[track.videoId]?.state is DesktopDownloadState.Failed }
                assertEquals(replacement, failed.getValue(track.videoId).song)
            }
            DesktopDownloadQueue.enqueue(track)
            observer.join()
        }
    }
}
