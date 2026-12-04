package com.focus.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DebugLogTest {
    @Before
    fun reset() = DebugLog.clear()

    @Test
    fun linesAreKeptOldestFirst_withTagAndText() {
        DebugLog.add("apply", "first")
        DebugLog.add("release", "second")
        val lines = DebugLog.text().lines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].endsWith("[apply] first"))
        assertTrue(lines[1].endsWith("[release] second"))
    }

    @Test
    fun onlyTheNewestLinesAreKept() {
        repeat(DebugLog.MAX_LINES + 20) { DebugLog.add("t", "line $it") }
        val lines = DebugLog.text().lines()
        assertEquals(DebugLog.MAX_LINES, lines.size)
        assertTrue(lines.first().endsWith("line 20"))
        assertTrue(lines.last().endsWith("line ${DebugLog.MAX_LINES + 19}"))
    }

    @Test
    fun longLinesAreShortened_andClearEmptiesTheLog() {
        DebugLog.add("t", "x".repeat(1_000))
        assertEquals(DebugLog.MAX_LINE_LENGTH, DebugLog.text().length)
        DebugLog.clear()
        assertEquals("", DebugLog.text())
    }
}
