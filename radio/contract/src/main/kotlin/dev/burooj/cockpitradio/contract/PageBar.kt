package dev.burooj.cockpitradio.contract

/** The bar at the top of a page. In a list of look-alike pages, such as chats, it is what tells one from another. */
object PageBar {
    private val passing =
        Regex(
            "(?:online|offline|(?:.+ (?:is|are) )?typing|recording.*|last seen.*|active (?:now|today|yesterday|recently|\\d.*)|" +
                "(?:\\d+ members?, )?\\d+ online|tap here for .*|connecting|updating|waiting for network|\\d{1,3} ?%?|\\d+(?::\\d\\d)+)[.… ]*",
            RegexOption.IGNORE_CASE,
        )

    /**
     * What stays the same for as long as it is the same page: everything but the lines that only say whether somebody is
     * there, what time it is or how many messages wait. When nothing else is written in the bar, those count too.
     *
     * @param texts what is written there.
     * @param icons what its icons are called.
     */
    fun steady(
        texts: List<String>,
        icons: List<String>,
    ): List<String> = texts.filterNot(passing::matches).ifEmpty { texts } + icons
}
