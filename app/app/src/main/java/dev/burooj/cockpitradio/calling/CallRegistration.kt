package dev.burooj.cockpitradio.calling

/** One registration for one accepted start. */
internal fun interface CallRegistrar {
    fun prepare(owner: CallRegistration.Owner): CallRegistration
}

internal interface CallRegistration : AutoCloseable {
    fun start(name: String)
    suspend fun awaitAudio()

    /** Take the call out of Telecom and carry on through [Owner.fallback]. The call goes on, or ends if Telecom won't let go. */
    fun release()

    /** Main thread callbacks for this registration only. */
    interface Owner {
        fun current(): Boolean
        fun repost()
        fun hold(held: Boolean)
        fun end()
        fun fallback()
    }
}
