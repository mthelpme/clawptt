package com.clawptt

/**
 * Writes the R1 camera step-motor orientation node (needs root + the camera-motor sepolicy module).
 * Copied from the R1CameraMotor app (com.r1motor). The R1 has ONE motor-mounted camera:
 *   REAR (180) = faces the scene, correctly oriented.
 *   FRONT (0)  = faces the user, but the frame arrives upside-down (rotate 180° / JPEG_ORIENTATION 270).
 *   STOW (90)  = parked.
 * `set()` blocks only on `su` returning (the write completing) — NOT on the physical motor finishing
 * its travel, so callers must add their own settle delay before opening the camera. Call off the main
 * thread (it shells out to su).
 */
object Motor {
    private const val NODE = "/sys/devices/platform/step_motor_ms35774/orientation"
    const val FRONT = 0
    const val REAR = 180
    const val STOW = 90

    fun set(pos: Int): Boolean = try {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "echo $pos > $NODE"))
        p.waitFor() == 0
    } catch (e: Exception) { false }
}
