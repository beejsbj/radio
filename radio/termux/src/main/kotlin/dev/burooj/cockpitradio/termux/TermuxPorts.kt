package dev.burooj.cockpitradio.termux

/**
 * Persistent storage for the app's SSH key pair and pinned Termux host key.
 * Implementations on Android encrypt the private key with an Android Keystore key
 * and store it under `noBackupFilesDir`. The private key must never be logged or returned to tools.
 */
interface TermuxKeyStore {
    fun loadPrivateKeyOpenSsh(): ByteArray?

    fun loadPublicKeyOpenSsh(): String?

    fun saveKeyPair(
        privateKeyOpenSsh: ByteArray,
        publicKeyOpenSsh: String,
    )

    fun loadPinnedHostKey(hostId: String): TermuxPinnedHostKey?

    fun savePinnedHostKey(
        hostId: String,
        key: TermuxPinnedHostKey,
    )
}

/**
 * Supplies candidate addresses for connecting to Termux's `sshd` on the same phone.
 * Loopback addresses come first, followed by the phone's own current addresses (e.g. Wi-Fi).
 */
interface TermuxAddressProvider {
    fun candidateHosts(): List<String>
}

/**
 * Launches Termux `RUN_COMMAND` intents and reports prerequisite status.
 */
interface TermuxRunCommandLauncher {
    fun status(): TermuxSetupStatus

    fun runCommand(script: String): TermuxRunCommandResult
}
