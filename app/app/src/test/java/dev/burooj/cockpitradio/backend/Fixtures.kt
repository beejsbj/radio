package dev.burooj.cockpitradio.backend

/** The contract fixtures (contract/fixtures/v0): scripted by the cockpit plugin's tests, or captured live. */
object Fixtures {
    fun read(name: String): String =
        Fixtures::class.java.classLoader!!.getResourceAsStream("v0/$name")
            ?.bufferedReader()?.readText()
            ?: error("missing fixture v0/$name: run the plugin tests with COCKPIT_RECORD_FIXTURES=1")
}
