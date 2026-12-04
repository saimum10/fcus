package com.focus.app.device

import android.content.pm.PackageManager
import com.focus.app.domain.DebugLog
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

    /** The shared debug log (Shizuku steps and restriction steps), newest last, for the guide screen. */
    fun details(): String = DebugLog.text()

    private fun note(text: String) = DebugLog.add("shizuku", text)

    fun state(): ShizukuState = try {
        when {
            !Shizuku.pingBinder() || Shizuku.isPreV11() -> ShizukuState.NotRunning
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> ShizukuState.Granted
            else -> ShizukuState.NeedsPermission
        }
    } catch (_: Exception) {
        ShizukuState.NotRunning
    }

    /** Shows Shizuku's permission dialog. True if the request was sent. */
    fun requestPermission(): Boolean = try {
        if (!Shizuku.pingBinder() || Shizuku.isPreV11()) {
            false
        } else {
            Shizuku.requestPermission(REQUEST_CODE)
            true
        }
    } catch (_: Exception) {
        false
    }

    /** Suspends or un-suspends [packages]. Returns those the system did not confirm in the wanted state. */
    fun setSuspended(packages: Set<String>, suspended: Boolean): Set<String> {
        val valid = packages.filter { PACKAGE_NAME.matches(it) }
        val invalid = packages - valid.toSet()
        if (valid.isEmpty()) return invalid
        val verb = if (suspended) "suspend" else "unsuspend"
        val script = "for p in \"\$@\"; do pm $verb --user 0 \"\$p\" 2>&1; done"
        val output = try {
            run(verb, script, valid, SUSPEND_TIMEOUT_SECONDS)
        } catch (e: Exception) {
            note("$verb: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
        val wanted = "new suspended state: $suspended"
        val confirmed = HashSet<String>()
        for (line in output.lineSequence()) {
            val text = line.trim()
            if (!text.startsWith("Package ") || !text.endsWith(wanted)) continue
            confirmed += text.removePrefix("Package ").substringBefore(' ')
        }
        synchronized(confirmedSuspended) {
            if (suspended) confirmedSuspended += confirmed else confirmedSuspended -= valid.toSet()
        }
        val sample = output.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.endsWith(wanted) }
        val unconfirmed = valid.filterNot { it in confirmed }
        note(
            "$verb: ${confirmed.size} of ${valid.size} confirmed" +
                (if (unconfirmed.isNotEmpty()) "; not confirmed (first 5): ${unconfirmed.take(5).joinToString()}" else "") +
                (sample?.let { "; other output: $it" } ?: ""),
        )
        return invalid + valid.filterNot { it in confirmed }
    }

    /** Force-stops [packages] for the main user with `am force-stop`. Best effort: nothing is reported back. */
    fun forceStop(packages: Set<String>) {
        val valid = packages.filter { PACKAGE_NAME.matches(it) }
        if (valid.isEmpty()) return
        val started = System.currentTimeMillis()
        try {
            run("stop", "for p in \"\$@\"; do am force-stop --user 0 \"\$p\" >/dev/null 2>&1; done", valid, STOP_TIMEOUT_SECONDS)
            note("stop: ${valid.size} apps in ${(System.currentTimeMillis() - started) / 1000}s")
        } catch (e: Exception) {
            note("stop: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
    }

    /** The subset of [packages] that the system reports as suspended for the main user. */
    fun suspendedAmong(packages: Set<String>): Set<String> {
        val valid = packages.filter { PACKAGE_NAME.matches(it) }
        if (valid.isEmpty()) return emptySet()
        val script = "for p in \"\$@\"; do " +
            "o=\$(dumpsys package \"\$p\" 2>/dev/null | grep -o 'suspended=[a-z]*' | head -n 1); " +
            "echo \"\$p \${o:-unknown}\"; done"
        val output = try {
            run("verify", script, valid, VERIFY_TIMEOUT_SECONDS)
        } catch (e: Exception) {
            note("verify: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
        val reported = HashMap<String, Boolean?>()
        for (line in output.lineSequence()) {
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
                "unreadable ${valid.size - reported.values.count { it != null }} of ${valid.size}",
        )
        return synchronized(confirmedSuspended) {
            valid.filterTo(HashSet()) { pkg ->
                when (reported[pkg]) {
                    true -> true.also { confirmedSuspended += pkg }
                    false -> false.also { confirmedSuspended -= pkg }
                    // Could not be read (output format differs, or the package is gone): fall back to what this process confirmed.
                    null -> pkg in confirmedSuspended
                }
            }
        }
    }

    /**
     * Sets the `no_uninstall_apps` (no uninstalling) and `no_control_apps` (no force stop, no clearing data,
     * no disabling from Settings) user restrictions with `pm set-user-restriction`.
     * Blocking counts only if BOTH commands succeeded and `dumpsys user` lists BOTH restrictions, so a silent
     * failure of one of them is never reported as protection.
     * Un-blocking counts if both commands succeeded or neither restriction is listed (nothing to undo).
     */
    fun setUninstallBlocked(blocked: Boolean): Boolean {
        val value = if (blocked) "1" else "0"
        val script = "pm set-user-restriction --user 0 no_uninstall_apps $value >/dev/null 2>&1; echo \"uninstall=\$?\"; " +
            "pm set-user-restriction --user 0 no_control_apps $value >/dev/null 2>&1; echo \"control=\$?\"; " +
            RESTRICTION_LISTING_SCRIPT
        val lines = try {
            run("uninstall-block", script, emptyList(), BLOCK_TIMEOUT_SECONDS).lines().map { it.trim() }
        } catch (e: Exception) {
            note("uninstall block: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
        val uninstallOk = "uninstall=0" in lines
        val controlOk = "control=0" in lines
        val uninstallListed = "uninstall-listed" in lines
        val controlListed = "control-listed" in lines
        note(
            "protection ${if (blocked) "on" else "off"}: no_uninstall_apps ok=$uninstallOk listed=$uninstallListed; " +
                "no_control_apps ok=$controlOk listed=$controlListed",
        )
        return if (blocked) {
            uninstallOk && uninstallListed && controlOk && controlListed
        } else {
            (uninstallOk && controlOk) || (!uninstallListed && !controlListed)
        }
    }

    /** Whether the system lists BOTH protection restrictions right now (read only, nothing is changed). */
    fun uninstallBlockListed(): Boolean {
        val lines = try {
            run("protection-check", RESTRICTION_LISTING_SCRIPT, emptyList(), BLOCK_TIMEOUT_SECONDS).lines().map { it.trim() }
        } catch (e: Exception) {
            note("protection check: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
        val uninstallListed = "uninstall-listed" in lines
        val controlListed = "control-listed" in lines
        note("protection check: no_uninstall_apps listed=$uninstallListed; no_control_apps listed=$controlListed")
        return uninstallListed && controlListed
    }

    /**
     * Starts a detached shell timer that un-suspends [packages] by itself after [remainingSeconds].
     *
     * The timer is a plain shell script running as the shell user (started through Shizuku with
     * `setsid nohup`), so it does not depend on fOCUS or on Shizuku staying installed or running.
     * It counts against `/proc/uptime` (the boot clock, which keeps counting in deep sleep), so a
     * changed wall clock or time zone cannot shorten it. A reboot ends it (the shell has no
     * boot hook); suspensions made with `pm suspend` survive a reboot, see README.
     *
     * Replaces any timer that is already running. True only if the script is confirmed alive.
     */
    fun startUnblockTimer(packages: Set<String>, remainingSeconds: Long): Boolean {
        val valid = packages.filter { PACKAGE_NAME.matches(it) }
        if (valid.isEmpty() || remainingSeconds <= 0L) return false
        val output = try {
            run("timer-start", shellScript(TIMER_START_SCRIPT), listOf(remainingSeconds.toString()) + valid, TIMER_TIMEOUT_SECONDS)
        } catch (e: Exception) {
            note("timer start: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
        val started = output.lineSequence().any { it.trim() == "started" }
        note("timer start: ${valid.size} apps, ${remainingSeconds}s, confirmed=$started" + (if (started) "" else "; output: ${output.trim().take(120)}"))
        return started
    }

    /** Stops the shell timer and removes its files. True when no timer is left (also when none was running). */
    fun cancelUnblockTimer(): Boolean {
        val output = try {
            run("timer-cancel", shellScript(TIMER_CANCEL_SCRIPT), emptyList(), TIMER_TIMEOUT_SECONDS)
        } catch (e: Exception) {
            note("timer cancel: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
        val cancelled = output.lineSequence().any { it.trim() == "cancelled" }
        note("timer cancel: confirmed=$cancelled")
        return cancelled
    }

    /** Whether the shell timer is alive right now. */
    fun unblockTimerRunning(): Boolean {
        val output = try {
            run("timer-check", shellScript(TIMER_CHECK_SCRIPT), emptyList(), TIMER_TIMEOUT_SECONDS)
        } catch (e: Exception) {
            note("timer check: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
        return output.lineSequence().any { it.trim() == "running" }
    }

    private fun run(label: String, script: String, args: List<String>, timeoutSeconds: Long): String {
        check(state() == ShizukuState.Granted) { "Shizuku is not running or not allowed" }
        val started = System.nanoTime()
        fun elapsedMillis(): Long = (System.nanoTime() - started) / 1_000_000
        note("$label: start, ${args.size} apps, limit ${timeoutSeconds}s")
        val command = arrayOf("sh", "-c", script, "sh") + args.toTypedArray()
        val process = try {
            newProcess(command)
        } catch (e: IOException) {
            note("$label: could not start after ${elapsedMillis()} ms: ${e.message}")
            throw e
        }
        // Reading blocks until the command ends, so it runs on its own thread and the wait has a real limit.
        val reader = executor.submit(Callable { process.inputStream.bufferedReader().readText() })
        try {
            val text = try {
                reader.get(timeoutSeconds, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                note("$label: TIMEOUT after ${elapsedMillis()} ms (limit ${timeoutSeconds}s)")
                throw IOException("command timed out after ${timeoutSeconds}s")
            } catch (e: ExecutionException) {
                note("$label: read failed after ${elapsedMillis()} ms: ${e.cause?.message}")
                throw IOException("command failed: ${e.cause?.message}", e.cause)
            }
            awaitProcessExit(process, 5_000L)
            note("$label: finished in ${elapsedMillis()} ms, ${text.length} chars of output")
            return text
        } finally {
            reader.cancel(true)
            try {
                process.destroy()
            } catch (_: Exception) {
                // Best effort: the command has already ended or Shizuku is gone; nothing more to clean up.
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
        const val STOP_TIMEOUT_SECONDS = 30L
        const val SUSPEND_TIMEOUT_SECONDS = 120L
        const val VERIFY_TIMEOUT_SECONDS = 60L
        const val BLOCK_TIMEOUT_SECONDS = 30L
        const val TIMER_TIMEOUT_SECONDS = 20L

        /** Prints `uninstall-listed|absent` and `control-listed|absent` from what `dumpsys user` shows. */
        const val RESTRICTION_LISTING_SCRIPT = "U=\$(dumpsys user 2>/dev/null); " +
            "if echo \"\$U\" | grep -q no_uninstall_apps; then echo uninstall-listed; else echo uninstall-absent; fi; " +
            "if echo \"\$U\" | grep -q no_control_apps; then echo control-listed; else echo control-absent; fi"

        /** Where the shell timer keeps its files (end, pkgs, pid, run.sh). The shell user can write here. */
        const val TIMER_DIR = "/data/local/tmp/focus_timer"

        /**
         * The scripts below are written with `§` where the shell needs a dollar sign, so Kotlin does not
         * treat it as a string template; [shellScript] swaps it back. `$TIMER_DIR` is a Kotlin template.
         */
        fun shellScript(text: String): String = text.trimIndent().replace('§', '$')

        /** args: seconds, then package names. Prints `started` once the background script is alive. */
        val TIMER_START_SCRIPT = """
            D=$TIMER_DIR
            S="§1"
            shift
            mkdir -p "§D" || { echo mkdirfailed; exit 1; }
            P=§(cat "§D/pid" 2>/dev/null)
            if [ -n "§P" ] && tr '\0' ' ' < /proc/§P/cmdline 2>/dev/null | grep -q focus_timer; then kill "§P" 2>/dev/null; fi
            rm -f "§D/pid" "§D/left"
            NOW=§(cut -d. -f1 /proc/uptime)
            echo §((NOW + S)) > "§D/end"
            : > "§D/pkgs"
            for p in "§@"; do echo "§p" >> "§D/pkgs"; done
            cat > "§D/run.sh" <<'EOF'
            D="§1"
            echo §§ > "§D/pid"
            while :; do
              [ -f "§D/end" ] || exit 0
              END=§(cat "§D/end")
              NOW=§(cut -d. -f1 /proc/uptime)
              [ "§NOW" -ge "§END" ] && break
              LEFT=§((END - NOW))
              [ "§LEFT" -gt 20 ] && LEFT=20
              sleep "§LEFT"
            done
            TRY=0
            while [ "§TRY" -lt 5 ]; do
              : > "§D/left"
              while read -r p; do
                [ -n "§p" ] || continue
                out=§(pm unsuspend --user 0 "§p" 2>&1)
                case "§out" in *"new suspended state: false"*) ;; *) echo "§p" >> "§D/left" ;; esac
              done < "§D/pkgs"
              [ -s "§D/left" ] || break
              mv "§D/left" "§D/pkgs"
              TRY=§((TRY + 1))
              sleep 5
            done
            rm -f "§D/end" "§D/pid" "§D/pkgs" "§D/left"
            EOF
            setsid nohup sh "§D/run.sh" "§D" </dev/null >/dev/null 2>&1 &
            I=0
            while [ "§I" -lt 6 ]; do
              sleep 0.5
              P=§(cat "§D/pid" 2>/dev/null)
              if [ -n "§P" ] && kill -0 "§P" 2>/dev/null; then echo started; exit 0; fi
              I=§((I + 1))
            done
            echo notstarted
        """

        /** Removes the end file first (the script exits on its own when it is gone), then kills it. Prints `cancelled`. */
        val TIMER_CANCEL_SCRIPT = """
            D=$TIMER_DIR
            rm -f "§D/end"
            P=§(cat "§D/pid" 2>/dev/null)
            if [ -n "§P" ] && tr '\0' ' ' < /proc/§P/cmdline 2>/dev/null | grep -q focus_timer; then kill "§P" 2>/dev/null; fi
            rm -f "§D/pid" "§D/pkgs" "§D/left"
            echo cancelled
        """

        val TIMER_CHECK_SCRIPT = """
            D=$TIMER_DIR
            P=§(cat "§D/pid" 2>/dev/null)
            if [ -f "§D/end" ] && [ -n "§P" ] && kill -0 "§P" 2>/dev/null; then echo running; else echo stopped; fi
        """
        val executor = Executors.newCachedThreadPool { r -> Thread(r, "shizuku-shell").apply { isDaemon = true } }
        val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
    }
}

/**
 * Waits up to [timeoutMillis] for [process] to exit; true if it did. Never throws.
 *
 * Why not `Process.waitFor(timeout, unit)`: its default implementation polls `exitValue()` and only
 * expects `IllegalThreadStateException`. Shizuku's remote process reports "not exited yet" across Binder as
 * a plain `IllegalArgumentException` ("process hasn't exited"), which escaped from `waitFor` and made a
 * command that had in fact finished (and whose output was already read) count as failed: suspensions were
 * reported as refused, releases as unconfirmed. The exit code is never needed, so any such answer just
 * means "not yet", and any other error means "cannot wait", which is also fine.
 */
internal fun awaitProcessExit(process: Process, timeoutMillis: Long, pollMillis: Long = 50L): Boolean {
    val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
    while (true) {
        try {
            process.exitValue()
            return true
        } catch (_: IllegalArgumentException) {
            // Not exited yet (IllegalThreadStateException is a subclass of this one).
        } catch (_: Exception) {
            return false
        }
        if (System.nanoTime() >= deadline) return false
        try {
            Thread.sleep(pollMillis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
    }
}
