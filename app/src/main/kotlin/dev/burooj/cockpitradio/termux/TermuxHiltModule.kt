package dev.burooj.cockpitradio.termux

import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class TermuxBindingsModule {
    @Binds
    @Singleton
    abstract fun bindTermuxKeyStore(impl: AndroidTermuxKeyStore): TermuxKeyStore

    @Binds
    @Singleton
    abstract fun bindTermuxAddressProvider(impl: AndroidTermuxAddressProvider): TermuxAddressProvider

    @Binds
    @Singleton
    abstract fun bindTermuxRunCommandLauncher(impl: AndroidTermuxRunCommandLauncher): TermuxRunCommandLauncher
}

@Module
@InstallIn(SingletonComponent::class)
object TermuxProvidesModule {
    @Provides
    @Singleton
    fun provideTermuxConfig(): TermuxConfig = TermuxConfig()

    @Provides
    @Singleton
    fun provideTermuxSshBackend(
        keyStore: TermuxKeyStore,
        addressProvider: TermuxAddressProvider,
        launcher: TermuxRunCommandLauncher,
        config: TermuxConfig,
    ): TermuxSshBackend = TermuxSshClient(keyStore, addressProvider, launcher, config)

    @Provides
    @Singleton
    fun provideTermuxProcessManager(
        backend: TermuxSshBackend,
        config: TermuxConfig,
    ): TermuxProcessManager = TermuxProcessManager(backend, config)

    @Provides
    @Singleton
    fun provideTermuxToolContext(
        processManager: TermuxProcessManager,
        backend: TermuxSshBackend,
        config: TermuxConfig,
    ): TermuxToolContext = TermuxToolContext(processManager, backend, config)
}
