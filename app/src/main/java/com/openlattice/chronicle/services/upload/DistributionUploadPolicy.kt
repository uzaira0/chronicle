package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.capability.DistributionModulePolicy
import com.openlattice.chronicle.collection.state.dedicatedModuleTables
import com.openlattice.chronicle.collection.state.SharedUsageDisposition
import com.openlattice.chronicle.collection.state.sharedUsageDisposition
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.storage.UploadQueueTable

/** A module this distribution does not support keeps its queue; it is never sent. */
internal object DistributionUploadPolicy {
    val held: Set<AndroidCollectionSource> get() = AndroidCollectionSource.entries.filterNot(DistributionModulePolicy::supports).toSet()
    val sharedHeld: Set<AndroidCollectionSource> get() = held.filterTo(linkedSetOf()) { it in setOf(AndroidCollectionSource.USAGE_EVENTS,
        AndroidCollectionSource.DEVICE_LIFECYCLE, AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS, AndroidCollectionSource.USER_IDENTIFICATION) }
    val heldSensorTypes: List<String> get() = held.mapNotNull { it.sensorType?.name }

    fun allows(module: AndroidCollectionSource): Boolean = module !in held
    fun holds(event: ExtractedUsageEvent): Boolean = sharedHeld.any {
        sharedUsageDisposition(it, event) != SharedUsageDisposition.KEEP
    }
    fun allows(table: UploadQueueTable): Boolean =
        dedicatedModuleTables.entries.firstOrNull { it.value == table }?.let { allows(it.key) } ?: true
}
