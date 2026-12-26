package io.github.dannymarcode.relay

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.dannymarcode.relay.core.AudioTrack
import io.github.dannymarcode.relay.core.DeviceProfile
import io.github.dannymarcode.relay.core.HlsSession
import io.github.dannymarcode.relay.core.MediaInfo
import io.github.dannymarcode.relay.core.MediaServer
import io.github.dannymarcode.relay.core.Mode
import io.github.dannymarcode.relay.core.Planner
import io.github.dannymarcode.relay.core.SubtitleTrack
import io.github.dannymarcode.relay.core.Tools
import io.github.dannymarcode.relay.core.VideoTrack
import io.github.dannymarcode.relay.ui.PlayerPage
import io.github.dannymarcode.relay.ui.RelayActions
import io.github.dannymarcode.relay.ui.RelayTheme
import io.github.dannymarcode.relay.ui.SelectionDetails
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Runs the shipped native programs on a real Android system, reading files the way the app does. */
@RunWith(AndroidJUnit4::class)
class OnDeviceTest {
    @get:Rule val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val native = context.applicationInfo.nativeLibraryDir
    private val tools = Tools("$native/libffmpeg.so", "$native/librelayprobe.so")

    private fun play(asset: String, expected: Mode) {
        val file = File(context.cacheDir, asset)
        instrumentation.context.assets.open(asset).use { input -> file.outputStream().use { input.copyTo(it) } }
        val server = MediaServer()
        val entry = server.publish(ContentSource(context, Uri.fromFile(file)))
        val info = tools.probe(entry.sourceUrl())
        val plan = Planner.plan(info, asset, DeviceProfile())
        assertEquals(expected, plan.mode)
        val session = HlsSession(plan, tools, File(context.cacheDir, "test"), entry::sourceUrl)
        entry.serveSession(session)
        try {
            session.prepare(0)
            for (n in plan.segments.indices + 0) {
                val url = entry.playlistUrl("127.0.0.1").replace("index.m3u8", "$n.ts")
                val connection = URL(url).openConnection() as HttpURLConnection
                assertEquals("segment $n: ${session.lastError}", 200, connection.responseCode)
                val body = connection.inputStream.readBytes()
                assertTrue(body.size > 10_000 && body.size % 188 == 0 && body[0] == 0x47.toByte())
                File(context.getExternalFilesDir(null), "$asset.$n.ts").writeBytes(body)
            }
        } finally {
            session.close()
            server.close()
        }
    }

    @Test fun repackagesMkv() = play("h264_ac3.mkv", Mode.REPACKAGE)
    @Test fun convertsHevc() = play("hevc_dts.mkv", Mode.CONVERT)
    @Test fun convertsAv1() = play("av1_opus.mkv", Mode.CONVERT)

    private val info = MediaInfo(
        "matroska,webm", 6960.0, VideoTrack(0, "h264", 100, 41, 1920, 804, "yuv420p", 23.976, false, false, 0),
        listOf(AudioTrack(1, "ac3", 0, 6, 48000, true, "eng", ""), AudioTrack(2, "aac", 1, 2, 48000, false, "jpn", "")),
        listOf(SubtitleTrack(3, "subrip", true, false, false, "eng", "")), emptyList(),
    )
    private val video = Video(Uri.EMPTY, "Harbour Lights (2024) 1080p.mkv", 4_310_000_000)

    private fun screenshot(name: String) {
        compose.waitForIdle()
        val picture = compose.onRoot().captureToImage().asAndroidBitmap()
        File(context.getExternalFilesDir(null), "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun showsPlayer() {
        val now = NowPlaying(
            video, info, Tracks(info.audio[0], Subtitles.Embedded(info.subtitles[0])), Phase.PLAYING,
            mode = Mode.REPACKAGE, positionMs = 2_520_000, durationMs = 6_960_000,
        )
        compose.setContent { RelayTheme { PlayerPage(now, PlayerState(device = "Living Room TV", now = now, volume = 0.5f), RelayActions()) {} } }
        screenshot("player")
    }

    @Test fun showsDetails() {
        val selection = Selection(video, info, Mode.REPACKAGE, Tracks(info.audio[0]), resumeAtMs = 2_520_000)
        compose.setContent {
            RelayTheme { androidx.compose.material3.Surface { SelectionDetails(selection, "Living Room TV", RelayActions()) } }
        }
        screenshot("details")
    }
}
