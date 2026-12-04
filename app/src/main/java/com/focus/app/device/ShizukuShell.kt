package com.focus.app.device

import android.content.pm.PackageManager
import com.focus.app.domain.DiagnosticLog
import com.focus.app.domain.ShizukuState
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import rikka.shizuku.Shizuku

/**
 * The only class that talks to Shizuku. It runs the system's own `pm suspend` / `pm unsuspend`
 * commands with shell rights, which is the same thing `adb shell pm suspend` does.
 *
 * Nothing here is assumed: every call re-checks that Shizuku is running and allowed, and a
 * suspension counts only if the command itself reported the new state.
 *
 * All methods except [state] and [requestPermission] block on a child process: call them
 * off the main thread. They throw [IOException] or [IllegalStateException] when Shizuku is
 * not usable; the restriction engine treats that as "the system refused".
 */
internal class ShizukuShell {
    /** Packages this process has confirmed suspended, used when `dumpsys` output cannot be read. */
    private val confirmedSuspended = HashSet<String>()

    /** The last few results, newest last, for the guide screen: what each Shizuku step really did. */
    private val recent = ArrayDeque<String>()

    fun details(): String = synchronized(recent) { recent.joinToString("\n") }

    private fun note(text: String) {
        DiagnosticLog.log("shizuku", text)
        synchronized(recent) {
            recent.addLast(text.take(240))
            while (recent.size > MAX_NOTES) recent.removeFirst()
        }
    }

    /** The last state written to the diagnostic log, so only changes are logged. */
    @Volatile
    private var lastLoggedState: ShizukuState? = null

    fun state(): ShizukuState {
        val current = try {
            when {
                !Shizuku.pingBinder() || Shizuku.isPreV11() -> ShizukuState.NotRunning
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> ShizukuState.Granted
                else -> ShizukuState.NeedsPermission
            }
        } catch (_: Exception) {
            ShizukuState.NotRunning
        }
        if (current != lastLoggedState) {
            lastLoggedState = current
            DiagnosticLog.log("shizuku", "state: $current")
        }
        return current
    }

    /** Shows Shizuku's permission dialog. True if the request was sent. */
    fun requestPermission(): Boolean = try {
        if (!Shizuku.pingBinder() || Shizuku.isPreV11()) {
            false
        } else {
            Shizuku.requestPermission(REQUEST_CODE)
            DiagnosticLog.log("shizuku", "permission dialog requested")
            true
        }
    } catch (_: Exception) {
        false
    }

