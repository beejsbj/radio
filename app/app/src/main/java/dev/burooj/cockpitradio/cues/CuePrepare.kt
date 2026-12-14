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
    // Reload even when this pass rendered nothing: another pass (the app's own, at launch) may
    // have been rendering while we waited, and finished before we looked.
    render()
    publish(load())
}
