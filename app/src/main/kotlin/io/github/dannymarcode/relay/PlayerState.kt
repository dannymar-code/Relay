package io.github.dannymarcode.relay

import android.net.Uri
import io.github.dannymarcode.relay.core.AudioTrack
import io.github.dannymarcode.relay.core.MediaInfo
import io.github.dannymarcode.relay.core.Mode
import io.github.dannymarcode.relay.core.SubtitleTrack

sealed interface Subtitles {
    data object Off : Subtitles
    data class Embedded(val track: SubtitleTrack) : Subtitles
    data class External(val uri: Uri, val name: String) : Subtitles
}

data class Tracks(val audio: AudioTrack? = null, val subtitles: Subtitles = Subtitles.Off)

/** The video opened from the list, before it is sent to the TV. */
data class Selection(
    val video: Video,
    val info: MediaInfo? = null,
    val mode: Mode? = null,
    val tracks: Tracks = Tracks(),
    val resumeAtMs: Long = 0,
    val error: String? = null,
)

enum class Phase { PREPARING, BUFFERING, PLAYING, PAUSED, FAILED }

data class NowPlaying(
    val video: Video,
    val info: MediaInfo?,
    val tracks: Tracks,
    val phase: Phase,
    val message: String = "",
    val mode: Mode? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
)

data class PlayerState(
    /** Name of the connected TV. */
    val device: String? = null,
    val castProblem: String? = null,
    val selection: Selection? = null,
    val now: NowPlaying? = null,
    val volume: Float = 0f,
)
