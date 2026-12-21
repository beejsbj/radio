package dev.burooj.cockpitradio.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PreferencesOneTimeHintTest {
    @Test fun `forgetting the pending install does not reset the hint for a new updater`() {
        val context = RuntimeEnvironment.getApplication()
        val first = PreferencesOneTimeHint(context, "play_protect_scan")
        assertTrue(first.available())
        assertTrue(first.available())
        assertTrue(first.take())
        assertFalse(first.available())
        assertFalse(first.take())
        PreferencesPendingInstall(context).forget()
        assertFalse(PreferencesOneTimeHint(context, "play_protect_scan").take())
    }
}
