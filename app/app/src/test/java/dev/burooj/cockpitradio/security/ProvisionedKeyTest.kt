package dev.burooj.cockpitradio.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.KeyStoreException

/** The one-time key drop: the file goes only once the key is safely in the vault. */
class ProvisionedKeyTest {
    @get:Rule val dir = TemporaryFolder()

    @Test fun `a key that fails to store stays in the drop file for the next start`() {
        val file = dir.newFile("provision.key").apply { writeText("cpr_abc\n") }

        val imported = ProvisionedKey.import(file) { throw KeyStoreException("keystore busy") }

        assertFalse(imported)
        assertTrue(file.exists())
    }

    @Test fun `a stored key's drop file is deleted`() {
        val file = dir.newFile("provision.key").apply { writeText("cpr_abc\n") }
        val stored = mutableListOf<String>()

        assertTrue(ProvisionedKey.import(file) { stored += it })
        assertEquals(listOf("cpr_abc"), stored)
        assertFalse(file.exists())
    }

    @Test fun `a drop file without a key is deleted and nothing is stored`() {
        val file = dir.newFile("provision.key").apply { writeText("not a key") }

        assertFalse(ProvisionedKey.import(file) { error("must not store") })
        assertFalse(file.exists())
    }
}
