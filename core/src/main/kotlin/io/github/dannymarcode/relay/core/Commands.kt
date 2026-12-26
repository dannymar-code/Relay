package io.github.dannymarcode.relay.core

import java.util.Locale

/** How hard the phone works when converting. */
enum class Quality(val maxHeight: Int, val preset: String, val maxRate: Int) {
    FULL_HD(1080, "superfast", 9000),
    LIGHT(720, "ultrafast", 6000),
}

/** Builds FFmpeg command lines. Kept free of Android so it can be tested on a desktop. */
object Commands {
    /**
     * Writes segments [first]..end as `N.ts` files into [outputDir].
     *
     * Timestamps stay those of the original file (-copyts), so segments made by
     * separate runs, before and after a seek, still line up on the TV.
     */
    fun segments(plan: Plan, input: String, first: Int, outputDir: String, quality: Quality): List<String> = buildList {
        val origin = plan.segments[first].start
        val video = plan.info.video!!
        val copy = plan.mode == Mode.REPACKAGE

        add("-hide_banner", "-loglevel", "error", "-nostdin", "-y", "-copyts", "-start_at_zero")
        // Land just past the keyframe so rounding can't select the one before.
        if (first > 0) add("-ss", seconds(if (copy) origin + 0.02 else origin))
        add("-i", input)

        val burnIn = plan.burnIn
        if (burnIn != null && !copy) {
            val overlay = "[0:${burnIn.index}]scale=${video.width}:-2[sub];" +
                "[0:${video.index}][sub]overlay=0:H-h:eof_action=pass,${videoFilter(plan, quality)}[v]"
            add("-filter_complex", overlay, "-map", "[v]")
        } else {
            add("-map", "0:${video.index}")
            if (!copy) add("-vf", videoFilter(plan, quality))
        }
        plan.audio?.let { add("-map", "0:${it.index}") }
        add("-sn", "-dn", "-map_metadata", "-1", "-map_chapters", "-1")

        val laterStarts = plan.segments.drop(first + 1).map { it.start }
        if (copy) {
            add("-c:v", "copy")
        } else {
            add(
                "-c:v", "libx264", "-preset", quality.preset, "-crf", "22",
                "-maxrate", "${quality.maxRate}k", "-bufsize", "${quality.maxRate * 3 / 2}k",
                "-profile:v", "high", "-level", "4.1", "-sc_threshold", "0", "-g", "600",
            )
            if (laterStarts.isNotEmpty()) add("-force_key_frames", laterStarts.joinToString(",", transform = ::seconds))
        }
        if (plan.audio != null) {
            add("-af", "aresample=async=1000", "-c:a", "aac", "-ac", "2", "-ar", "48000", "-b:a", "192k")
        }

        add("-max_muxing_queue_size", "4096", "-f", "segment", "-segment_format", "mpegts")
        if (laterStarts.isEmpty()) {
            add("-segment_time", "1000000")
        } else {
            // Split times count from the first packet. Aim slightly early: the split waits for a keyframe.
            add("-segment_times", laterStarts.joinToString(",") { seconds(it - origin - 0.1) })
        }
        add("-segment_start_number", first.toString(), "$outputDir/%d.ts")
    }

    fun textSubtitles(input: String, streamIndex: Int, output: String): List<String> = listOf(
        "-hide_banner", "-loglevel", "error", "-nostdin", "-y", "-i", input,
        "-map", "0:$streamIndex", "-c:s", "webvtt", "-f", "webvtt", output,
    )

    private fun videoFilter(plan: Plan, quality: Quality): String {
        val video = plan.info.video!!
        val height = minOf(quality.maxHeight, plan.device.maxHeight)
        val width = height * 16 / 9
        val filters = mutableListOf<String>()
        if (video.interlaced) filters += "yadif"
        val fpsLimit = if (height > 720 && minOf(video.width, video.height) > 720) plan.device.maxFpsFullHd else 60.5
        // Halving drops every second frame, which stays smooth; 50 becomes 25 and 60 becomes 30.
        if (video.fps > fpsLimit) {
            var fps = video.fps
            while (fps > fpsLimit) fps /= 2
            filters += "fps=${String.format(Locale.ROOT, "%.4f", fps)}"
        }
        val fit = "min(1,min($width/(iw*sar),$height/ih))"
        filters += "scale=w='trunc($fit*iw*sar/2)*2':h='trunc($fit*ih/2)*2'"
        filters += "setsar=1"
        filters += "format=yuv420p"
        return filters.joinToString(",")
    }

    private fun MutableList<String>.add(vararg args: String) {
        addAll(args)
    }

    private fun seconds(value: Double) = String.format(Locale.ROOT, "%.3f", value)
}
