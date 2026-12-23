package dev.burooj.cockpitradio.contract.fakes

import dev.burooj.cockpitradio.contract.DataCollector
import dev.burooj.cockpitradio.contract.DataEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow

/** Gives [all], then ends. */
class FakeCollector(
    override val id: String = "fake-data",
    override val label: String = "Fake data",
    private val all: List<DataEntry> = emptyList(),
) : DataCollector {
    override fun entries(): Flow<DataEntry> = all.asFlow()
}
