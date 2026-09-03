package com.clawptt

/**
 * Drives the R1's vibrator directly via its LED-class sysfs node. The custom ROM's framework
 * advertises a vibrator (`Vibrator.hasVibrator()` == true) but never registers a controller for it
 * (`isVibratorControllerRegistered` == false), so the standard `vibrate()` API silently no-ops even
 * though the motor physically exists. Same story as [Motor] — write the node with root (`su`). The
 * interface is the LED "timed activation" pair: write `duration` (ms), then `activate` = 1.
 *
 * On hardware with a real framework vibrator (e.g. the planned Pixel port) prefer the Vibrator API and
 * ignore this — [nodeExists] is false there anyway.
 */
object Haptics {
    private const val DUR = "/sys/class/leds/vibrator/duration"
    private const val ACT = "/sys/class/leds/vibrator/activate"

    // SELinux blocks the non-root app from even stat-ing sysfs_vibrator, so File.exists() lies (false).
    // Check via root instead and cache it (used to decide whether to show the Settings toggle).
    @Volatile private var availableCache: Boolean? = null
    fun available(): Boolean = availableCache ?: run {
        val ok = runCatching { Runtime.getRuntime().exec(arrayOf("su", "-c", "test -e $ACT")).waitFor() == 0 }.getOrDefault(false)
        availableCache = ok; ok
    }

    private fun sh(cmd: String) = runCatching { Runtime.getRuntime().exec(arrayOf("su", "-c", cmd)).waitFor() }

    /** One pulse of ~ms milliseconds (a confirmation tick). Call off the main thread — it shells out.
     *  This regulator/ERM motor needs a real spin-up window, so keep pulses ≳50ms to be felt. */
    fun buzz(ms: Int) { sh("echo $ms > $DUR; echo 1 > $ACT") }

    /** Two pulses (a "shutter" feel for a photo capture). */
    fun doublePulse() { sh("echo 60 > $DUR; echo 1 > $ACT; sleep 0.12; echo 60 > $DUR; echo 1 > $ACT") }
}
