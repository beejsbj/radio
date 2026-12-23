package dev.burooj.cockpitradio

import android.app.Application
import com.danielealbano.androidremotecontrolmcp.DaggerMcpApplication_HiltComponents_SingletonC
import dagger.hilt.EntryPoints
import dagger.hilt.android.internal.modules.ApplicationContextModule
import dev.burooj.cockpitradio.contract.RadioParts
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Asks the app's real Hilt component for what registered. Runs with -PradioFakes, which only lists the fake modules. */
class RegistrationTest {
    private val parts =
        EntryPoints.get(
            DaggerMcpApplication_HiltComponents_SingletonC
                .builder()
                .applicationContextModule(ApplicationContextModule(mockk<Application>(relaxed = true)))
                .build(),
            RadioParts::class.java,
        )

    @Test
    fun `two engines register from their own modules`() {
        assertTrue(parts.engines().map { it.id }.containsAll(listOf("fake-text", "fake-live")))
    }

    @Test
    fun `workers and data collectors register the same way`() {
        assertTrue(parts.workers().any { it.id == "fake-worker" })
        assertTrue(parts.collectors().any { it.id == "fake-data" })
    }
}
