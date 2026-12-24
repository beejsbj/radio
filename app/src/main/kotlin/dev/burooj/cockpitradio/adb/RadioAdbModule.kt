package dev.burooj.cockpitradio.adb

import android.content.Context
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class RadioAdbBindsModule {
    @Binds
    @Singleton
    abstract fun bindAdbShell(impl: AdbShellBackend): AdbShell

    @Binds
    @Singleton
    abstract fun bindAdbStatusProvider(impl: AdbStatusProviderImpl): AdbStatusProvider
}

@Module
@InstallIn(SingletonComponent::class)
object RadioAdbProvidesModule {
    @Provides
    @Singleton
    fun provideAdbClientManager(
        @ApplicationContext context: Context,
    ): AdbClientManager = AdbRuntime.getManager(context)
}
