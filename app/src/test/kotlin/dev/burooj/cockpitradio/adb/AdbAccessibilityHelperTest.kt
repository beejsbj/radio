package dev.burooj.cockpitradio.adb

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class AdbAccessibilityHelperTest {
    @Test
    fun `does not evaluate rootProvider when pairing is inactive`() {
        AdbPairingObserver.setListener(null)
        var evaluated = false
        AdbAccessibilityHelper.inspectIfPairing {
            evaluated = true
            null
        }
        assertFalse(evaluated)
    }
}
