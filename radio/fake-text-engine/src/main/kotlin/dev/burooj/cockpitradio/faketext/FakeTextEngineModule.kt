package dev.burooj.cockpitradio.faketext

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.burooj.cockpitradio.contract.Engine
import dev.burooj.cockpitradio.contract.fakes.FakeEngine
import javax.inject.Singleton

/** Registers an engine that takes finished words and repeats them. */
@Module
@InstallIn(SingletonComponent::class)
object FakeTextEngineModule {
    @Provides
    @Singleton
    @IntoSet
    fun engine(): Engine = FakeEngine(id = "fake-text", label = "Fake text")
}
