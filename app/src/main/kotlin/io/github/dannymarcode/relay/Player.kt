package io.github.dannymarcode.relay

import android.content.Context
import android.net.Uri
import android.util.Log
import io.github.dannymarcode.relay.core.DeviceProfile
import io.github.dannymarcode.relay.core.HlsSession
import io.github.dannymarcode.relay.core.MediaException
import io.github.dannymarcode.relay.core.MediaInfo
import io.github.dannymarcode.relay.core.MediaServer
import io.github.dannymarcode.relay.core.Mode
import io.github.dannymarcode.relay.core.Plan
import io.github.dannymarcode.relay.core.Planner
import io.github.dannymarcode.relay.core.Tools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.Charset
import java.util.concurrent.Executors

/**
 * Sends videos to the TV and keeps track of what it is doing.
 *
 * If the TV rejects a video, the next heavier way of sending it is tried
 * automatically: original file, then repackaged, then converted.
 * Everything here runs on the main thread unless it says otherwise.
 */
class Player(private val context: Context) {
    private val scope: CoroutineScope = MainScope()
    private val server = MediaServer()
    private val native = File(context.applicationInfo.nativeLibraryDir)
    private val tools = Tools(File(native, "libffmpeg.so").path, File(native, "librelayprobe.so").path)
    private val workFolder = File(context.cacheDir, "playback")
    private val positions = context.getSharedPreferences("positions", Context.MODE_PRIVATE)

    private val mutableState = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = mutableState.asStateFlow()

    private val mutableChooseDevice =
        MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Fires when the list of TVs should be shown. */
    val chooseDevice: SharedFlow<Unit> = mutableChooseDevice

    /** Set on the main thread, but read while preparing a video too. */
    @Volatile private var tv: Tv? = null
    private var whenConnected: (() -> Unit)? = null
    private var selectJob: Job? = null
    private var playJob: Job? = null
    private var attempt: Attempt? = null

    /** One try at playing a video in one particular way. */
    private class Attempt(val entry: MediaServer.Entry, val folder: File) {
        var plan: Plan? = null
        var url: String? = null
        var failed = false
        private var session: HlsSession? = null
        private var closed = false

        @Synchronized fun use(session: HlsSession) {
            if (closed) {
                session.close()
                throw MediaException("Cancelled")
            }
            this.session = session
            entry.serveSession(session)
        }

        @Synchronized fun close() {
            closed = true
            entry.withdraw()
            session?.close()
            folder.deleteRecursively()
        }
    }

    init {
        // Anything here was left by a run that was killed.
        workFolder.deleteRecursively()
        workFolder.mkdirs()
    }

    // ---- Choosing a video ----

