package com.openlattice.chronicle.collection.lifecycle

import android.content.Context
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.sink.LifecycleEventSink
import com.openlattice.chronicle.collection.state.CollectionGate
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.services.upload.recordForExpectedOwner
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.nextQueueWriteTimestamp
import com.openlattice.chronicle.services.lifecycle.RoomLifecycleDedupeStore
import com.openlattice.chronicle.services.lifecycle.LifecycleReadings
import com.openlattice.chronicle.services.lifecycle.persistLifecycleEntries

/**
 * Holds one app-scoped [DeviceLifecycleCollectionModule] per snapshot owner and constructs
 * it with its production seams (refactor plan §8.2 step 1–11).
 *
 * **Why a holder, not an `object` field of `Context`.** The module must carry mutable
 * diagnostics that accumulate across broadcasts — the dropped-duplicate counter and the
 * last-event marker. A fresh module per `recordAsync` call would reset that counter
 * every broadcast, so exactly one shared instance is needed. At the same time, design
 * §1C / refactor plan §6.1 guardrail 2 forbid storing an Android `Context` in a
 * singleton field. This holder resolves the tension: it builds the module **lazily on
 * first use** from the application `Context`, wires its seams (each of which resolves
 * the `Context` it needs at construction and keeps only a `Context`-free handle), and
 * then holds only the module — never a `Context`.
 *
 * The seams wired here mirror the legacy `DeviceLifecycleEventRecorder.recordNow`
 * exactly:
 *  - persistence → [LifecycleEventSink], whose writer puts each change row in its data type's queue
 *    (`persistLifecycleEntries`: Battery, Connection Status, Settings History, System Events);
 *  - dedupe → Room state committed with the queue entry;
 *  - enrollment check → `EnrollmentSettings.getParticipationStatus() == ENROLLED`;
 *
 */
public object DeviceLifecycleModuleHolder {

    private val modules = mutableMapOf<AndroidCollectionSource, DeviceLifecycleCollectionModule>()

    public fun get(context: Context, source: AndroidCollectionSource): DeviceLifecycleCollectionModule =
        synchronized(modules) { modules.getOrPut(source) { build(context.applicationContext, source) } }

    private fun build(appContext: Context, source: AndroidCollectionSource): DeviceLifecycleCollectionModule {
        val db = ChronicleDb.getInstance(appContext)
        return DeviceLifecycleCollectionModule(
            sink = LifecycleEventSink(
                db.queueEntryData(),
                persistenceGuard = ResearchPersistenceGate.guard(appContext, source),
                writeEntries = { persistLifecycleEntries(db, it, LifecycleReadings(appContext)) },
            ),
            dedupeStore = RoomLifecycleDedupeStore(db),
            enrolled = {
                EnrollmentSettings(appContext).getParticipationStatus() == ParticipationStatus.ENROLLED &&
                    CollectionGate.collects(appContext, source)
            },
            serializeQueueEntry = { data -> JsonSerializer.serializeQueueEntry(data) },
            nextWriteTimestamp = { wallClockMillis -> db.nextQueueWriteTimestamp(wallClockMillis) },
            captureLossRecorder = {
                val owner = ResearchPersistenceGate.captureOwner(appContext)
                fun(code: String, count: Int) = recordForExpectedOwner(appContext, owner,
                    LocalUploadModuleFamily.USAGE_LIFECYCLE, LocalOperationalIssue.valueOf(code), count)
            },
        )
    }
}
