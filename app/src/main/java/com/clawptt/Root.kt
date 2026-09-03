package com.clawptt

import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * The one place the app shells out to `su`. Every root call goes through here so it gets a timeout.
 *
 * Why: `Runtime.exec("su", ...).waitFor()` has no deadline. Magisk shows a grant prompt on first use,
 * and while that prompt is unanswered — or after a *deny*, where some Magisk builds keep the process
 * parked for the prompt's own timeout — the child never exits, so the plain `waitFor()` blocked its
 * caller forever. That froze whichever thread called it (a PTT hold waiting on a haptic tick, the
 * Settings probe, the airplane-mode restore on screen-on, the button-reader watchdog). minSdk is 28,
 * so `Process.waitFor(timeout, unit)` (API 26) is available and we use it everywhere; on expiry the
 * child is `destroyForcibly()`'d and the call reports failure instead of hanging.
 *
 * Output handling: stdout+stderr are merged and drained on a small daemon thread rather than in the
 * caller's thread. Reading to EOF *before* `waitFor` would reintroduce the hang (a parked `su` keeps
 * the pipe open, so EOF never comes), and not reading at all lets a chatty command fill the pipe and
 * deadlock. `destroy()` in `finally` closes our end of the pipes, which unblocks the drainer even if
 * a grandchild inherited the descriptor.
 *
 * Nothing here throws: a missing `su` binary, a denied grant, a timeout — all surface as `-1` /
 * `false` / `null` so callers can treat "no root" as a normal state.
 */
object Root {
    private const val TAG = "ClawPTT"
    const val DEFAULT_TIMEOUT_MS = 3000L

    /** Run [cmd] under `su -c`, wait at most [timeoutMs]. Returns the exit code, or -1 on timeout/failure. */
    fun run(cmd: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Int = exec(cmd, timeoutMs, collect = false).first

    /** `run(cmd) == 0`. */
    fun ok(cmd: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Boolean = run(cmd, timeoutMs) == 0

    /**
     * Run [cmd] and return its merged stdout+stderr, or null if it failed / timed out / exited non-zero.
     * For one-shot reads (e.g. `cat /proc/...`). Output is buffered in memory — keep it to things that
     * fit comfortably (kilobytes, not megabytes).
     */
    fun readAll(cmd: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): String? =
        exec(cmd, timeoutMs, collect = true).let { (code, out) -> if (code == 0) out else null }

    /**
     * Start a long-lived `su -c cmd` (e.g. `getevent`) and hand the [Process] to the caller, or null if
     * it couldn't be spawned. No timeout applies — the caller owns the process and must `destroy()` it
     * (which also closes the pipes and unblocks a pending `readLine()`). stderr is merged into stdout.
     */
    fun stream(cmd: String): Process? = runCatching {
        ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
    }.onFailure { Log.w(TAG, "su stream failed to start: $cmd", it) }.getOrNull()

    /** Shared body for [run]/[readAll]: (exit code or -1, collected output or null). */
    private fun exec(cmd: String, timeoutMs: Long, collect: Boolean): Pair<Int, String?> {
        var p: Process? = null
        try {
            val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start().also { p = it }
            val buf = if (collect) ByteArrayOutputStream() else null
            val drainer = Thread {
                runCatching {
                    proc.inputStream.use { ins ->
                        if (buf != null) ins.copyTo(buf)
                        else { val b = ByteArray(4096); while (ins.read(b) >= 0) { /* discard */ } }
                    }
                }
            }.apply { isDaemon = true; name = "root-drain"; start() }
            if (!proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "su timed out after ${timeoutMs}ms (grant prompt unanswered?): $cmd")
                proc.destroyForcibly()
                return -1 to null
            }
            // Process is gone, so the drainer is at (or about to hit) EOF; give it a moment to finish
            // so the collected output is complete. If a grandchild still holds the pipe we return what
            // we have rather than wait — the finally-destroy closes the pipe and frees the drainer.
            drainer.join(500)
            return proc.exitValue() to buf?.toString("UTF-8")
        } catch (e: Throwable) {
            Log.w(TAG, "su failed: $cmd", e)
            return -1 to null
        } finally {
            runCatching { p?.destroy() }
        }
    }
}
