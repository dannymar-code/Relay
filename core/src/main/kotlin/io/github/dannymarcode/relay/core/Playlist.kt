package io.github.dannymarcode.relay.core

import java.util.Locale
import kotlin.math.ceil

object Playlist {
    /** A complete playlist up front, so the TV knows the length and can seek anywhere. */
    fun render(segments: List<Segment>): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-VERSION:3")
        appendLine("#EXT-X-TARGETDURATION:${ceil(segments.maxOf { it.duration }).toInt()}")
        appendLine("#EXT-X-MEDIA-SEQUENCE:0")
        appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
        segments.forEachIndexed { i, segment ->
            appendLine("#EXTINF:${String.format(Locale.ROOT, "%.6f", segment.duration)},")
            appendLine("$i.ts")
        }
        appendLine("#EXT-X-ENDLIST")
    }
}
