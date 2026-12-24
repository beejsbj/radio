package dev.burooj.cockpitradio.wake

/** Whether Radio should be listening for its name, and what its notification says. */
object WakePolicy {
    data class Now(
        val whenToListen: WakeWhen,
        val headsetOrCar: Boolean,
        val micAllowed: Boolean,
        val notificationShown: Boolean,
        /** A conversation has the microphone. */
        val talking: Boolean,
        val modelReady: Boolean,
    )

    enum class Act {
        LISTEN,

        /** Keep the notification, and the right to the microphone that comes with it, but don't listen. */
        WAIT,

        /** Nothing to wait for. */
        STOP,
    }

    fun decide(now: Now): Act =
        when {
            now.whenToListen == WakeWhen.OFF || !now.micAllowed -> Act.STOP

            // Never listen without saying so.
            !now.notificationShown -> Act.STOP

            now.talking || !now.modelReady -> Act.WAIT

            now.whenToListen == WakeWhen.HEADSET && !now.headsetOrCar -> Act.WAIT

            else -> Act.LISTEN
        }
}
