package dev.burooj.cockpitradio.wake

import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.burooj.cockpitradio.contract.Engine
import dev.burooj.cockpitradio.home.RadioSessionHost
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import javax.inject.Singleton

/** Connects wake listening to Radio's conversation. */
@Module
@InstallIn(SingletonComponent::class)
object WakeConversation {
    @Provides
    @Singleton
    fun target(
        engines: Set<@JvmSuppressWildcards Engine>,
        host: Lazy<RadioSessionHost>,
    ): WakeTarget =
        object : WakeTarget {
            override val botNames: Flow<List<String>> =
                if (engines.isEmpty()) {
                    flowOf(emptyList())
                } else {
                    combine(engines.map { it.bots }) { all -> all.flatMap { bots -> bots.map { it.name } }.distinct() }
                }

            override fun woken(name: String) = host.get().startByName(name)
        }
}
