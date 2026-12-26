package io.github.dannymarcode.relay.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.CompletableFuture
import kotlin.math.abs

/**
 * Plays generated files the way a Chromecast would: over HTTP, in order, then
 * after seeks. Needs RELAY_FFMPEG and RELAY_PROBE; skipped without them.
 */
class EngineTest {
    private val ffmpeg = System.getenv("RELAY_FFMPEG").orEmpty()
    private val probe = System.getenv("RELAY_PROBE").orEmpty()
    private val work = File.createTempFile("relay", "").apply { delete(); mkdirs() }
    private val server = MediaServer()
    private var session: HlsSession? = null
    private lateinit var entry: MediaServer.Entry

    @Before fun toolsPresent() = assumeTrue(ffmpeg.isNotEmpty() && probe.isNotEmpty())

    @After fun tidy() {
        session?.close()
        server.close()
        work.deleteRecursively()
    }

    private class FileSource(private val file: File) : MediaSource {
        override val size = file.length()
        override fun open() = object : MediaSource.Reader {
            private val raf = RandomAccessFile(file, "r")
            override fun read(position: Long, buffer: ByteArray, length: Int): Int {
                raf.seek(position)
                return raf.read(buffer, 0, length)
            }
            override fun close() = raf.close()
        }
    }

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "${command.joinToString(" ")}\n$output" }
        return output
    }

    private fun sample(name: String, seconds: Int, video: String, vararg codecs: String): File {
        val file = File(work, name)
        run(
            ffmpeg, "-y", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc2=$video:d=$seconds",
            "-f", "lavfi", "-i", "sine=frequency=440:duration=$seconds", *codecs, file.path,
        )
        return file
    }

    private fun fetch(url: String, range: String? = null): Pair<Int, ByteArray> {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        range?.let { connection.setRequestProperty("Range", it) }
        val status = connection.responseCode
        return status to if (status < 300) connection.inputStream.use { it.readBytes() } else ByteArray(0)
    }

    private class Times(val start: Double, val end: Double)

    /** First and last timestamp per stream type in a segment, minus the muxer's fixed 1.4 s. */
    private fun times(segment: ByteArray): Map<String, Times> {
        val file = File(work, "check.ts").apply { writeBytes(segment) }
        val ffprobe = File(ffmpeg).resolveSibling("ffprobe").path
        return run(ffprobe, "-v", "error", "-show_entries", "packet=codec_type,pts_time", "-of", "csv=p=0", file.path)
            .lines().map { it.split(',') }.filter { it.size >= 2 && it[1].toDoubleOrNull() != null }
            .groupBy({ it[0] }, { it[1].toDouble() - 1.4 })
            .mapValues { (_, t) -> Times(t.min(), t.max()) }
    }

    private fun checkPlayback(file: File, expected: Mode, plan: (MediaInfo) -> Plan) {
        entry = server.publish(FileSource(file))
        val made = plan(Tools(ffmpeg, probe).probe(entry.sourceUrl()))
        assertEquals(expected, made.mode)
        val active = HlsSession(made, Tools(ffmpeg, probe), File(work, "hls"), sourceUrl = entry::sourceUrl)
        session = active
        entry.serveSession(active)

        val base = entry.playlistUrl("127.0.0.1")
        val playlist = String(fetch(base).second)
        assertTrue(playlist.trim().endsWith("#EXT-X-ENDLIST"))
        assertEquals(made.segments.size, playlist.lines().count { it.endsWith(".ts") })

        val last = made.segments.lastIndex
        // Straight through, back to the start, jump to the end, then the middle.
        for (n in (0..last) + 0 + last + last / 2) {
            val (status, body) = fetch(base.replace("index.m3u8", "$n.ts"))
            assertEquals("segment $n: ${active.lastError}", 200, status)
            val times = times(body)
            val want = made.segments[n]
            for (kind in listOf("video", "audio")) {
                val got = times[kind] ?: error("segment $n has no $kind")
                assertTrue("$kind $n starts ${got.start}, wanted ${want.start}", abs(got.start - want.start) < 0.15)
                assertTrue("$kind $n ends ${got.end}", abs(got.end - want.start - want.duration) < 0.2)
            }
        }
    }

    private fun simplePlan(name: String) = { info: MediaInfo -> Planner.plan(info, name, DeviceProfile()) }

    @Test fun repackagesMkv() {
        val file = sample(
            "a.mkv", 30, "s=640x360:r=24", "-c:v", "libx264", "-preset", "ultrafast", "-bf", "3", "-b_strategy", "0",
            "-g", "50", "-c:a", "ac3", "-ac", "6",
        )
        checkPlayback(file, Mode.REPACKAGE, simplePlan(file.name))
    }

    @Test fun repackagesMp4WithSurround() {
        val file = sample(
            "a.mp4", 30, "s=640x360:r=25", "-c:v", "libx264", "-preset", "veryfast", "-g", "60", "-c:a", "ac3", "-ac", "6",
        )
        checkPlayback(file, Mode.REPACKAGE, simplePlan(file.name))
    }

    @Test fun repackagesTransportStreamAfterScan() {
        val file = sample(
            "a.ts", 30, "s=640x360:r=25", "-c:v", "libx264", "-preset", "veryfast", "-g", "60", "-c:a", "mp2",
            "-output_ts_offset", "1000",
        )
        checkPlayback(file, Mode.REPACKAGE) { info ->
            assertTrue(Planner.needsScan(info, DeviceProfile()))
            simplePlan(file.name)(Tools(ffmpeg, probe).probe(entry.sourceUrl(), scan = true))
        }
    }

    @Test fun convertsHevc() {
        val file = sample(
            "h.mkv", 22, "s=640x360:r=24", "-c:v", "libx265", "-preset", "ultrafast", "-x265-params", "log-level=none",
            "-pix_fmt", "yuv420p10le", "-c:a", "flac",
        )
        checkPlayback(file, Mode.CONVERT, simplePlan(file.name))
    }

    @Test fun convertsOldAvi() {
        val file = sample("a.avi", 22, "s=720x576:r=25", "-c:v", "mpeg4", "-c:a", "libmp3lame")
        checkPlayback(file, Mode.CONVERT, simplePlan(file.name))
    }

    @Test fun convertsFullHd60() {
        val file = sample(
            "s.mkv", 13, "s=1920x1080:r=60", "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "libopus",
        )
        checkPlayback(file, Mode.CONVERT, simplePlan(file.name))
    }

    /** Some TVs keep asking for the old place for a moment after a jump. Both requests must be answered. */
    @Test fun jumpingDoesNotFailRequestsAlreadyWaiting() {
        val file = sample(
            "j.mkv", 80, "s=1280x720:r=24", "-c:v", "libx265", "-preset", "ultrafast", "-x265-params", "log-level=none", "-c:a", "ac3",
        )
        entry = server.publish(FileSource(file))
        val made = simplePlan(file.name)(Tools(ffmpeg, probe).probe(entry.sourceUrl()))
        val active = HlsSession(made, Tools(ffmpeg, probe), File(work, "hls"), sourceUrl = entry::sourceUrl)
        session = active
        entry.serveSession(active)
        val url = { n: Int -> entry.playlistUrl("127.0.0.1").replace("index.m3u8", "$n.ts") }
        active.prepare(0)

        val near = CompletableFuture.supplyAsync { fetch(url(3)).first }
        Thread.sleep(50)
        val far = CompletableFuture.supplyAsync { fetch(url(15)).first }
        assertEquals(200, near.get())
        assertEquals(200, far.get())

        assertTrue(active.prepareJump(9))
        val begun = System.nanoTime()
        assertEquals(200, fetch(url(9)).first)
        assertTrue("a prepared jump should be instant", System.nanoTime() - begun < 500_000_000)

        val alike = active.similarity(entry.sourceUrl())!!
        assertTrue("similarity $alike", alike > 0.9)

        // Someone who hangs up shouldn't be waited for.
        assertEquals(null, active.segment(18) { true })
    }

    @Test fun servesPlainMp4WithRanges() {
        val file = sample("p.mp4", 5, "s=320x240:r=25", "-c:v", "libx264", "-c:a", "aac", "-ac", "2")
        entry = server.publish(FileSource(file))
        val plan = simplePlan(file.name)(Tools(ffmpeg, probe).probe(entry.sourceUrl()))
        assertEquals(Mode.DIRECT, plan.mode)
        entry.serveDirect(plan.contentType)
        val url = entry.directUrl("127.0.0.1")
        assertTrue(fetch(url).second.contentEquals(file.readBytes()))
        val (status, part) = fetch(url, "bytes=100-199")
        assertEquals(206, status)
        assertTrue(part.contentEquals(file.readBytes().copyOfRange(100, 200)))
        assertEquals(404, fetch(url.replace("/video", "/other")).first)
        entry.withdraw()
        assertEquals(404, fetch(url).first)
    }

    @Test fun extractsTextSubtitles() {
        val srt = File(work, "s.srt").apply { writeText("1\n00:00:02,000 --> 00:00:04,000\nHello there\n") }
        val file = File(work, "sub.mkv")
        run(
            ffmpeg, "-y", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc2=s=320x240:r=25:d=6", "-i", srt.path,
            "-c:v", "libx264", "-c:s", "srt", "-metadata:s:s:0", "language=eng", file.path,
        )
        entry = server.publish(FileSource(file))
        val tools = Tools(ffmpeg, probe)
        val track = tools.probe(entry.sourceUrl()).subtitles.single()
        assertTrue(track.isText)
        assertEquals("eng", track.language)
        val vtt = File(work, "s.vtt")
        tools.extractSubtitles(entry.sourceUrl(), track.index, vtt)
        assertTrue(vtt.readText().startsWith("WEBVTT"))
        assertTrue("00:02.000 --> 00:04.000" in vtt.readText())
    }
}
