package io.github.dannymarcode.relay.core

import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Produces video segments on demand for one playback.
 *
 * One FFmpeg run writes segments in order. When the TV asks for something the
 * run won't reach soon (a seek), it is stopped and a new one starts there. Runs
 * are kept only a little ahead of the TV by pausing the reads of the source
 * file, and segments already watched are deleted, so storage use stays small.
 */
class HlsSession(
    val plan: Plan,
    private val tools: Tools,
    private val directory: File,
    /** Gives the address a run should read the source from. Reads must go through [awaitDemand]. */
    private val sourceUrl: (run: Int) -> String,
) {
    private class Run(val id: Int, val first: Int, val directory: File, val job: Tools.Job) {
        /** Segments below this have been deleted. */
        var keptFrom = first

        /** The segment being written. Everything before it is finished. */
        var writing = first

        fun file(n: Int) = File(directory, "$n.ts")

        fun refresh() {
            while (file(writing + 1).exists()) writing++
        }

        fun isReady(n: Int): Boolean {
            if (n < keptFrom) return false
            refresh()
            return n < writing || n == writing && job.exitCode == 0 && file(n).exists()
        }

        /** Whether waiting on this run will give segment [n] sooner than starting over. */
        fun willReach(n: Int): Boolean =
            isReady(n) || n >= writing && n <= writing + PATIENCE && job.exitCode == null
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var run: Run? = null
    private var runCount = 0
    private var wanted = 0
    private var latestRequest = 0
    private var closed = false

    @Volatile
    var quality = Quality.FULL_HD
        private set

    @Volatile
    var lastError: String? = null
        private set

    val playlist: String = Playlist.render(plan.segments)

    /**
     * Gets the first segments ready before the TV is told to play. If the phone can't
     * convert at full quality fast enough to keep up, drops to a lighter setting.
     */
    fun prepare(first: Int, onQualityLowered: () -> Unit = {}) {
        await(first)
        val second = first + 1
        if (plan.mode != Mode.CONVERT || second >= plan.segments.size) return
        val begun = System.nanoTime()
        await(second)
        val elapsed = (System.nanoTime() - begun) / 1e9
        if (plan.segments[second].duration / elapsed < COMFORTABLE_SPEED && quality == Quality.FULL_HD) {
            quality = Quality.LIGHT
            onQualityLowered()
            lock.withLock { if (!closed) startRun(first) }
            await(first)
        }
    }

    private fun await(n: Int): File =
        segment(n) ?: throw MediaException("This video couldn't be prepared for the TV.", Exception(lastError ?: "no output"))

    /** Waits for segment [n]. Null if it can't be made, or a newer request made this one pointless. */
    fun segment(n: Int): File? = lock.withLock {
        if (n !in plan.segments.indices || closed) return null
        val request = ++latestRequest
        wanted = n
        var restarts = 0

        if (run?.willReach(n) != true) startRun(n)
        changed.signalAll()

        while (!closed) {
            val current = run ?: return null
            if (current.isReady(n)) {
                forgetWatched(current, n)
                return current.file(n)
            }
            val exit = current.job.exitCode
            if (exit != null) {
                lastError = current.job.errors()
                // A finished run without this segment means the file ended early.
                if (exit == 0 || restarts++ > 0) return null
                startRun(n)
            } else if (request != latestRequest && !current.willReach(n)) {
                return null
            }
            changed.awaitNanos(POLL_NANOS)
        }
        null
    }

    /** Called before each read of the source by run [id]. False means the run is over. */
    fun awaitDemand(id: Int): Boolean {
        lock.withLock {
            while (!closed) {
                val current = run
                if (current == null || current.id != id) return false
                current.refresh()
                if (current.writing <= wanted + AHEAD) return true
                changed.awaitNanos(POLL_NANOS)
            }
            return false
        }
    }

    fun close() = lock.withLock {
        closed = true
        endRun()
        directory.deleteRecursively()
        changed.signalAll()
    }

    private fun startRun(first: Int) {
        endRun()
        val id = ++runCount
        val target = File(directory, "run$id").apply { mkdirs() }
        val job = tools.start(Commands.segments(plan, sourceUrl(id), first, target.path, quality))
        run = Run(id, first, target, job)
    }

    private fun endRun() {
        run?.let {
            it.job.stop()
            it.directory.deleteRecursively()
        }
        run = null
    }

    private fun forgetWatched(run: Run, current: Int) {
        while (run.keptFrom < current - BEHIND) run.file(run.keptFrom++).delete()
    }

    private companion object {
        const val AHEAD = 8
        const val BEHIND = 8
        const val PATIENCE = 3
        const val COMFORTABLE_SPEED = 1.4
        const val POLL_NANOS = 50_000_000L
    }
}
