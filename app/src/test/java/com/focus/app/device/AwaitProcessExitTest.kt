package com.focus.app.device

import java.io.InputStream
import java.io.OutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Shizuku's remote process answers "not exited yet" with a plain IllegalArgumentException
 * ("process hasn't exited") instead of IllegalThreadStateException. Regression test for the bug where that
 * made finished commands count as failed.
 */
class AwaitProcessExitTest {
    private class FakeProcess(private val answers: MutableList<() -> Int>) : Process() {
        var calls = 0

        override fun exitValue(): Int {
            calls++
            val next = if (answers.size > 1) answers.removeAt(0) else answers[0]
            return next()
        }

        override fun getOutputStream(): OutputStream = throw UnsupportedOperationException()
        override fun getInputStream(): InputStream = throw UnsupportedOperationException()
        override fun getErrorStream(): InputStream = throw UnsupportedOperationException()
        override fun waitFor(): Int = throw UnsupportedOperationException()
        override fun destroy() = Unit
    }

    private fun notYet(): Int = throw IllegalArgumentException("process hasn't exited")

    @Test
    fun notExitedYetAnswers_areWaitedOut_thenTheExitIsSeen() {
        val process = FakeProcess(mutableListOf({ notYet() }, { notYet() }, { 0 }))
        assertTrue(awaitProcessExit(process, timeoutMillis = 2_000L, pollMillis = 1L))
        assertEquals(3, process.calls)
    }

    @Test
    fun aProcessThatNeverExits_returnsFalseAfterTheLimit_withoutThrowing() {
        val process = FakeProcess(mutableListOf({ notYet() }))
        assertFalse(awaitProcessExit(process, timeoutMillis = 100L, pollMillis = 5L))
    }

    @Test
    fun theUsualIllegalThreadStateException_isAlsoWaitedOut() {
        val process = FakeProcess(mutableListOf({ throw IllegalThreadStateException() }, { 0 }))
        assertTrue(awaitProcessExit(process, timeoutMillis = 2_000L, pollMillis = 1L))
    }

    @Test
    fun anyOtherError_meansCannotWait_andDoesNotThrow() {
        val process = FakeProcess(mutableListOf({ throw IllegalStateException("binder died") }))
        assertFalse(awaitProcessExit(process, timeoutMillis = 2_000L, pollMillis = 1L))
        assertEquals(1, process.calls)
    }
}
