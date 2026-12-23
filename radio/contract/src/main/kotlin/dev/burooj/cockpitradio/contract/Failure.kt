package dev.burooj.cockpitradio.contract

/**
 * Something went wrong. Failures are values carried in results and events; nothing in this module reports one by
 * throwing. A cancellation or a "no" is never a [Failure].
 *
 * @property message one plain sentence, fit to be shown or spoken.
 */
data class Failure(
    val kind: Kind,
    val message: String,
) {
    /** Only what a caller reacts to differently. Everything else is [OTHER]. */
    enum class Kind {
        /** The network, or the machine at the other end, can't be reached. */
        OFFLINE,

        /** The account is empty or the spending limit is reached. */
        NO_CREDIT,

        /** A permission, key or sign-in is missing. */
        NOT_ALLOWED,

        /** No such tool, or it isn't available right now. */
        NOT_FOUND,

        /** The arguments are wrong, or a call ID was used again with other arguments. */
        BAD_REQUEST,

        /** The target moved or changed since it was chosen, and nothing was done. Look again. */
        CHANGED,

        /** It may or may not have happened. Check before repeating it, and don't say "not sent". */
        UNCLEAR,

        OTHER,
    }
}

/** Whether something can be used right now. */
sealed interface Availability {
    /** @property using what does the work, such as the decision model's name, when the screen should show it. */
    data class Ready(
        val using: String? = null,
    ) : Availability

    /** @property why a few words for the screen, such as "no credit". */
    data class Unavailable(
        val why: String,
    ) : Availability
}
