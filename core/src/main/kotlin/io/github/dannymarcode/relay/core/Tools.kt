package io.github.dannymarcode.relay.core

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The two native programs shipped with the app. */
class Tools(private val ffmpeg: String, private val probe: String) {

    fun probe(url: String, scan: Boolean = false): MediaInfo {
        val command = if (scan) listOf(probe, "--scan", url) else listOf(probe, url)
        val process = ProcessBuilder(command).start()
        val errors = LastLines(process)
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (process.waitFor() != 0) {
            throw MediaException("This file couldn't be opened. It may be damaged, or not a video.", Exception(errors.text()))
        }
        return MediaInfo.parse(output)
    }

    /** Pulls a text subtitle track out as WebVTT, the format cast devices understand. */
    fun extractSubtitles(url: String, streamIndex: Int, output: File) {
        val partial = File(output.path + ".part")
        val job = start(Commands.textSubtitles(url, streamIndex, partial.path))
        val finished = job.process.waitFor(5, TimeUnit.MINUTES)
        if (!finished) job.stop()
        if (!finished || job.process.exitValue() != 0 || !partial.renameTo(output)) {
            partial.delete()
            throw MediaException("Those subtitles couldn't be read.", Exception(job.errors()))
        }
    }

    fun start(arguments: List<String>): Job {
        val process = ProcessBuilder(listOf(ffmpeg) + arguments).start()
        process.outputStream.close()
        thread(isDaemon = true, name = "ffmpeg-out") { runCatching { process.inputStream.use { it.readBytes() } } }
        return Job(process, LastLines(process))
    }

    class Job(val process: Process, private val lastLines: LastLines) {
        fun errors() = lastLines.text()

        val exitCode: Int? get() = try {
            process.exitValue()
        } catch (_: IllegalThreadStateException) {
            null
        }

        fun stop() {
            process.destroyForcibly()
            runCatching { process.waitFor() }
        }
    }

    /** Drains stderr so the program never blocks on it, keeping the end for error reports. */
    class LastLines(process: Process) {
        private val lines = ArrayDeque<String>()
        private val reader = thread(isDaemon = true, name = "ffmpeg-err") {
            runCatching {
                process.errorStream.bufferedReader().forEachLine {
                    synchronized(lines) {
                        lines.addLast(it)
                        if (lines.size > 30) lines.removeFirst()
                    }
                }
            }
        }

        fun text(): String {
            reader.join(500)
            return synchronized(lines) { lines.joinToString("\n") }
        }
    }
}
