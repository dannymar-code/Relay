package io.github.dannymarcode.relay.core

import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Produces video segments on demand for one playback.
 *
 * An FFmpeg run writes segments in order. When something is wanted that no run
 * will reach soon (a jump), a new run starts there. A run that the TV is still
 * waiting on is kept until it delivers: stopping it early would fail that request,
 * and a TV that retries would then have the two places fighting over one run.
 *
 * Runs are kept only a little ahead of the TV by pausing the reads of the source
 * file, and segments already watched are deleted, so storage use stays small.
 */
class HlsSession(
    val plan: Plan,
    private val tools: Tools,
    private val directory: File,
    private val log: ActivityLog = ActivityLog(),
    /** Gives the address a run should read the source from. Reads must go through [awaitDemand]. */
    private val sourceUrl: (run: Int) -> String,
) {
    private class Run(val id: Int, val first: Int, val quality: Quality, val directory: File, val job: Tools.Job) {
        /** Segments below this have been deleted. */
        var keptFrom = first

        /** The segment being written. Everything before it is finished. */
        var writing = first

        /** The furthest segment asked for. */
        var wanted = first

        /** Requests waiting for this run right now. */
        var waiting = 0

        val begun = System.nanoTime()
        var paused = 0L

        fun file(n: Int) = File(directory, "$n.ts")

        fun refresh() {
            while (file(writing + 1).exists()) writing++
        }

        fun isReady(n: Int): Boolean {
            if (n < keptFrom) return false
            refresh()
            // Android may clear temporary files when storage runs low, so make sure it's still there.
            return (n < writing || n == writing && job.exitCode == 0) && file(n).exists()
        }

        /** Whether waiting on this run will give segment [n] sooner than starting over. */
        fun willReach(n: Int): Boolean =
            isReady(n) || n >= writing && n <= writing + PATIENCE && job.exitCode == null
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val runs = mutableListOf<Run>()
    private var runCount = 0
    private var closed = false

    /** The run getting ready for a jump that the TV hasn't been told about yet. */
    private var ahead: Run? = null

    @Volatile
    var quality = Quality.FULL_HD
        private set

    @Volatile
    var lastError: String? = null
        private set

    val playlist: String = Playlist.render(plan.segments, plan.fragmented)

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
        val speed = plan.segments[second].duration / elapsed
        log.add("converts at %.1fx".format(speed))
        // Someone who picked 1080p themselves gets 1080p.
        if (speed < COMFORTABLE_SPEED && quality == Quality.FULL_HD && plan.settings.maxHeight != 1080) {
            quality = Quality.LIGHT
            onQualityLowered()
            lock.withLock {
                runs.toList().forEach(::end)
                if (!closed) start(first)
            }
            await(first)
        }
    }

    /**
     * Gets segment [n] ready for a jump, while the TV carries on with what it has.
     * False if a newer jump took over.
     */
    fun prepareJump(n: Int): Boolean {
        lock.withLock {
            if (closed) return false
            ahead?.takeIf { !it.willReach(n) && it.waiting == 0 }?.let(::end)
            ahead = runs.firstOrNull { it.willReach(n) } ?: start(n)
        }
        return segment(n) != null
    }

    private fun await(n: Int): File =
        segment(n) ?: throw MediaException("This video couldn't be prepared for the TV.", Exception(lastError ?: "no output"))

    /**
     * Waits for segment [n]. Null if it can't be made, or [hasLeft] says that whoever
     * asked has stopped waiting.
     */
    fun segment(n: Int, hasLeft: () -> Boolean = { false }): File? = lock.withLock {
        if (n !in plan.segments.indices || closed) return null
        val begun = System.nanoTime()
        var restarts = 0
        var run = runs.firstOrNull { it.willReach(n) } ?: start(n)
        run.wanted = n
        run.waiting++
        changed.signalAll()

        try {
            while (!closed && run in runs) {
                if (run.isReady(n)) {
                    val waited = (System.nanoTime() - begun) / 1e9
                    if (waited > 1) log.add("part $n ready after %.1f s".format(waited))
                    forgetWatched(run, n)
                    if (run === ahead) ahead = null
                    // This is where the TV is now, so other runs are finished with.
                    runs.filter { it !== run && it !== ahead && it.waiting == 0 }.forEach(::end)
                    return run.file(n)
                }
                val exit = run.job.exitCode
                if (exit != null) {
                    lastError = run.job.errors()
                    log.add("converter stopped with $exit at part ${run.writing}: ${lastError?.takeLast(200)}")
                    // A finished run without this segment means the file ended early.
                    if (exit == 0 || restarts++ > 0) return null
                    run.waiting--
                    end(run)
                    run = start(n)
                    run.waiting++
                } else if (hasLeft()) {
                    log.add("TV stopped waiting for part $n after %.1f s".format((System.nanoTime() - begun) / 1e9))
                    return null
                }
                changed.awaitNanos(POLL_NANOS)
            }
            null
        } finally {
            run.waiting--
        }
    }

    /**
     * Segment [n] as fragmented MP4, split into the header that every segment shares and the
     * media itself. Null in the same cases as [segment].
     */
    fun fragment(n: Int, hasLeft: () -> Boolean = { false }): Fragment? {
        // Taken while holding the lock, as the segment could be deleted at any time after.
        val copy = File(directory, "fragment-$n-${System.nanoTime()}.ts")
        val made = File(copy.path + ".mp4")
        try {
            lock.withLock {
                val source = segment(n, hasLeft) ?: return null
                source.copyTo(copy)
            }
            if (!tools.fragment(plan, copy, made)) {
                log.add("couldn't wrap part $n")
                return null
            }
            return Fragment.split(made.readBytes())
        } finally {
            copy.delete()
            made.delete()
        }
    }

    /** The header is the same wherever it comes from, so use whichever segment is on hand. */
    fun header(): ByteArray? {
        header?.let { return it }
        val n = lock.withLock { runs.onEach { it.refresh() }.lastOrNull { it.writing > it.keptFrom }?.let { it.writing - 1 } } ?: 0
        return fragment(n)?.header?.also { header = it }
    }

    @Volatile private var header: ByteArray? = null

    /** Called before each read of the source by run [id]. False means the run is over. */
    fun awaitDemand(id: Int): Boolean = lock.withLock {
        val begun = System.nanoTime()
        while (!closed) {
            val run = runs.firstOrNull { it.id == id } ?: return false
            run.refresh()
            val jump = ahead
            val limit = when {
                // Give a jump the phone's full attention, unless the TV needs this too.
                jump != null && jump !== run -> if (run.waiting > 0) run.wanted else -1
                else -> run.wanted + AHEAD
            }
            if (run.writing <= limit) {
                run.paused += System.nanoTime() - begun
                return true
            }
            changed.awaitNanos(POLL_NANOS)
        }
        false
    }

    /** Seconds of video produced per second of work, or null if it's too early to say. */
    fun speed(): Double? = lock.withLock {
        val run = runs.lastOrNull() ?: return null
        run.refresh()
        val made = plan.segments.subList(run.first, run.writing).sumOf { it.duration }
        val worked = (System.nanoTime() - run.begun - run.paused) / 1e9
        if (made < 8 || worked <= 0) null else made / worked
    }

    /** Average bits per second of the segments on hand. */
    fun bitrate(): Long? = lock.withLock {
        val run = runs.lastOrNull() ?: return null
        run.refresh()
        val made = run.keptFrom until run.writing
        val seconds = made.sumOf { plan.segments[it].duration }
        if (seconds <= 0) null else (made.sumOf { run.file(it).length() } * 8 / seconds).toLong()
    }

    /** Compares a converted segment with the original. Takes a few seconds. */
    fun similarity(url: String): Double? {
        val copy = File(directory, "sample.ts")
        val (index, quality) = lock.withLock {
            val run = runs.onEach { it.refresh() }.lastOrNull { it.writing > it.keptFrom } ?: return null
            val index = run.writing - 1
            run.file(index).copyTo(copy, overwrite = true)
            index to run.quality
        }
        return try {
            tools.similarity(plan, url, index, copy, quality)
        } finally {
            copy.delete()
        }
    }

    fun close() = lock.withLock {
        closed = true
        runs.toList().forEach(::end)
        directory.deleteRecursively()
        changed.signalAll()
    }

    private fun start(first: Int): Run {
        // Two at once is all a phone should be asked to do. Drop unneeded ones, then the oldest.
        runs.filter { it.waiting == 0 && it !== ahead }.forEach(::end)
        while (runs.size > 1) end(runs.first())
        val id = ++runCount
        val target = File(directory, "run$id").apply { mkdirs() }
        log.add("starting at part $first (${plan.segments[first].start.toInt()} s)")
        val job = tools.start(Commands.segments(plan, sourceUrl(id), first, target.path, quality))
        return Run(id, first, quality, target, job).also { runs += it }
    }

    private fun end(run: Run) {
        runs -= run
        if (ahead === run) ahead = null
        run.job.stop()
        run.directory.deleteRecursively()
        changed.signalAll()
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
