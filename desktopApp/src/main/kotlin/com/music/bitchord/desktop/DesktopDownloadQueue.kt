package com.music.bitchord.desktop

import com.music.bitchord.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Where a track is between "not on this computer" and "on it". */
sealed interface DesktopDownloadState {

    /** Accepted, waiting for the one in front of it. */
    data object Queued : DesktopDownloadState

    /** [fraction] is 0f until the length is known, which is the first thing asked for. */
    data class Running(val fraction: Float) : DesktopDownloadState

    data class Failed(val reason: String) : DesktopDownloadState
}

/** One row of the downloads manager. */
data class DesktopDownloadItem(
    val song: Song,
    val state: DesktopDownloadState,
    /** The order it was asked for in, which is the order the queue reaches it in. */
    val sequence: Long,
)

/**
 * The download queue, and what came out of it.
 *
 * Android's `Downloads` split, kept: [active] is what is happening now and lives only in memory,
 * because a transfer interrupted by the process dying did not happen; what exists on disk is the
 * files themselves, which the library scan finds on its own.
 *
 * [WORKERS] run at once, each pulling from the same queue, so one slow track does not hold up the
 * rest and a release asked for as a whole arrives in the order it was asked for.
 */
object DesktopDownloadQueue {

    /** How many transfers run at once. Android's `DownloadService` uses the same number. */
    internal const val WORKERS = 4

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var sequence = 0L

    /** Asked for, not yet claimed by a worker. Insertion-ordered, which is queue order. */
    private val pending = LinkedHashMap<String, DesktopDownloadItem>()

    /** Keep the slot until cancellation finishes, so a retry cannot write the same file concurrently. */
    private val running = LinkedHashMap<String, Job>()

    private val _active = MutableStateFlow<Map<String, DesktopDownloadItem>>(emptyMap())

    /** Everything queued, running or just failed, keyed by videoId. */
    val active: StateFlow<Map<String, DesktopDownloadItem>> = _active

    private val _finished = MutableSharedFlow<Song>(extraBufferCapacity = 64)

    /** Tracks that reached disk, for the library to record. */
    val finished: SharedFlow<Song> = _finished

    /**
     * Adds [song] to the queue, unless it is already in it.
     *
     * A second tap on a track already queued or running is a no-op rather than a second transfer:
     * the row it would produce is the same row.
     */
    fun enqueue(song: Song) {
        val id = song.videoId
        if (id.isBlank()) return
        synchronized(lock) {
            val existing = _active.value[id]
            if (existing != null && existing.state !is DesktopDownloadState.Failed) return
            val item = DesktopDownloadItem(song, DesktopDownloadState.Queued, ++sequence)
            pending[id] = item
            _active.value = _active.value + (id to item)
            startPending()
        }
    }

    fun enqueueAll(songs: List<Song>) = songs.forEach(::enqueue)

    /** Cancel only this transfer, never the worker handling a subsequent request. */
    fun cancel(videoId: String) {
        val job = synchronized(lock) {
            pending.remove(videoId)
            val current = running[videoId]
            _active.value = _active.value - videoId
            current
        }
        job?.cancel()
    }

    fun cancelAll() = _active.value.keys.toList().forEach(::cancel)

    /** Drops the finished and failed rows, leaving whatever is still going. */
    fun clearFinished() = synchronized(lock) {
        _active.value = _active.value.filterValues { it.state !is DesktopDownloadState.Failed }
    }

    /** Puts a failed track back at the end of the queue. */
    fun retry(videoId: String) {
        val item = _active.value[videoId] ?: return
        retryFailed(listOf(item))
    }

    /** Retry only the failures shown when the button was pressed, in request order. */
    internal fun retryFailed(items: List<DesktopDownloadItem>) {
        synchronized(lock) {
            val current = _active.value
            val retries = items.filter { item ->
                item.state is DesktopDownloadState.Failed && current[item.song.videoId] == item
            }.sortedBy(DesktopDownloadItem::sequence).associate { item ->
                item.song.videoId to item.copy(state = DesktopDownloadState.Queued, sequence = ++sequence)
            }
            if (retries.isEmpty()) return
            pending.putAll(retries)
            _active.value = current + retries
            // A failed transfer may still be finishing. Its completion will start the retry.
            startPending()
        }
    }

    /** Called under the lock. Register each job before starting it, even when cancelled immediately. */
    private fun startPending() {
        while (running.size < WORKERS) {
            val item = pending.values.firstOrNull { it.song.videoId !in running } ?: return
            val id = item.song.videoId
            pending.remove(id)
            val job = scope.launch(start = CoroutineStart.LAZY) { transfer(item) }
            running[id] = job
            job.invokeOnCompletion {
                synchronized(lock) {
                    running.remove(id)
                    startPending()
                }
            }
            job.start()
        }
    }

    /** A late callback from a cancelled attempt must not change its replacement's row. */
    private fun publish(item: DesktopDownloadItem, state: DesktopDownloadState?): Boolean = synchronized(lock) {
        val id = item.song.videoId
        val current = _active.value
        if (current[id]?.sequence != item.sequence) return false
        _active.value = if (state == null) current - id else current + (id to item.copy(state = state))
        true
    }

    private suspend fun transfer(item: DesktopDownloadItem) {
        if (!publish(item, DesktopDownloadState.Running(0f))) return
        try {
            val saved = DesktopDownloadManager.download(item.song) { downloaded, total ->
                val fraction = if (total != null && total > 0L) {
                    (downloaded.toDouble() / total).toFloat().coerceIn(0f, 1f)
                } else {
                    0f
                }
                publish(item, DesktopDownloadState.Running(fraction))
            }.getOrThrow()
            if (publish(item, null)) _finished.emit(saved)
        } catch (cancelled: CancellationException) {
            publish(item, null)
            throw cancelled
        } catch (cause: Throwable) {
            val reason = cause.message?.takeIf(String::isNotBlank)
                ?: DesktopStrings["d_the_download_did_not_finish", "The download did not finish"]
            if (publish(item, DesktopDownloadState.Failed(reason))) {
                DesktopTrackLog.log("download failed for '${item.song.title}' — $reason")
            }
        }
    }
}
