package com.focus.app.domain

import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Small in-memory debug log, shown on the guide screen (with a copy button). It keeps the last
 * [MAX_LINES] lines of this process only: nothing is written to disk and nothing leaves the device.
 * Lines hold step names, counts, timings and package names, never PINs or personal data.
 */
object DebugLog {
    const val MAX_LINES = 80
    const val MAX_LINE_LENGTH = 300

    private val lines = ArrayDeque<String>()
    private val formatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    fun add(tag: String, text: String) {
        val line = "${LocalTime.now().format(formatter)} [$tag] $text".take(MAX_LINE_LENGTH)
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
    }

    /** All kept lines, oldest first. Empty if nothing was logged yet. */
    fun text(): String = synchronized(lines) { lines.joinToString("\n") }

    fun clear() {
        synchronized(lines) { lines.clear() }
    }
}
