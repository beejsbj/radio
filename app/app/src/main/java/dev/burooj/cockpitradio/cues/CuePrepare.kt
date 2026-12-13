package dev.burooj.cockpitradio.cues

/**
 * Have the cues in memory: what is rendered already, then whatever rendering adds. [publish] gets
 * each map as it is known.
 */
suspend fun prepareClips(
    load: suspend () -> Map<String, Clip>,
    render: suspend () -> List<String>,
    publish: (Map<String, Clip>) -> Unit,
) {
    publish(load())
    if (render().isNotEmpty()) publish(load())
}