    fun select(video: Video) {
        selectJob?.cancel()
        mutableState.update { it.copy(selection = Selection(video)) }
        selectJob = scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val entry = server.publish(ContentSource(context, video.uri))
                    try {
                        val info = tools.probe(entry.sourceUrl())
                        info to Planner.plan(info, video.fileName, deviceProfile()).mode
                    } finally {
                        entry.withdraw()
                    }
                }
            }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            mutableState.update { state ->
                val selection = state.selection?.takeIf { it.video == video } ?: return@update state
                state.copy(
                    selection = result.fold(
                        onSuccess = { (info, mode) ->
                            selection.copy(
                                info = info, mode = mode, tracks = Tracks(info.defaultAudio, defaultSubtitles(info)),
                                resumeAtMs = savedPosition(video, info),
                            )
                        },
                        onFailure = { selection.copy(error = explain(it)) },
                    ),
                )
            }
        }
    }

    fun changeSelection(tracks: Tracks) = mutableState.update { state ->
        state.copy(selection = state.selection?.copy(tracks = tracks))
    }

    fun dismissSelection() {
        selectJob?.cancel()
        mutableState.update { it.copy(selection = null) }
    }

    /** Subtitles marked "forced" translate the odd foreign line, so they belong on by default. */
    private fun defaultSubtitles(info: MediaInfo): Subtitles =
        info.subtitles.firstOrNull { it.isForced && it.isText }?.let { Subtitles.Embedded(it) } ?: Subtitles.Off

    // ---- Playing ----

    fun playSelection(fromStart: Boolean) {
        val selection = state.value.selection ?: return
        val from = if (fromStart) 0 else selection.resumeAtMs
        val begin = {
            dismissSelection()
            start(selection.video, selection.info, selection.tracks, from, Mode.DIRECT)
        }
        if (tv != null) {
            begin()
        } else {
            whenConnected = begin
            mutableChooseDevice.tryEmit(Unit)
        }
    }

    fun changeTracks(tracks: Tracks) {
        val now = state.value.now ?: return
        start(now.video, now.info, tracks, now.positionMs, Mode.DIRECT)
    }

    /** For when the TV accepts a video but shows it badly. */
    fun convertInstead() {
        val now = state.value.now ?: return
        start(now.video, now.info, now.tracks, now.positionMs, Mode.CONVERT)
    }

    fun retry() {
        val now = state.value.now ?: return
        start(now.video, now.info, now.tracks, now.positionMs, Mode.DIRECT)
    }

    fun togglePause() {
        val tv = tv ?: return
        if (state.value.now?.phase == Phase.PAUSED) tv.play() else tv.pause()
    }

    fun seekTo(positionMs: Long) {
        val now = state.value.now ?: return
        val target = positionMs.coerceIn(0, (now.durationMs - 1000).coerceAtLeast(0))
        updateNow { it.copy(positionMs = target) }
        tv?.seek(target)
    }

    fun setVolume(volume: Float) {
        mutableState.update { it.copy(volume = volume) }
        tv?.setVolume(volume)
    }

    fun stop() {
        savePosition()
        tv?.stop()
        clearPlayback()
    }

    private fun clearPlayback() {
        playJob?.cancel()
        closeAttempt()
        mutableState.update { it.copy(now = null) }
    }

    private fun closeAttempt() {
        val old = attempt ?: return
        attempt = null
        // Stopping the converter can take a moment.
        cleanup.execute { old.close() }
    }

    private fun start(video: Video, known: MediaInfo?, tracks: Tracks, fromMs: Long, atLeast: Mode, message: String = "Getting the video ready") {
        playJob?.cancel()
        closeAttempt()
        mutableState.update {
            it.copy(now = NowPlaying(video, known, tracks, Phase.PREPARING, message, positionMs = fromMs, durationMs = known.durationMs))
        }
        PlaybackService.start(context)

        playJob = scope.launch {
            try {
                val address = (tv ?: throw MediaException("Connect to a TV first.")).address
                val host = withContext(Dispatchers.IO) { address?.let(MediaServer::addressFacing) }
                    ?: throw MediaException("Your phone isn't on Wi-Fi. Join the same network as your TV and try again.")
                val source = withContext(Dispatchers.IO) { ContentSource(context, video.uri) }
                val current = Attempt(server.publish(source), File(workFolder, System.nanoTime().toString()))
                attempt = current
                withContext(Dispatchers.IO) { prepare(current, video, known, tracks, fromMs, atLeast) }
                load(current, video, tracks, host, fromMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    /** Works out how to send the video and gets the beginning ready. Runs off the main thread. */
    private fun prepare(current: Attempt, video: Video, known: MediaInfo?, tracks: Tracks, fromMs: Long, atLeast: Mode) {
        current.folder.mkdirs()
        val entry = current.entry
        val device = deviceProfile()
        var info = known ?: tools.probe(entry.sourceUrl())
        val embedded = (tracks.subtitles as? Subtitles.Embedded)?.track
        val burnIn = embedded?.takeIf { !it.isText }
        val audio = info.audio.firstOrNull { it.index == tracks.audio?.index } ?: info.defaultAudio

        if (atLeast < Mode.CONVERT && burnIn == null && Planner.needsScan(info, device)) {
            say("Reading the whole file. This can take a minute")
            info = tools.probe(entry.sourceUrl(), scan = true)
        }
        val plan = Planner.plan(info, video.fileName, device, audio, burnIn, atLeast)
        current.plan = plan
        updateNow { it.copy(info = info, mode = plan.mode, durationMs = info.durationMs, tracks = tracks.copy(audio = audio)) }

        if (embedded?.isText == true) {
            say("Getting the subtitles")
            val file = File(current.folder, "subtitles.vtt")
            tools.extractSubtitles(entry.sourceUrl(), embedded.index, file)
            entry.serveSubtitles(file)
        } else if (tracks.subtitles is Subtitles.External) {
            entry.serveSubtitles(convertSubtitles(tracks.subtitles.uri, current.folder))
        }

        if (plan.mode == Mode.DIRECT) {
            entry.serveDirect(plan.contentType)
        } else {
            say(if (plan.mode == Mode.CONVERT) "Converting the first few seconds" else "Getting the video ready")
            val session = HlsSession(plan, tools, File(current.folder, "video"), entry::sourceUrl)
            current.use(session)
            session.prepare(plan.segmentAt(fromMs / 1000.0)) {
                say("Your phone can't keep up in 1080p, so switching to 720p")
            }
        }
    }

    private fun load(current: Attempt, video: Video, tracks: Tracks, host: String, fromMs: Long) {
        if (current !== attempt) return
        val tv = tv ?: throw MediaException("The connection to the TV was lost.")
        val plan = current.plan!!
        val url = if (plan.mode == Mode.DIRECT) current.entry.directUrl(host) else current.entry.playlistUrl(host)
        current.url = url

        val subtitles = tracks.subtitles
        val asText = subtitles is Subtitles.External || subtitles is Subtitles.Embedded && subtitles.track.isText
        updateNow { it.copy(phase = Phase.BUFFERING, message = "") }
        tv.load(
            TvMedia(
                url = url, contentType = plan.contentType, title = video.title,
                durationMs = plan.info.durationMs, startMs = fromMs,
                subtitlesUrl = if (asText) current.entry.subtitlesUrl(host) else null,
                subtitlesLanguage = (subtitles as? Subtitles.Embedded)?.track?.language?.ifEmpty { null } ?: "en",
            ),
        ) { accepted, detail -> if (!accepted) rejected(current, detail) }
    }

    /** The TV couldn't play it, so move on to the next way of sending it. */
    private fun rejected(current: Attempt, reason: String) {
        if (current !== attempt || current.failed) return
        current.failed = true
        val now = state.value.now ?: return
        val mode = current.plan?.mode ?: return
        Log.w(TAG, "TV rejected ${mode.name}: $reason")
        when {
            !current.entry.contacted -> fail(
                MediaException(
                    "Your TV couldn't reach your phone. Check they're on the same Wi-Fi (not a guest network) " +
                        "and turn off any VPN.",
                ),
            )
            mode == Mode.CONVERT -> fail(MediaException("Your TV couldn't play this video, even after converting it."))
            else -> start(
                now.video, now.info, now.tracks, now.positionMs, Mode.entries[mode.ordinal + 1],
                "Your TV didn't accept that. Trying another way",
            )
        }
    }

    private fun fail(error: Throwable) {
        Log.e(TAG, "playback failed", error)
        closeAttempt()
        updateNow { it.copy(phase = Phase.FAILED, message = explain(error)) }
    }

    private fun say(message: String) = updateNow { if (it.phase == Phase.PREPARING) it.copy(message = message) else it }

    private fun updateNow(change: (NowPlaying) -> NowPlaying) =
        mutableState.update { state -> state.copy(now = state.now?.let(change)) }

    private fun explain(error: Throwable) =
        if (error is MediaException) {
            error.message!!
        } else {
            // Not expected, so include what's needed to track it down.
            "Something went wrong in Relay. Please report this: ${error.javaClass.simpleName}, ${error.message}"
        }

    /** Subtitle files are often in an old Windows encoding, so fall back to that when they aren't UTF-8. */
    private fun convertSubtitles(uri: Uri, folder: File): File {
        val bytes = runCatching { context.contentResolver.openInputStream(uri)!!.use { it.readBytes() } }
            .getOrElse { throw MediaException("That subtitle file couldn't be opened.", it) }
        val hasUtf16Mark = bytes.size > 1 && (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() || bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte())
        val text = if (hasUtf16Mark) {
            String(bytes, Charsets.UTF_16)
        } else {
            runCatching {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            }.getOrElse { String(bytes, Charset.forName("windows-1252")) }
        }
        val original = File(folder, "original.sub").apply { writeText(text.removePrefix("\uFEFF")) }
        return File(folder, "subtitles.vtt").also { tools.extractSubtitles(original.path, 0, it) }
    }

    // ---- Remembering where you were ----

    private fun savedPosition(video: Video, info: MediaInfo): Long =
        positions.getLong(key(video), 0).takeIf { it < info.durationMs * 95 / 100 } ?: 0

    private fun savePosition() {
        val now = state.value.now ?: return
        positions.edit().apply {
            if (now.positionMs > 30_000) putLong(key(now.video), now.positionMs) else remove(key(now.video))
        }.apply()
    }

    private fun key(video: Video) = "${video.fileName}/${video.size}"

    // ---- What the TV tells us ----

    fun castUnavailable(problem: String) = mutableState.update { it.copy(castProblem = problem) }

    fun connected(tv: Tv) {
        this.tv = tv
        mutableState.update { it.copy(device = tv.name) }
        whenConnected?.invoke()
        whenConnected = null
    }

    fun disconnected() {
        whenConnected = null
        savePosition()
        clearPlayback()
        tv = null
        mutableState.update { it.copy(device = null) }
    }

    fun volumeChanged(volume: Float) = mutableState.update { it.copy(volume = volume) }

    fun progress(url: String?, positionMs: Long) {
        if (url == null || url != attempt?.url) return
        val before = state.value.now?.positionMs ?: 0
        updateNow { if (it.phase == Phase.PLAYING || it.phase == Phase.PAUSED) it.copy(positionMs = positionMs) else it }
        // Save every 10 seconds in case the app is killed.
        if (before / 10_000 != positionMs / 10_000) savePosition()
    }

    /** [url] is what the TV says this is about, which can be the video before. */
    fun status(url: String?, status: TvStatus) {
        val current = attempt ?: return
        if (current.url == null || url != null && url != current.url) return
        when (status) {
            TvStatus.BUFFERING -> updateNow { it.copy(phase = Phase.BUFFERING) }
            TvStatus.PLAYING -> updateNow { it.copy(phase = Phase.PLAYING) }
            TvStatus.PAUSED -> updateNow { it.copy(phase = Phase.PAUSED) }
            TvStatus.FAILED -> rejected(current, "playback error")
            TvStatus.FINISHED -> {
                state.value.now?.let { positions.edit().remove(key(it.video)).apply() }
                clearPlayback()
            }
            // Someone stopped it with another remote.
            TvStatus.CANCELLED -> if (state.value.now?.phase != Phase.BUFFERING) stop()
        }
    }

    private fun deviceProfile() = DeviceProfile.forModel(tv?.model)

    private companion object {
        const val TAG = "Relay"
        val cleanup = Executors.newSingleThreadExecutor()
    }
}

private val MediaInfo?.durationMs: Long get() = ((this?.duration ?: 0.0) * 1000).toLong()
