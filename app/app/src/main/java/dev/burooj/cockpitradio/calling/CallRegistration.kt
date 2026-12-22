package dev.burooj.cockpitradio.calling

/** One registration for one accepted start. */
internal fun interface CallRegistrar {
    fun prepare(owner: CallRegistration.Owner): CallRegistration
}

internal interface CallRegistration : AutoCloseable {
    fun start(name: String)
    suspend fun awaitAudio()

    /** Main thread callbacks for this registration only. */
    interface Owner {
        fun current(): Boolean
        fun repost()
        fun hold(held: Boolean)
        fun end()
        fun fallback()
    }
}
