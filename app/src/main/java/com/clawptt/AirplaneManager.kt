package com.clawptt

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log

/**
 * Power saver: cut all radios (airplane mode) after the screen has been off for a while, and
 * restore them the moment the user wakes the device (screen-on) or presses PTT. Requires root
 * (Magisk grants su on first use; every call goes through [Root] so a hung/denied prompt can't
 * block us).
 *
 * Which airplane mode do we undo? On the *normal* wake path ([onUserActive]) only one that *we*
 * turned on (`airplaneSetByUs`), so a user-initiated airplane mode is respected. [disengage] is the
 * exception: it's the explicit "feature turned off" path, and there we clear airplane mode whether
 * or not the flag says it was ours — never leave the user stranded offline because our bookkeeping
 * (a crashed process, a reset prefs file) lost track of a cut we made.
 *
 * `airplaneSetByUs` is written only AFTER the root command completes, from its exit status, so a
 * denied or timed-out `su` can't leave the flag disagreeing with the radios.
 */
object AirplaneManager {

    private const val TAG = "ClawPTT"
    private const val REQ = 4242
    /** `cmd connectivity` can take a beat; a bit more room than the default before we give up. */
    private const val ROOT_TIMEOUT_MS = 5000L

    // Primary path is the connectivity shell command; the settings+broadcast pair is the fallback
    // for ROMs whose `cmd connectivity` lacks the airplane-mode verb.
    private const val ENABLE_CMD = "cmd connectivity airplane-mode enable || " +
        "(settings put global airplane_mode_on 1; am broadcast -a android.intent.action.AIRPLANE_MODE --ez state true)"
    private const val DISABLE_CMD = "cmd connectivity airplane-mode disable || " +
        "(settings put global airplane_mode_on 0; am broadcast -a android.intent.action.AIRPLANE_MODE --ez state false)"

    @Volatile private var cached: Config? = null
    private fun cfg(ctx: Context): Config = cached ?: Config(ctx.applicationContext).also { cached = it }

    fun isOn(ctx: Context): Boolean = runCatching {
        Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
    }.getOrDefault(false)

    /**
     * Cut the radios, synchronously (blocks up to [ROOT_TIMEOUT_MS] — call off the main thread; the
     * alarm receiver uses this under `goAsync()`). Returns true if the command succeeded. The flag is
     * set from the outcome: success → ours. On failure we log and only keep a previous `true` if
     * airplane mode is actually still on (an earlier cut that's still in effect) — otherwise the
     * radios are up and claiming the cut was ours would just cost a pointless `su` on every screen-on.
     */
    fun enableBlocking(ctx: Context): Boolean {
        val code = Root.run(ENABLE_CMD, ROOT_TIMEOUT_MS)
        val ok = code == 0
        val c = cfg(ctx)
        if (!ok) Log.w(TAG, "airplane-mode enable failed (exit $code) — radios left as they are")
        c.airplaneSetByUs = ok || (c.airplaneSetByUs && isOn(ctx))
        return ok
    }

    /** Async [enableBlocking] (fire-and-forget from a UI/event thread). */
    fun enable(ctx: Context) {
        Thread { enableBlocking(ctx) }.apply { name = "airplane-enable"; start() }
    }

    /**
     * Restore the radios, synchronously. Returns true on success. Flag from the outcome: success →
     * not ours any more. On failure we log and stay "on the hook" (flag true) only while airplane
     * mode is really still on, so the next screen-on / PTT press retries the restore instead of
     * leaving the user offline.
     */
    fun disableBlocking(ctx: Context): Boolean {
        val code = Root.run(DISABLE_CMD, ROOT_TIMEOUT_MS)
        val ok = code == 0
        if (!ok) Log.w(TAG, "airplane-mode disable failed (exit $code) — will retry on next wake")
        cfg(ctx).airplaneSetByUs = !ok && isOn(ctx)
        return ok
    }

    /** Async [disableBlocking]. */
    fun disable(ctx: Context) {
        Thread { disableBlocking(ctx) }.apply { name = "airplane-disable"; start() }
    }

    private fun alarmPi(ctx: Context): PendingIntent {
        val i = Intent(ctx, AirplaneAlarmReceiver::class.java).setAction(AirplaneAlarmReceiver.ACTION_CUT)
        return PendingIntent.getBroadcast(
            ctx, REQ, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Arm the idle cut (no-op when the feature is off — this is the single place that checks). */
    fun scheduleIdleCut(ctx: Context) {
        val c = cfg(ctx)
        if (!c.powerSaverEnabled) return
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val at = System.currentTimeMillis() + c.airplaneIdleMinutes.coerceAtLeast(1) * 60_000L
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarmPi(ctx))
        } catch (e: SecurityException) {
            // API 31+: exact alarms need SCHEDULE_EXACT_ALARM (or USE_EXACT_ALARM). Without it the
            // cut still happens, just at the system's discretion (typically within the next
            // maintenance window) rather than on the minute.
            Log.w(TAG, "exact alarm denied (SCHEDULE_EXACT_ALARM not granted?) — scheduling an inexact idle cut", e)
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarmPi(ctx)) }
                .onFailure { Log.w(TAG, "could not schedule idle cut at all", it) }
        }
    }

    fun cancelIdleCut(ctx: Context) {
        (ctx.getSystemService(AlarmManager::class.java) ?: return).let {
            runCatching { it.cancel(alarmPi(ctx)) }
        }
    }

    /** Screen turned off (locked): arm the idle cut. */
    fun onScreenOff(ctx: Context) {
        scheduleIdleCut(ctx)
    }

    /** User woke or used the device (screen-on / PTT): cancel the pending cut, restore radios if we cut them. */
    fun onUserActive(ctx: Context) {
        cancelIdleCut(ctx)
        if (cfg(ctx).airplaneSetByUs) disable(ctx)
    }

    /**
     * Fire a root command right now so Magisk prompts for the grant without waiting for the idle
     * timer. Uses the airplane-mode *status* query (no side effects — doesn't cut connectivity) and
     * reports whether root + the command path work. `done` is called on a background thread. The
     * timeout is generous here because this is exactly when the grant prompt is on screen.
     */
    fun test(ctx: Context, done: (Boolean) -> Unit) {
        Thread {
            done(Root.ok("cmd connectivity airplane-mode", timeoutMs = 15_000L))
        }.apply { name = "airplane-test"; start() }
    }

    /**
     * Feature turned off: cancel the timer and clear airplane mode if it's on — ours or not (see the
     * class doc). Never leave the user stranded offline.
     */
    fun disengage(ctx: Context) {
        cancelIdleCut(ctx)
        if (cfg(ctx).airplaneSetByUs || isOn(ctx)) disable(ctx)
    }
}
