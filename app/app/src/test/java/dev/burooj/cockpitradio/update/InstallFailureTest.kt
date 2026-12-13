package dev.burooj.cockpitradio.update

import android.content.pm.PackageInstaller
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What each status Android reports for an install session means for Burooj, in words. */
class InstallFailureTest {
    private fun say(status: Int, message: String? = null) = installFailure(status, message)!!.message

    @Test fun `success is not a failure`() {
        assertNull(installFailure(PackageInstaller.STATUS_SUCCESS, null))
    }

    @Test fun `each refusal says what happened and what to do, with Android's own words kept`() {
        assertTrue("different key" in say(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE))
        assertTrue("Install unknown apps" in say(PackageInstaller.STATUS_FAILURE_BLOCKED, "INSTALL_FAILED_USER_RESTRICTED"))
        assertTrue("INSTALL_FAILED_USER_RESTRICTED" in say(PackageInstaller.STATUS_FAILURE_BLOCKED, "INSTALL_FAILED_USER_RESTRICTED"))
        assertTrue("cancelled" in say(PackageInstaller.STATUS_FAILURE_ABORTED))
        assertTrue("space" in say(PackageInstaller.STATUS_FAILURE_STORAGE))
        assertTrue("valid" in say(PackageInstaller.STATUS_FAILURE_INVALID))
        assertTrue("couldn't install" in say(PackageInstaller.STATUS_FAILURE))
    }

    @Test fun `a session that can't be started is said in words, never as a server error`() {
        val refused = installStartFailure(SecurityException("not allowed")).message
        assertTrue(refused, "Install unknown apps" in refused)
        val limit = installStartFailure(IllegalStateException("Too many active sessions")).message
        assertTrue(limit, "couldn't start the install" in limit && "Too many active sessions" in limit)
        assertTrue("space" in installStartFailure(java.io.IOException("disk full")).message)
        for (e in listOf(SecurityException("x"), IllegalStateException("x"), IllegalArgumentException("x"), java.io.IOException("x"))) {
            assertTrue("update server" !in installStartFailure(e).message)
        }
    }

    @Test fun `what is copied into the install session must have the published checksum`() {
        val published = "ab".repeat(32)
        assertNull("the same checksum, in either case", checksumFailure(published, published))
        assertNull(checksumFailure(published, published.uppercase()))
        val other = checksumFailure(published, "cd".repeat(32))!!
        assertTrue(other.message, "installed nothing" in other.message)
        assertTrue("no checksum at all is not a match", checksumFailure(published, null) != null)
        assertTrue(checksumFailure(published, "") != null)
    }
}
