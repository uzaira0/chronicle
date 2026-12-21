package com.openlattice.chronicle.collection.sink

import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.state.CollectionPersistenceGuard
import com.openlattice.chronicle.collection.state.SINK_PERSISTENCE_REFUSAL
import com.openlattice.chronicle.collection.state.writeObservation
import com.openlattice.chronicle.storage.InAppSectionSampleDao
import com.openlattice.chronicle.storage.InAppSectionSampleEntry
import com.openlattice.chronicle.storage.NotificationSampleDao
import com.openlattice.chronicle.storage.NotificationSampleEntry
import com.openlattice.chronicle.storage.SharedDeviceUseSampleDao
import com.openlattice.chronicle.storage.SharedDeviceUseSampleEntry
import com.openlattice.chronicle.storage.SystemEventSampleDao
import com.openlattice.chronicle.storage.SystemEventSampleEntry

/**
 * The writers of the four queues the separated data types added (19 Dec), each mirroring [ConnectivityStateSampleSink]:
 * admission by its own type's guard, rows inside a capture window refused, duplicate ids ignored by the DAO.
 */
public open class QueueRowSink<T : Any>(
    private val persistenceGuard: CollectionPersistenceGuard,
    private val timeOf: (T) -> String,
    private val insert: (List<T>) -> Unit,
    private val depth: () -> Int,
) : CollectionSink {
    public fun captureAdmission(): CollectionPersistenceGuard = persistenceGuard.capture()

    public open fun write(samples: List<T>): ModuleResult {
        if (samples.isEmpty()) return ModuleResult.Ok(items = 0)
        return persistenceGuard.writeObservation(SINK_PERSISTENCE_REFUSAL) {
            persistenceGuard.insertOutsideCaptureWindows(samples, timeOf, insert)
        }
    }

    public open fun queueDepth(): Int = depth()
}

public class SystemEventSampleSink(dao: SystemEventSampleDao, guard: CollectionPersistenceGuard = CollectionPersistenceGuard.ALLOW) :
    QueueRowSink<SystemEventSampleEntry>(guard, { it.timestamp }, dao::insertAll, dao::count)

public class InAppSectionSampleSink(dao: InAppSectionSampleDao, guard: CollectionPersistenceGuard = CollectionPersistenceGuard.ALLOW) :
    QueueRowSink<InAppSectionSampleEntry>(guard, { it.timestamp }, dao::insertAll, dao::count)

public class NotificationSampleSink(dao: NotificationSampleDao, guard: CollectionPersistenceGuard = CollectionPersistenceGuard.ALLOW) :
    QueueRowSink<NotificationSampleEntry>(guard, { it.timestamp }, dao::insertAll, dao::count)

public class SharedDeviceUseSampleSink(dao: SharedDeviceUseSampleDao, guard: CollectionPersistenceGuard = CollectionPersistenceGuard.ALLOW) :
    QueueRowSink<SharedDeviceUseSampleEntry>(guard, { it.appliesFrom }, dao::insertAll, dao::count)