    /**
     * Suspends or un-suspends [packages]. Returns those the system did not confirm in the wanted state.
     *
     * The work is split into small batches that run their commands in parallel, each batch with its
     * own time limit. A slow or failed batch only leaves its own packages unconfirmed: the packages
     * the system did confirm in the other batches stay confirmed. It throws only when no batch
     * produced any output at all (Shizuku not usable, or it cannot start a command).
     */
    fun setSuspended(packages: Set<String>, suspended: Boolean): Set<String> {
        val valid = packages.filter { PACKAGE_NAME.matches(it) }
        val invalid = packages - valid.toSet()
        if (valid.isEmpty()) return invalid
        val verb = if (suspended) "suspend" else "unsuspend"
        // `pm suspend` takes one package per call, so each batch starts its calls side by side and waits for all of them.
        val script = "for p in \"\$@\"; do pm $verb --user 0 \"\$p\" 2>&1 & done; wait"
        val result = try {
            runBatches(script, valid)
        } catch (e: Exception) {
            note("$verb: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
        val wanted = "new suspended state: $suspended"
        val confirmed = HashSet<String>()
        for (line in result.lines()) {
            val text = line.trim()
            if (!text.startsWith("Package ") || !text.endsWith(wanted)) continue
            confirmed += text.removePrefix("Package ").substringBefore(' ')
        }
        synchronized(confirmedSuspended) {
            if (suspended) confirmedSuspended += confirmed else confirmedSuspended -= confirmed
        }
        val sample = result.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.endsWith(wanted) }
        note(
            "$verb: ${confirmed.size} of ${valid.size} confirmed" + result.failureNote() +
                (sample?.let { "; other output: $it" } ?: ""),
        )
        val notConfirmed = invalid + valid.filterNot { it in confirmed }
        if (notConfirmed.isNotEmpty()) {
            DiagnosticLog.log("shizuku", "$verb not confirmed (${notConfirmed.size}): ${DiagnosticLog.names(notConfirmed)}")
        }
        return notConfirmed
    }

    /** Force-stops [packages] for the main user with `am force-stop`. Best effort: nothing is reported back. */
    fun forceStop(packages: Set<String>) {
        val valid = packages.filter { PACKAGE_NAME.matches(it) }
        if (valid.isEmpty()) return
        val started = System.currentTimeMillis()
        try {
            run("for p in \"\$@\"; do am force-stop --user 0 \"\$p\" >/dev/null 2>&1; done", valid, STOP_TIMEOUT_SECONDS)
            note("stop: ${valid.size} apps in ${(System.currentTimeMillis() - started) / 1000}s")
        } catch (e: Exception) {
            note("stop: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
    }

    /**
     * The subset of [packages] that the system reports as suspended for the main user.
     * Read in batches like [setSuspended]; a package whose batch failed counts as unreadable and
     * falls back to what this process confirmed earlier.
     */
    fun suspendedAmong(packages: Set<String>): Set<String> {
        val valid = packages.filter { PACKAGE_NAME.matches(it) }
        if (valid.isEmpty()) return emptySet()
        val script = "for p in \"\$@\"; do (" +
            "o=\$(dumpsys package \"\$p\" 2>/dev/null | grep -o 'suspended=[a-z]*' | head -n 1); " +
            "echo \"\$p \${o:-unknown}\") & done; wait"
        val result = try {
            runBatches(script, valid)
        } catch (e: Exception) {
            note("verify: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
        val reported = HashMap<String, Boolean?>()
        for (line in result.lines()) {
            val parts = line.trim().split(' ')
            if (parts.size != 2) continue
            reported[parts[0]] = when (parts[1]) {
                "suspended=true" -> true
                "suspended=false" -> false
                else -> null
            }
        }
        note(
            "verify: system says suspended ${reported.values.count { it == true }}, not ${reported.values.count { it == false }}, " +
                "unreadable ${valid.size - reported.values.count { it != null }} of ${valid.size}" + result.failureNote(),
        )
        return synchronized(confirmedSuspended) {
            valid.filterTo(HashSet()) { pkg ->
                when (reported[pkg]) {
                    true -> true.also { confirmedSuspended += pkg }
                    false -> false.also { confirmedSuspended -= pkg }
                    // Could not be read (output format differs, its batch failed, or the package is gone): fall back to what this process confirmed.
                    null -> pkg in confirmedSuspended
                }
            }
        }
    }

    /**
     * Sets the `no_uninstall_apps` user restriction (and, on Android 11+, `no_control_apps`, which also
     * stops force stop and clearing fOCUS's data from Settings) with `pm set-user-restriction`.
     * Blocking counts only if the command succeeded and `dumpsys user` lists the restriction.
     * Un-blocking counts if the command succeeded or the restriction is not listed (nothing to undo).
     */
    fun setUninstallBlocked(blocked: Boolean): Boolean {
        val value = if (blocked) "1" else "0"
        // The system's own messages are kept (they end up in the diagnostic log) so a refusal can be explained.
        val script = "o=\$(pm set-user-restriction --user 0 no_uninstall_apps $value 2>&1); echo \"exit=\$?\"; echo \"msg: \$o\"; " +
            "o=\$(pm set-user-restriction --user 0 no_control_apps $value 2>&1); echo \"msg2: \$o\"; " +
            "if dumpsys user 2>/dev/null | grep -q no_uninstall_apps; then echo present; else echo absent; fi"
        val lines = try {
            run(script, emptyList(), BLOCK_TIMEOUT_SECONDS).lines().map { it.trim() }
        } catch (e: Exception) {
            note("uninstall block: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
        val succeeded = "exit=0" in lines
        val listed = "present" in lines
        note("uninstall block ${if (blocked) "on" else "off"}: command ok=$succeeded, listed by system=$listed")
        return if (blocked) succeeded && listed else succeeded || !listed
    }

    /** What the batches of one call produced: the output of the batches that finished, and the ones that did not. */
    private class BatchResult(val outputs: List<String>, val failures: List<Exception>) {
        fun lines(): List<String> = outputs.flatMap { it.lines() }

        fun failureNote(): String {
            val first = failures.firstOrNull() ?: return ""
            return "; ${failures.size} batch(es) failed (${first.javaClass.simpleName}: ${first.message})"
        }
    }

    /**
     * Runs [script] over [packages] in batches of [BATCH_SIZE], one [run] each with its own time limit.
     * A batch that times out or fails is recorded and skipped, so it cannot discard what the other
     * batches already did. Stops early after [MAX_BATCH_FAILURES] failures so a dead Shizuku does not
     * wait out every remaining batch. Throws only when no batch gave any output: then the last
     * failure is the answer, exactly as a single failed command used to be.
     */
    private fun runBatches(script: String, packages: List<String>): BatchResult {
        val outputs = ArrayList<String>()
        val failures = ArrayList<Exception>()
        for (batch in packages.chunked(BATCH_SIZE)) {
            try {
                outputs += run(script, batch, BATCH_TIMEOUT_SECONDS)
            } catch (e: IllegalStateException) {
                throw e // Shizuku is not running or not allowed: no other batch can work either.
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            } catch (e: Exception) {
                failures += e
                if (failures.size >= MAX_BATCH_FAILURES) break
            }
        }
        if (outputs.isEmpty() && failures.isNotEmpty()) throw failures.last()
        return BatchResult(outputs, failures)
    }

    /** [runRaw] with its time, output and failure written to the diagnostic log. */
    private fun run(script: String, args: List<String>, timeoutSeconds: Long): String {
        val started = System.currentTimeMillis()
        val label = "cmd [${DiagnosticLog.names(args, 8)}]"
        try {
            val text = runRaw(script, args, timeoutSeconds)
            DiagnosticLog.log("shizuku", "$label ok in ${System.currentTimeMillis() - started} ms, output:\n${text.trim().ifEmpty { "(empty)" }}")
            return text
        } catch (e: Exception) {
            val cause = e.cause?.let { " / cause: ${it.javaClass.simpleName}: ${it.message}" } ?: ""
            DiagnosticLog.log("shizuku", "$label failed after ${System.currentTimeMillis() - started} ms: ${e.javaClass.simpleName}: ${e.message}$cause")
            throw e
        }
    }

    private fun runRaw(script: String, args: List<String>, timeoutSeconds: Long): String {
        check(state() == ShizukuState.Granted) { "Shizuku is not running or not allowed" }
        val command = arrayOf("sh", "-c", script, "sh") + args.toTypedArray()
        val process = newProcess(command)
        // Reading blocks until the command ends, so it runs on its own thread and the wait has a real limit.
        val reader = executor.submit(Callable { process.inputStream.bufferedReader().readText() })
        try {
            val text = try {
                reader.get(timeoutSeconds, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                throw IOException("command timed out after ${timeoutSeconds}s")
            } catch (e: ExecutionException) {
                throw IOException("command failed: ${e.cause?.message}", e.cause)
            }
            // The output is complete here, so the exit is only a courtesy. While the process is still ending,
            // Shizuku's remote process throws IllegalArgumentException("process hasn't exited") from exitValue()
            // (the binder turns IllegalThreadStateException into it), and Process.waitFor(timeout) only expects
            // the original type. That used to throw away a command that had finished and printed its result.
            try {
                process.waitFor(5, TimeUnit.SECONDS)
            } catch (_: RuntimeException) {
            }
            return text
        } finally {
            reader.cancel(true)
            try {
                process.destroy()
            } catch (_: RuntimeException) {
            }
        }
    }

    /**
     * Shizuku 13 made `Shizuku.newProcess` private (it prefers a bound user service, which needs an
     * AIDL service and much more code). The method still exists and is what most apps call by reflection.
     */
    private fun newProcess(command: Array<String>): Process {
        try {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java,
            )
            method.isAccessible = true
            return method.invoke(null, command, null, null) as Process
        } catch (e: ReflectiveOperationException) {
            throw IOException("Shizuku cannot start a command", e)
        }
    }

    private companion object {
        const val REQUEST_CODE = 4711
        const val MAX_NOTES = 6
        const val STOP_TIMEOUT_SECONDS = 30L
        /** Packages per batch, and how long one batch may take. Many small batches instead of one long command. */
        const val BATCH_SIZE = 8
        const val BATCH_TIMEOUT_SECONDS = 30L
        const val MAX_BATCH_FAILURES = 3
        const val BLOCK_TIMEOUT_SECONDS = 30L
        val executor = Executors.newCachedThreadPool { r -> Thread(r, "shizuku-shell").apply { isDaemon = true } }
        val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
    }
}
