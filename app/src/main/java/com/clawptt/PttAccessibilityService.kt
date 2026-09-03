package com.clawptt

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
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

    /** Watchdog loop: keep a `getevent` stream on the button's evdev node alive, respawning if it dies. */
    private fun startButtonReader() {
        if (readerRun) return
        readerRun = true
        readerThread = Thread {
            while (readerRun) {
                runReaderOnce()
                if (readerRun) runCatching { Thread.sleep(1000L) }   // su denied / node gone → back off, retry
            }
        }.apply { isDaemon = true; name = "ptt-button-reader"; start() }
    }

    /** One `su -c getevent` session: streams the node until it ends (or the service stops). */
    private fun runReaderOnce() {
        val node = resolveButtonNode()
        var proc: Process? = null
        try {
            proc = Runtime.getRuntime().exec(arrayOf("su", "-c", "getevent -l $node"))
            readerProc = proc
            btnDown = false
            readerAlive = true
            val reader = BufferedReader(InputStreamReader(proc.inputStream))
            while (readerRun) {
                val line = reader.readLine() ?: break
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
    }

    /**
     * Resolve the side button's evdev node (the mtk-kpd keypad) by name, so we don't hard-code a
     * number that can shuffle across boots. Falls back to event0 (its current handler).
     */
    private fun resolveButtonNode(): String = runCatching {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "cat /proc/bus/input/devices"))
        // This runs on every reader respawn (the 1s retry loop), so reap the process and close its
        // pipes each time — otherwise a denied/slow su leaks a zombie + three fds per iteration.
        val text = try {
            p.inputStream.bufferedReader().use { it.readText() }
        } finally {
            runCatching { p.waitFor() }
            p.destroy()
        }
        val block = text.split("\n\n").firstOrNull { it.contains("Name=\"mtk-kpd\"") }
        val handler = block?.let { Regex("event\\d+").find(it)?.value }
        if (handler != null) "/dev/input/$handler" else "/dev/input/event0"
    }.getOrDefault("/dev/input/event0")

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
        @Volatile private var instance: PttAccessibilityService? = null

        /** Lock the screen (triple-click PTT). Uses the accessibility global action — no device admin. */
        fun lockScreen() {
            val svc = instance ?: return
            runCatching { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN) }
        }
    }
}
