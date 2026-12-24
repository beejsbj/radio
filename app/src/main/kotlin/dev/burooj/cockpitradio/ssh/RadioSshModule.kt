package dev.burooj.cockpitradio.ssh

import android.content.Context
import android.os.Environment
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.burooj.cockpitradio.adb.AdbClientManager
import dev.burooj.cockpitradio.adb.AndroidKeystoreAdbKeyCipher
import dev.burooj.cockpitradio.adb.FileAdbKeyBlobStore
import dev.burooj.cockpitradio.shell.RadioShellAccess
import dev.burooj.cockpitradio.shell.ShellAccess
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

class SharedStorageSshFiles
    @Inject
    constructor(
        private val adb: AdbClientManager,
    ) : SshFiles {
        override val home: File
            get() = Environment.getExternalStorageDirectory()

        override fun isAllowed(): Boolean = Environment.isExternalStorageManager()

        override suspend fun allow() {
            adb.grantAllFilesAccess()
        }
    }

@Module
@InstallIn(SingletonComponent::class)
abstract class RadioSshModule {
    @Binds
    abstract fun bindSshControl(impl: RadioSsh): SshControl

    @Binds
    abstract fun bindSshLifecycle(impl: RadioSsh): SshLifecycle

    @Binds
    abstract fun bindSshShells(impl: RadioSshShells): SshShells

    @Binds
    abstract fun bindSshFiles(impl: SharedStorageSshFiles): SshFiles

    @Binds
    abstract fun bindShellAccess(impl: RadioShellAccess): ShellAccess

    companion object {
        @Provides
        @Singleton
        fun provideSshStore(
            @ApplicationContext context: Context,
        ): SshStore = SharedPreferencesSshStore(context)

        @Provides
        @Singleton
        fun provideSshHostKey(
            @ApplicationContext context: Context,
        ): SshHostKey =
            SshHostKey(
                FileAdbKeyBlobStore(File(context.noBackupFilesDir, "radio_ssh/host_key.enc")),
                AndroidKeystoreAdbKeyCipher("dev.burooj.cockpitradio.ssh.key"),
            )
    }
}
