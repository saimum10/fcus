package com.focus.app.domain

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The diagnostic log: memory before a file is attached, indented multi-line entries, tail, clear, size cap. */
class DiagnosticLogTest {
    private lateinit var file: File

    @Before
    fun setUp() {
        DiagnosticLog.reset()
        file = File.createTempFile("focus-log", ".txt")
        file.delete()
    }

    @After
    fun tearDown() {
        DiagnosticLog.reset()
        file.delete()
    }

    @Test
    fun linesLoggedBeforeAttach_areWrittenWhenAttached() {
        DiagnosticLog.log("t", "early")
        DiagnosticLog.attach(file)
        DiagnosticLog.log("t", "late")
        val text = file.readText()
        assertTrue(text.contains("[t] early"))
        assertTrue(text.indexOf("early") < text.indexOf("late"))
        assertEquals(text, DiagnosticLog.readAll())
    }

    @Test
    fun multiLineEntry_isIndented() {
        DiagnosticLog.attach(file)
        DiagnosticLog.log("t", "first\nsecond")
        assertTrue(DiagnosticLog.readAll().contains("first\n    second"))
    }

    @Test
    fun tail_returnsNewestLinesAndTotal() {
        DiagnosticLog.attach(file)
        listOf("a", "b", "c", "d", "e").forEach { DiagnosticLog.log("t", it) }
        val tail = DiagnosticLog.tail(2)
        assertEquals(2, tail.shownLines)
        assertEquals(5, tail.totalLines)
        assertTrue(tail.text.lines().last().endsWith("[t] e"))
    }

    @Test
    fun clear_emptiesTheLog() {
        DiagnosticLog.attach(file)
        DiagnosticLog.log("t", "something")
        DiagnosticLog.clear()
        assertEquals("", DiagnosticLog.readAll())
        assertEquals(0, DiagnosticLog.tail(10).totalLines)
    }

    @Test
    fun file_isCapped_andKeepsNewestEntries() {
        DiagnosticLog.attach(file)
        val filler = "x".repeat(1000)
        repeat(500) { DiagnosticLog.log("t", "$it $filler") }
        DiagnosticLog.log("t", "last-entry")
        assertTrue(file.length() <= 300 * 1024)
        assertTrue(DiagnosticLog.readAll().contains("last-entry"))
        assertFalse(DiagnosticLog.readAll().contains("[t] 0 x"))
    }

    @Test
    fun names_areSortedAndCut() {
        assertEquals("-", DiagnosticLog.names(emptySet()))
        assertEquals("a, b", DiagnosticLog.names(setOf("b", "a")))
        assertEquals("a, b, ... (+1 more)", DiagnosticLog.names(setOf("c", "b", "a"), max = 2))
    }
}
