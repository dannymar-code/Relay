package io.github.dannymarcode.relay.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The last things that happened while playing, to make problem reports useful. */
class ActivityLog {
    private val lines = ArrayDeque<String>()

    @Synchronized fun add(text: String) {
        lines.addLast(SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date()) + " " + text)
        if (lines.size > 80) lines.removeFirst()
    }

    @Synchronized override fun toString() = lines.joinToString("\n")
}
