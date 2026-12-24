package dev.burooj.cockpitradio.adb

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AdbPairingCodeDedupeTest {
    @Test
    fun `accessibility attempts each pairing code once`() {
        val attempted = mutableSetOf<String>()
        assertTrue(AdbPairingService.shouldAttemptPairingCode("123456", fromAccessibility = true, attempted))
        attempted.add("123456")
        assertFalse(AdbPairingService.shouldAttemptPairingCode("123456", fromAccessibility = true, attempted))
        assertFalse(AdbPairingService.shouldAttemptPairingCode("123 456", fromAccessibility = true, attempted))
        assertTrue(AdbPairingService.shouldAttemptPairingCode("654321", fromAccessibility = true, attempted))
    }

    @Test
    fun `manual notification reply can retry a previously attempted code`() {
        val attempted = mutableSetOf("123456")
        assertTrue(AdbPairingService.shouldAttemptPairingCode("123456", fromAccessibility = false, attempted))
    }
}
