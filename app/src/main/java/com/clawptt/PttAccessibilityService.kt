package com.clawptt

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Captures the hardware PTT button (remapped to KEYCODE_BUTTON_1 by the keylayout module)
 * globally — including on the lock screen — and drives PttService with hold/release events.
 *
 * The event is consumed (return true) so the button does nothing else while ClawPTT owns it.
 *
 * This service is alive from boot, so it also hosts the power saver (see [AirplaneManager]):
 * it watches screen on/off to arm/cancel the idle radio-cut, and a PTT press counts as activity.
 */
class PttAccessibilityService : AccessibilityService() {

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            when (i?.action) {
                Intent.ACTION_SCREEN_OFF -> AirplaneManager.onScreenOff(this@PttAccessibilityService)
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT ->
                    AirplaneManager.onUserActive(this@PttAccessibilityService)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        runCatching {
            registerReceiver(screenReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            })
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_BUTTON_1) return false
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                // Ignore auto-repeat while held.
                if (event.repeatCount == 0) {
                    // Open the mic ASAP: call the running service directly (same process) — no intent
                    // round-trip. Only fall back to the intent if the service isn't up yet.
                    val svc = PttService.instance
                    if (svc != null) svc.dispatchDown() else send(PttService.ACTION_PTT_DOWN)
                    AirplaneManager.onUserActive(this)   // radio restore for the later network call
                }
            }
            KeyEvent.ACTION_UP -> {
                val svc = PttService.instance
                if (svc != null) svc.dispatchUp() else send(PttService.ACTION_PTT_UP)
            }
        }
        return true
    }

    private fun send(action: String) {
        val i = Intent(this, PttService::class.java).setAction(action)
        startForegroundService(i)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
        runCatching { unregisterReceiver(screenReceiver) }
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
