package dev.burooj.cockpitradio.ssh

import org.apache.sshd.common.util.OsUtils
import org.apache.sshd.common.util.io.PathUtils
import org.apache.sshd.common.util.security.SecurityUtils
import org.apache.sshd.common.util.security.bouncycastle.BouncyCastleSecurityProviderRegistrar
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.File
import java.security.Provider
import javax.crypto.Cipher
import javax.crypto.Mac

/** Prepares the SSH library for Android. Call it before anything else of that library is used. */
internal object SshRuntime {
    fun prepare(home: File) {
        // Read once, when the library first needs cryptography.
        System.setProperty(SecurityUtils.SECURITY_PROVIDER_REGISTRARS, BundledBouncyCastle::class.java.name)
        OsUtils.setCurrentUser(USER)
        PathUtils.setUserHomeFolderResolver { home.toPath() }
        OsUtils.setCurrentWorkingDirectoryResolver { home.toPath() }
    }

    private const val USER = "radio"
}

/**
 * Gives the SSH library the Bouncy Castle that Radio ships. Android has its own, cut down one under the same name, with
 * no Ed25519, and the library would pick that. Swapping the phone's provider would do too, but for the whole app.
 */
class BundledBouncyCastle : BouncyCastleSecurityProviderRegistrar() {
    private val provider by lazy { BouncyCastleProvider() }

    override fun getSecurityProvider(): Provider = provider

    override fun isNamedProviderUsed(): Boolean = false

    /** Android's own ciphers use the processor's encryption instructions, and are many times faster. */
    override fun getDefaultSecurityEntitySupportValue(entityType: Class<*>): String =
        if (Cipher::class.java.isAssignableFrom(entityType) || Mac::class.java.isAssignableFrom(entityType)) {
            NO_OPTIONS_VALUE
        } else {
            super.getDefaultSecurityEntitySupportValue(entityType)
        }

    private companion object {
        const val NO_OPTIONS_VALUE = "none"
    }
}
