package dev.burooj.cockpitradio.tools

import com.danielealbano.androidremotecontrolmcp.services.shell.ShellLifecycle
import com.danielealbano.androidremotecontrolmcp.services.shell.ShellLifecycleImpl
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.burooj.cockpitradio.contract.PhoneTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
interface ToolsModule {
    @Binds
    fun phoneTools(catalogue: ToolCatalogue): PhoneTools

    @Binds
    fun shellLifecycle(shell: ShellOutlivesServer): ShellLifecycle
}

/** What Radio needs from the moment the app starts. */
class RadioStart
    @Inject
    constructor(
        // Named so that it is made now, and its list is ready before an engine asks
        @Suppress("unused") private val tools: ToolCatalogue,
        private val notifier: QuestionNotifier,
    ) {
        fun start() {
            CoroutineScope(SupervisorJob() + Dispatchers.Default).launch { notifier.run() }
        }
    }

/**
 * The shell opens once and stays open, because the app uses it with the MCP server stopped. Upstream closes it, and
 * kills every command, when the server stops. A command an outside client is waiting for still ends then, with its
 * request; one it left in the background runs to its time limit.
 */
@Singleton
class ShellOutlivesServer
    @Inject
    constructor(
        private val shell: ShellLifecycleImpl,
    ) : ShellLifecycle {
        private val opened = AtomicBoolean()

        override fun onServerStart() {
            if (opened.compareAndSet(false, true)) shell.onServerStart()
        }

        override fun onServerStopping() = Unit

        override fun onServerStop() = Unit
    }
