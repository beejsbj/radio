package dev.burooj.cockpitradio.compat

import android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
import android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION
import android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD
import android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM
import com.danielealbano.androidremotecontrolmcp.services.apps.AppManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

private const val CLOCK = "com.example.clock"
private const val HOME = "com.example.home"

@OptIn(ExperimentalCoroutinesApi::class)
@DisplayName("Opening an app is done only once it is in front")
class CheckedAppManagerTest {
    private val sent = mockk<AppManager> { coEvery { openApp(any()) } returns Result.success(Unit) }

    private class FakePhone(
        var locked: Boolean = false,
        var sees: Boolean = true,
        var front: () -> String? = { HOME },
    ) : LaunchPhone {
        override fun isLocked() = locked

        override fun canSee() = sees

        override fun frontPackage() = front()
    }

    @Test
    fun `waits for the app to come to the front`() =
        runTest {
            val phone = FakePhone(front = { if (currentTime < 1_200) HOME else CLOCK })

            val result = CheckedAppManager(sent, phone).openApp(CLOCK)

            assertTrue(result.isSuccess)
            assertEquals(1_200, currentTime)
        }

    @Test
    fun `is not done when the app never comes to the front`() =
        runTest {
            val result = CheckedAppManager(sent, FakePhone()).openApp(CLOCK)

            assertEquals(NOT_IN_FRONT, result.exceptionOrNull()?.message)
            assertEquals(5_000, currentTime)
        }

    @Test
    fun `says the phone is locked and launches nothing`() =
        runTest {
            val result = CheckedAppManager(sent, FakePhone(locked = true, front = { CLOCK })).openApp(CLOCK)

            assertEquals(PHONE_LOCKED, result.exceptionOrNull()?.message)
            coVerify(exactly = 0) { sent.openApp(any()) }
        }

    @Test
    fun `says the phone is locked when it locks while waiting`() =
        runTest {
            val phone = FakePhone()
            phone.front = {
                phone.locked = true
                null
            }

            val result = CheckedAppManager(sent, phone).openApp(CLOCK)

            assertEquals(PHONE_LOCKED, result.exceptionOrNull()?.message)
        }

    @Test
    fun `is not done when the screen can't be read`() =
        runTest {
            val result = CheckedAppManager(sent, FakePhone(sees = false, front = { CLOCK })).openApp(CLOCK)

            assertEquals(CANNOT_SEE, result.exceptionOrNull()?.message)
            coVerify(exactly = 1) { sent.openApp(CLOCK) }
        }

    @Test
    fun `passes on why the launch could not be sent`() =
        runTest {
            val why = IllegalArgumentException("No launchable activity")
            coEvery { sent.openApp(any()) } returns Result.failure(why)

            val result = CheckedAppManager(sent, FakePhone(sees = false)).openApp(CLOCK)

            assertEquals(why, result.exceptionOrNull())
        }

    private fun window(
        type: Int,
        packageName: String?,
        focused: Boolean = false,
        layer: Int = 0,
    ) = SeenWindow(type, focused, layer) { packageName }

    @Test
    fun `the focused window is in front, even a system one over an app`() {
        val shade = window(TYPE_SYSTEM, "com.android.systemui", focused = true, layer = 5)

        assertEquals("com.android.systemui", frontPackageOf(listOf(window(TYPE_APPLICATION, CLOCK, layer = 1), shade)))
    }

    @Test
    fun `a keyboard or an overlay is never what is in front`() {
        val windows =
            listOf(
                window(TYPE_INPUT_METHOD, "com.example.keyboard", focused = true, layer = 9),
                window(TYPE_ACCESSIBILITY_OVERLAY, "dev.burooj.cockpitradio", focused = true, layer = 8),
                window(TYPE_APPLICATION, CLOCK, layer = 1),
            )

        assertEquals(CLOCK, frontPackageOf(windows))
    }

    @Test
    fun `without focus the topmost app window is in front`() {
        val windows =
            listOf(
                window(TYPE_APPLICATION, HOME, layer = 1),
                window(TYPE_APPLICATION, CLOCK, layer = 2),
                window(TYPE_SYSTEM, "com.android.systemui", layer = 7),
            )

        assertEquals(CLOCK, frontPackageOf(windows))
    }

    @Test
    fun `nothing is in front while there are no windows to read`() {
        assertNull(frontPackageOf(emptyList()))
    }
}
