package com.focus.app.domain

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Plain-text diagnostic log: what fOCUS asked the system to do and what the system answered.
 * Pure Kotlin (no Android classes), so the restriction logic and its JVM tests can write to it.
 *
 * Kept only on this device, in one capped file, and saved elsewhere only when the person chooses
 * to (Settings, Diagnostic log). Before [attach] is called, lines are held in memory.
 * Logging must never break the app: every file error is swallowed.
 */
object DiagnosticLog {
    private const val MAX_FILE_BYTES = 256 * 1024
    private const val MAX_MEMORY_CHARS = 64 * 1024
    private const val MAX_MESSAGE_CHARS = 3000

    private val lock = Any()
    private var file: File? = null
    private val pending = StringBuilder()

    /** Starts writing to [target]. Lines logged before this are written first. */
    fun attach(target: File) {
        synchronized(lock) {
            file = target
            if (pending.isNotEmpty()) {
                write(pending.toString())
                pending.setLength(0)
            }
        }
    }

    /** Adds one entry. Continuation lines of a multi-line [message] are indented. */
    fun log(tag: String, message: String) {
        var clean = message.replace("\r", "").trim()
        if (clean.length > MAX_MESSAGE_CHARS) clean = clean.take(MAX_MESSAGE_CHARS) + " ...[cut]"
        synchronized(lock) {
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            val line = "$stamp [$tag] ${clean.replace("\n", "\n    ")}\n"
            if (file == null) {
                pending.append(line)
                if (pending.length > MAX_MEMORY_CHARS) pending.delete(0, pending.length - MAX_MEMORY_CHARS / 2)
            } else {
                write(line)
            }
        }
    }

    /** Everything that is stored, oldest first. */
    fun readAll(): String = synchronized(lock) {
        val target = file
        val stored = try {
            if (target != null && target.exists()) target.readText() else ""
        } catch (_: Exception) {
            ""
        }
        stored + pending.toString()
    }

    /** The newest [maxLines] lines for the screen, and how many lines exist in total. */
    class Tail(val text: String, val shownLines: Int, val totalLines: Int)

    fun tail(maxLines: Int): Tail {
        val lines = readAll().lines().filter { it.isNotEmpty() }
        val shown = lines.takeLast(maxLines)
        return Tail(shown.joinToString("\n"), shown.size, lines.size)
    }

    fun clear() {
        synchronized(lock) {
            pending.setLength(0)
            try {
                file?.let { if (it.exists()) it.writeText("") }
            } catch (_: Exception) {
            }
        }
    }

    /** Package names for one log line: sorted, and cut after [max] with a count of the rest. */
    fun names(packages: Collection<String>, max: Int = 40): String {
        if (packages.isEmpty()) return "-"
        val sorted = packages.sorted()
        val shown = sorted.take(max).joinToString(", ")
        return if (sorted.size > max) "$shown, ... (+${sorted.size - max} more)" else shown
    }

    /** For tests: forget the file and everything held in memory. */
    internal fun reset() {
        synchronized(lock) {
            file = null
            pending.setLength(0)
        }
    }

    // Callers hold [lock].
    private fun write(text: String) {
        val target = file ?: return
        try {
            target.parentFile?.mkdirs()
            target.appendText(text)
            if (target.length() > MAX_FILE_BYTES) trim(target)
        } catch (_: Exception) {
            // Logging must never break the app.
        }
    }

    /** Keeps the newest half of the file, starting at a line boundary. */
    private fun trim(target: File) {
        val keep = target.readText().takeLast(MAX_FILE_BYTES / 2)
        val cut = keep.indexOf('\n')
        target.writeText(if (cut >= 0) keep.substring(cut + 1) else keep)
    }
}
