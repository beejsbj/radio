package dev.burooj.cockpitradio.contract

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/** A source of phone data, such as location. Registers like an [Engine]. Room for #123, which may extend it. */
interface DataCollector {
    /** Stable and unique. Entries are stored with it as their source. */
    val id: String

    /** The name beside its switch. */
    val label: String

    /** Collects while collected. Turning the switch off cancels this, and the collector must then stop. */
    fun entries(): Flow<DataEntry>
}

/**
 * @property happenedAt when it was true, in milliseconds since 1970.
 * @property capturedAt when the phone read it.
 * @property sensitive never sent to a provider that trains on what it gets.
 */
data class DataEntry(
    val kind: String,
    val happenedAt: Long,
    val capturedAt: Long,
    val sensitive: Boolean,
    val body: JsonObject,
)
