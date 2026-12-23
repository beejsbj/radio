package dev.burooj.cockpitradio.voice

import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SpeechModelStoreTest {
    private class FakePlatform(
        var ready: Boolean = false,
        var net: ModelNetwork = ModelNetwork.Mobile,
        var bytes: Long = 167_000_000L,
    ) : ModelPlatform {
        var ensures = 0

        override fun isReady(context: Context): Boolean = ready

        override fun modelDir(context: Context): String = "/models"

        override fun bytesToFetch(context: Context): Long = if (ready) 0L else bytes

        override fun network(context: Context): ModelNetwork = net

        override fun networkChanges(context: Context): Flow<ModelNetwork> = emptyFlow()

        override suspend fun ensure(
            context: Context,
            onPercent: (Int) -> Unit,
        ): String {
            ensures++
            onPercent(50)
            ready = true
            return "/models"
        }
    }

    @Test
    fun `mobile data requires consent until approved`() =
        runTest {
            val platform = FakePlatform(ready = false, net = ModelNetwork.Mobile)
            val store = SpeechModelStore(backgroundScope, platform)
            val ctx = ContextWrapper(null)

            val consent = store.consentNeeded(ctx)
            assertNotNull(consent)
            assertTrue(consent!!.mobile)
            assertEquals(167_000_000L, consent.bytes)

            val dir = store.fetch(ctx, allowMetered = true).await()
            assertEquals("/models", dir)
            assertEquals(1, platform.ensures)
            assertEquals(SpeechModelState.Ready("/models"), store.state.value)
            assertNull(store.consentNeeded(ctx))
        }

    @Test
    fun `unmetered network downloads without consent`() =
        runTest {
            val platform = FakePlatform(ready = false, net = ModelNetwork.Unmetered)
            val store = SpeechModelStore(backgroundScope, platform)
            val ctx = ContextWrapper(null)

            assertNull(store.consentNeeded(ctx))
            assertEquals("/models", store.fetch(ctx).await())
            assertEquals(1, platform.ensures)
        }
}
