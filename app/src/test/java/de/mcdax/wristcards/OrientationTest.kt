package de.mcdax.wristcards

import android.content.pm.ActivityInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

// ActivityInfo's orientation values are compile-time constants: the test loads no Android class.
class OrientationTest {
    @Test fun `without the lock the app follows the system`() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, requestedOrientation(lock = false, autoRotate = false))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, requestedOrientation(lock = false, autoRotate = true))
    }

    @Test fun `the lock with auto-rotate on keeps the current rotation`() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LOCKED, requestedOrientation(lock = true, autoRotate = true))
    }

    @Test fun `the lock with auto-rotate off keeps the user's rotation`() {
        // Wear OS wrist setting: user rotation 180°. Following the system shows it, and nothing turns by itself.
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, requestedOrientation(lock = true, autoRotate = false))
    }

    @Test fun `the lock never pins the natural rotation`() {
        // NOSENSOR ignores the user's 180° rotation: the app stood upside down.
        for (auto in listOf(false, true)) {
            assertNotEquals(ActivityInfo.SCREEN_ORIENTATION_NOSENSOR, requestedOrientation(lock = true, autoRotate = auto))
        }
    }
}
