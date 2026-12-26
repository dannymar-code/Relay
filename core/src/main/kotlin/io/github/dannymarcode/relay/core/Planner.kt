package io.github.dannymarcode.relay.core

import kotlin.math.max
import kotlin.math.min

/** How a video gets to the TV, cheapest first. */
enum class Mode {
    /** The Chromecast reads the original file. */
    DIRECT,

    /** The picture is untouched; it is put in a new wrapper and the sound becomes stereo AAC. */
    REPACKAGE,

    /** The picture is re-encoded to H.264 as it plays. */
    CONVERT,
}

/** What a cast device is known to decode. Unknown devices get the oldest Chromecast's limits. */
data class DeviceProfile(
    val maxWidth: Int = 1920,
    val maxHeight: Int = 1080,
    /** Fastest frame rate accepted above 720p. */
    val maxFpsFullHd: Double = 30.5,
    val vp9: Boolean = false,
) {
    companion object {
        fun forModel(model: String?): DeviceProfile {
            val name = model.orEmpty().lowercase()
            return when {
                "nest hub" in name && "max" !in name || "home hub" in name ->
                    DeviceProfile(maxWidth = 1280, maxHeight = 720)
                "ultra" in name || "google tv" in name || "chromecast hd" in name ->
                    DeviceProfile(maxFpsFullHd = 60.5, vp9 = true)
                // Generations 1 to 3 all call themselves "Chromecast".
                else -> DeviceProfile()
            }
        }
    }
}

data class Segment(val start: Double, val duration: Double)

data class Plan(
    val mode: Mode,
    val info: MediaInfo,
    val audio: AudioTrack?,
    /** Picture-based subtitles to draw onto the video. */
    val burnIn: SubtitleTrack?,
    val device: DeviceProfile,
    val contentType: String,
    val segments: List<Segment>,
) {
    fun segmentAt(position: Double): Int =
        segments.indexOfLast { it.start <= position + 0.05 }.coerceAtLeast(0)
}

object Planner {
    private const val SEGMENT_SECONDS = 4.0
    private const val MAX_KEYFRAME_GAP = 20.0
    private const val PROFILE_AAC_LC = 1
    private val h264Profiles = setOf(66, 578, 77, 100)

    /** True when knowing the keyframes would avoid a conversion but the container has no usable index. */
    fun needsScan(info: MediaInfo, device: DeviceProfile): Boolean {
        val video = info.video ?: return false
        if (!canCopyVideo(video, device)) return false
        return info.isTransportStream ||
            info.isMatroska && copySegments(info.keyframes, info.duration) == null
    }

    fun plan(
        info: MediaInfo,
        fileName: String,
        device: DeviceProfile,
        audio: AudioTrack? = info.defaultAudio,
        burnIn: SubtitleTrack? = null,
        atLeast: Mode = Mode.DIRECT,
    ): Plan {
        if (info.isPicture) throw MediaException("That's a picture. Relay only casts videos.")
        val video = info.video ?: throw MediaException("There's no video in this file.")
        if (info.duration <= 0) throw MediaException("This file couldn't be read. It may be damaged or incomplete.")

        fun result(mode: Mode, type: String, segments: List<Segment>) =
            Plan(mode, info, audio, burnIn, device, type, segments)

        if (burnIn == null && atLeast == Mode.DIRECT) {
            directType(info, video, audio, fileName, device)?.let { return result(Mode.DIRECT, it, emptyList()) }
        }
        if (burnIn == null && atLeast <= Mode.REPACKAGE && video.rotation == 0 &&
            canCopyVideo(video, device) && (info.isMatroska || info.isMp4 || info.isTransportStream)
        ) {
            copySegments(info.keyframes, info.duration)?.let { return result(Mode.REPACKAGE, HLS_TYPE, it) }
        }
        return result(Mode.CONVERT, HLS_TYPE, evenSegments(info.duration))
    }

    private fun fits(video: VideoTrack, device: DeviceProfile): Boolean {
        val long = max(video.width, video.height)
        val short = min(video.width, video.height)
        val fpsLimit = if (short > 720) device.maxFpsFullHd else 60.5
        // Some encoders store 1080p as 1088 lines.
        return long <= device.maxWidth && short <= device.maxHeight + 8 && video.fps <= fpsLimit
    }

    private fun canCopyVideo(video: VideoTrack, device: DeviceProfile) =
        video.codec == "h264" && video.profile in h264Profiles &&
            video.pixelFormat in setOf("yuv420p", "yuvj420p") && !video.interlaced && fits(video, device)

    private fun directType(
        info: MediaInfo, video: VideoTrack, audio: AudioTrack?, fileName: String, device: DeviceProfile,
    ): String? {
        // The TV always plays the first audio track of a plain file.
        if (audio != null && audio != info.audio.first()) return null
        val stereo = audio == null || audio.channels <= 2
        if (info.isMp4 && canCopyVideo(video, device) && stereo &&
            (audio == null || audio.codec == "aac" && audio.profile == PROFILE_AAC_LC || audio.codec == "mp3")
        ) return "video/mp4"

        val webVideo = video.codec == "vp8" || video.codec == "vp9" && device.vp9 && video.profile == 0
        if (info.isMatroska && fileName.endsWith(".webm", ignoreCase = true) && webVideo && stereo &&
            fits(video, device) && (audio == null || audio.codec in setOf("vorbis", "opus"))
        ) return "video/webm"
        return null
    }

    /** Copied video can only be cut at its own keyframes. Null if they are missing or too far apart. */
    internal fun copySegments(keyframes: List<Double>, duration: Double): List<Segment>? {
        val usable = keyframes.filter { it < duration }
        if (usable.isEmpty() || usable.first() > 1.0) return null
        val starts = mutableListOf(0.0)
        for (t in usable.drop(1)) if (t - starts.last() >= SEGMENT_SECONDS) starts += t
        return toSegments(starts, duration).takeIf { all -> all.all { it.duration <= MAX_KEYFRAME_GAP } }
    }

    internal fun evenSegments(duration: Double): List<Segment> {
        val count = max(1, (duration / SEGMENT_SECONDS).toInt())
        return toSegments((0 until count).map { it * SEGMENT_SECONDS }.toMutableList(), duration)
    }

    private fun toSegments(starts: MutableList<Double>, duration: Double): List<Segment> {
        // A sliver at the end may turn out to contain nothing, so join it to the segment before.
        if (starts.size > 1 && duration - starts.last() < 1.0) starts.removeAt(starts.lastIndex)
        return starts.mapIndexed { i, start -> Segment(start, (starts.getOrNull(i + 1) ?: duration) - start) }
    }

    private const val HLS_TYPE = "application/x-mpegURL"
}
