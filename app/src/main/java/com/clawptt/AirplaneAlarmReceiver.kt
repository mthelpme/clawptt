package com.clawptt

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager

/**
 * Fired by the idle alarm: cut the radios if the screen is still off and the feature is on.
 *
 * The root command is run synchronously on a worker thread under `goAsync()`: a receiver's process
 * may be killed as soon as `onReceive` returns, so a fire-and-forget thread could be reaped before
 * `su` finishes (and before `airplaneSetByUs` is written from its result). `goAsync()` keeps the
 * receiver — and the process — alive until `finish()`, which we call once the command has completed.
 * [AirplaneManager.enableBlocking] bounds the wait (its `su` timeout is well inside the ~10s a
 * broadcast receiver is allowed).
 */
class AirplaneAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        if (i.action != ACTION_CUT) return
        if (!Config(ctx).powerSaverEnabled) return
        val pm = ctx.getSystemService(PowerManager::class.java)
        if (pm != null && pm.isInteractive) return   // user woke it before the timer fired
        val pending = goAsync()
        val app = ctx.applicationContext
        Thread {
            try { AirplaneManager.enableBlocking(app) } finally { pending.finish() }
        }.apply { name = "airplane-cut"; start() }
    }

    companion object { const val ACTION_CUT = "com.clawptt.AIRPLANE_CUT" }
}
