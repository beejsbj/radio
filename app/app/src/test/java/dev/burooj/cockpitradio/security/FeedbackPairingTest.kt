package dev.burooj.cockpitradio.security

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A previous release can replace the encrypted record without knowing anything about the outbox. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FeedbackPairingTest {
    @Test fun reprovisioningDuringARollbackCannotReviveAnOlderQueue() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("device_key", Context.MODE_PRIVATE)
        val vault = DeviceKeyVault(context)
        assertEquals(null, vault.pairingId())
        prefs.edit().putString("pairing", "unchanged").putString("ciphertext", "synthetic-a").commit()
        val first = requireNotNull(vault.pairingId())
        assertEquals(first, DeviceKeyVault(context).pairingId())
        prefs.edit().putString("ciphertext", "synthetic-b").commit()
        assertNotEquals(first, requireNotNull(vault.pairingId()))
    }
}
