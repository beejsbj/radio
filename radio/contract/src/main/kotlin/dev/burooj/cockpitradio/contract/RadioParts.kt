package dev.burooj.cockpitradio.contract

import dagger.Module
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds

/**
 * Everything that registered itself, for code Hilt can't inject into. Elsewhere inject
 * `Set<@JvmSuppressWildcards Engine>`. The sets have no order.
 *
 * To register, a module declares this and is listed in the build. No other file changes:
 * ```
 * @Module
 * @InstallIn(SingletonComponent::class)
 * object MyEngineModule {
 *     @Provides @Singleton @IntoSet
 *     fun engine(): Engine = MyEngine()
 * }
 * ```
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface RadioParts {
    fun engines(): Set<Engine>

    fun workers(): Set<Worker>

    fun collectors(): Set<DataCollector>
}

/** Lets each set be empty. */
@Module
@InstallIn(SingletonComponent::class)
internal interface EmptyPartsModule {
    @Multibinds
    fun engines(): Set<Engine>

    @Multibinds
    fun workers(): Set<Worker>

    @Multibinds
    fun collectors(): Set<DataCollector>
}
