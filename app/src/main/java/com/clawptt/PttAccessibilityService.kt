package com.clawptt

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Captures the hardware PTT button (remapped to KEYCODE_BUTTON_1 by the keylayout module)
 * globally — including on the lock screen — and drives PttService with hold/release events.
 *
 * The event is consumed (return true) so the button does nothing else while ClawPTT owns it.
 *
 * This service is alive from boot, so it also hosts the power saver (see [AirplaneManager]):
 * it watches screen on/off to arm/cancel the idle radio-cut, and a PTT press counts as activity.
 *
 * ## Lock-screen wake press (root getevent path)
 * The R1 side button is physically the **power key** (mtk-kpd, scancode 116), remapped to
 * `BUTTON_1 WAKE` by a Magisk keylayout overlay. Because it is a power key, Android's window
 * policy consumes the DOWN that wakes the display *before* it reaches [onKeyEvent] — so a press
 * that STARTS while the screen is off never arms a turn; the hold is lost until you release and
 * press again. The `WAKE` flag doesn't change this (the wake DOWN is still consumed); it's
 * inherent to a power key and can't be won at the framework layer.
 *
 * So we also read the raw evdev node via root ([startButtonReader]). `getevent` reports the
 * button in every screen state (it sits below the framework's screen-state gate), so it catches
 * the lock-screen wake press that [onKeyEvent] cannot. When the reader is alive it is the sole
 * authority; [onKeyEvent] then just consumes the framework BUTTON_1 without dispatching (gated by
 * [readerAlive]) so the two paths never double-fire — and the phantom UP the framework delivers
 * for the wake press is harmlessly swallowed too. If root is unavailable (reader never comes up),
 * [onKeyEvent] falls back to driving PttService itself, i.e. the original screen-on-only behavior.
 *
 * [readerAlive] must therefore only be true when the evdev stream is *proven* up — never merely
 * "spawned". A spawned `su` that is then denied (or never granted) still sits there until EOF, and
 * if we flagged it alive for that window the framework path would swallow real presses while the
 * root path delivered nothing: a dead button. So the flag flips on the first line read from the
 * stream, and since `getevent` itself is silent until an event, the command echoes a `READY`
 * sentinel first (after verifying the node exists) so the proof arrives immediately. Likewise the
 * node is resolved by name and the reader is simply not started when it can't be — a wrong node
 * keeps `getevent` happily streaming nothing forever, which would starve [onKeyEvent] the same way.
 */
class PttAccessibilityService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            when (i?.action) {
                Intent.ACTION_SCREEN_OFF -> AirplaneManager.onScreenOff(this@PttAccessibilityService)
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT ->
                    AirplaneManager.onUserActive(this@PttAccessibilityService)
            }
        }
    }

    // Root getevent reader state.
    @Volatile private var readerRun = false      // reader loop should keep running
    @Volatile private var readerAlive = false    // a getevent stream is currently up (→ it's the authority)
    private var readerThread: Thread? = null
    @Volatile private var readerProc: Process? = null
    private var btnDown = false                   // evdev press state, for de-duping repeats
    private var receiverRegistered = false        // onServiceConnected can fire again; register once
    private var warnedNoNode = false              // log the "button node not found" fallback once, not every retry

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        if (!receiverRegistered) {
            receiverRegistered = runCatching {
                registerReceiver(screenReceiver, IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_USER_PRESENT)
                })
            }.isSuccess
        }
        startButtonReader()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_BUTTON_1) return false
        // The root getevent reader is the authority whenever it's alive — it also sees the
        // lock-screen wake press this callback never receives. Consume the framework event but
        // don't dispatch, so we never double-fire (and the phantom wake-press UP is swallowed).
        // Only when the reader is down (no root / not started yet) do we drive PttService here.
        if (readerAlive) return true
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) onButtonDown()   // ignore auto-repeat
            KeyEvent.ACTION_UP -> onButtonUp()
        }
        return true
    }

    /** Open the mic ASAP: call the running service directly (same process); fall back to an intent. */
    private fun onButtonDown() {
        val svc = PttService.instance
        if (svc != null) svc.dispatchDown() else send(PttService.ACTION_PTT_DOWN)
        AirplaneManager.onUserActive(this)   // radio restore for the later network call
    }

    private fun onButtonUp() {
        val svc = PttService.instance
        if (svc != null) svc.dispatchUp() else send(PttService.ACTION_PTT_UP)
    }

    private fun send(action: String) {
        val i = Intent(this, PttService::class.java).setAction(action)
        startForegroundService(i)
    }

    // --- Root getevent reader -------------------------------------------------------------------

    /**
     * Watchdog loop: keep a `getevent` stream on the button's evdev node alive, respawning if it dies.
     * Retries back off exponentially (1s, 2s, 4s … capped at 30s) so a no-root device isn't spawning
     * `su` — and possibly re-raising the Magisk prompt — every second for the life of the service;
     * the delay resets to 1s after any session that actually produced data, so a reader that ran for
     * hours and then died comes back promptly.
     */
    private fun startButtonReader() {
        if (readerRun) return
        readerRun = true
        readerThread = Thread {
            var delay = RETRY_MIN_MS
            while (readerRun) {
                val gotData = runReaderOnce()
                if (!readerRun) break
                if (gotData) delay = RETRY_MIN_MS
                runCatching { Thread.sleep(delay) }   // su denied / node gone → back off, retry
                delay = (delay * 2).coerceAtMost(RETRY_MAX_MS)
            }
        }.apply { isDaemon = true; name = "ptt-button-reader"; start() }
    }

    /**
     * One `su -c getevent` session: streams the node until it ends (or the service stops).
     * Returns true if the stream proved itself up (the READY sentinel was read, i.e. root was granted
     * and the node opened), which the watchdog uses to reset its backoff. Returns false straight
     * away — without spawning anything — when the button node can't be resolved, leaving
     * [onKeyEvent] in charge.
     */
    private fun runReaderOnce(): Boolean {
        val node = resolveButtonNode() ?: return false
        var proc: Process? = null
        var sawReady = false
        try {
            // `getevent` prints nothing until an event, so we can't use its first line as proof of
            // life — a lock-screen press would then be handled by BOTH paths (framework, because
            // readerAlive was still false; evdev, because that very line flips it). The shell echoes
            // READY first, after `test -c` confirms the node is a real character device; a denied su
            // never gets that far, and a vanished node ends the session at once instead of "alive
            // but silent". Only the sentinel flips [readerAlive] — stderr is merged into this stream,
            // so a denied su's "Permission denied" line must not count as proof of life.
            proc = Root.stream("test -c $node && echo READY && exec getevent -l $node") ?: return false
            readerProc = proc
            btnDown = false
            val reader = BufferedReader(InputStreamReader(proc.inputStream))
            while (readerRun) {
                val line = reader.readLine() ?: break
                if (!sawReady) {
                    if (line.trim() == "READY") { sawReady = true; readerAlive = true }
                    continue   // nothing before READY is a button event
                }
                if (!line.contains("KEY_POWER")) continue   // scancode 116 = the side button
                val t = line.trimEnd()
                when {
                    t.endsWith("DOWN") && !btnDown -> { btnDown = true; main.post { onButtonDown() } }
                    t.endsWith("UP") && btnDown -> { btnDown = false; main.post { onButtonUp() } }
                    // value 0x00000002 (auto-repeat) and everything else is ignored
                }
            }
        } catch (_: Throwable) {
            // su unavailable / denied — fall through; onKeyEvent handles the screen-on case meanwhile.
        } finally {
            readerAlive = false
            if (readerProc === proc) readerProc = null
            runCatching { proc?.destroy() }
        }
        return sawReady
    }

    /**
     * Resolve the side button's evdev node (the mtk-kpd keypad) by name, so we don't hard-code a
     * number that can shuffle across boots. Returns null — and the reader is NOT started — when it
     * can't be found (no root, or a device without the mtk-kpd keypad, e.g. a future non-R1 port).
     * There is deliberately no guessed fallback: `getevent` on the wrong node streams nothing while
     * looking alive, which would starve the framework path and kill the button entirely.
     */
    private fun resolveButtonNode(): String? {
        // One-shot read through Root so a denied/slow su is reaped (with a timeout) rather than
        // leaking a zombie + three fds on every watchdog retry.
        val text = Root.readAll("cat /proc/bus/input/devices")
        val block = text?.split("\n\n")?.firstOrNull { it.contains("Name=\"mtk-kpd\"") }
        val handler = block?.let { Regex("event\\d+").find(it)?.value }
        if (handler == null) {
            if (!warnedNoNode) {
                warnedNoNode = true
                Log.w(TAG, if (text == null) "no root: side-button evdev reader disabled, framework key path only"
                           else "mtk-kpd not in /proc/bus/input/devices: evdev reader disabled, framework key path only")
            }
            return null
        }
        return "/dev/input/$handler"
    }

    private fun stopButtonReader() {
        readerRun = false
        readerAlive = false
        runCatching { readerProc?.destroy() }   // unblock readLine()
        readerProc = null
        readerThread?.interrupt()
        readerThread = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
        stopButtonReader()
        if (receiverRegistered) { receiverRegistered = false; runCatching { unregisterReceiver(screenReceiver) } }
    }

    companion object {
        private const val TAG = "ClawPTT"
        private const val RETRY_MIN_MS = 1000L
        private const val RETRY_MAX_MS = 30_000L

        @Volatile private var instance: PttAccessibilityService? = null

        /** Lock the screen (triple-click PTT). Uses the accessibility global action — no device admin. */
        fun lockScreen() {
            val svc = instance ?: return
            runCatching { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN) }
        }
    }
}
