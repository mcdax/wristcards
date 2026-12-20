package de.mcdax.wristcards

import android.content.pm.ActivityInfo

/**
 * Orientation the activity requests, from the "Lock orientation" setting ([lock]) and the system's auto-rotate.
 *
 * Never NOSENSOR: it pins the display's natural rotation and ignores the rotation the user chose. Wear OS stores
 * its wrist setting ("crown on the left") as a user rotation of 180° with auto-rotate off, so with NOSENSOR the
 * app stood upside down for those users (1.0.2, and the lock until 1.0.4). No fixed PORTRAIT/REVERSE_... either:
 * which rotation they mean depends on the device, on a square display even for the 90° ones.
 * - Lock off: follow the system (auto-rotate, or the user's fixed rotation).
 * - Lock on, auto-rotate off: nothing turns by itself, so following the system already is the lock, and it shows
 *   the user's rotation. LOCKED would be worse here: it keeps whatever rotation the display has when the app comes
 *   up, which right after an app with a fixed orientation is not the user's.
 * - Lock on, auto-rotate on: LOCKED keeps the rotation the display has at that moment and no longer follows the
 *   sensor.
 *
 * Android 11 ignores the request on a display that is close to square, as round watch displays are: there the app
 * always follows the system and the lock does nothing.
 */
fun requestedOrientation(lock: Boolean, autoRotate: Boolean): Int =
    if (lock && autoRotate) ActivityInfo.SCREEN_ORIENTATION_LOCKED else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
