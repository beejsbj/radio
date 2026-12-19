package dev.burooj.cockpitradio.calling

import android.net.ConnectivityManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FeedbackConnectionTest {
    @Test fun aReconnectDuringRecognitionOrThePauseCannotRestorePermission() {
        val manager = RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java)
        val network = ShadowNetwork.newInstance(1)
        for (loss in listOf(9_200L, 10_000L)) {
            var now = 1_000L
            val link = FeedbackConnection { now }
            link.start(manager)
            val callback = shadowOf(manager).networkCallbacks.single { it === link }
            assertFalse(link.permits(8_000))
            callback.onAvailable(network)
            assertTrue(link.permits(8_000))
            now = loss
            callback.onLost(network)
            assertFalse(link.permits(8_000))
            now += 300
            callback.onAvailable(network)
            now = 11_001
            assertFalse(link.permits(8_000))
            assertTrue(link.permits(now))
            link.stop()
            assertFalse(link.permits(now))
            assertFalse(link in shadowOf(manager).networkCallbacks)
        }
    }
}
