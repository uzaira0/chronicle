package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.constants.ANDROID_SYSTEM_PACKAGE
import com.openlattice.chronicle.constants.INTERACTION_BATTERY_CHARGING
import com.openlattice.chronicle.constants.INTERACTION_BATTERY_DISCHARGING
import com.openlattice.chronicle.constants.INTERACTION_BATTERY_LOW
import com.openlattice.chronicle.constants.INTERACTION_BATTERY_OKAY
import com.openlattice.chronicle.constants.INTERACTION_LOW_MEMORY
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.services.upload.recordPolicyErasureCountInTransaction
import com.openlattice.chronicle.services.lifecycle.INTERACTION_NETWORK_CONNECTED
import com.openlattice.chronicle.services.lifecycle.INTERACTION_NETWORK_DISCONNECTED
import com.openlattice.chronicle.services.lifecycle.INTERACTION_POWER_SAVE_MODE_ON
import com.openlattice.chronicle.services.lifecycle.INTERACTION_POWER_SAVE_MODE_OFF
import com.openlattice.chronicle.storage.forEachArchive
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.updateUsageData
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LocalDataQuarantineEntity
import com.openlattice.chronicle.storage.QueueEntry
import java.time.OffsetDateTime
import java.util.UUID

private val LIFECYCLE_INTERACTIONS = setOf(
    INTERACTION_BATTERY_CHARGING, INTERACTION_BATTERY_DISCHARGING,
    INTERACTION_BATTERY_LOW, INTERACTION_BATTERY_OKAY, INTERACTION_LOW_MEMORY,
    INTERACTION_NETWORK_CONNECTED, INTERACTION_NETWORK_DISCONNECTED,
    INTERACTION_POWER_SAVE_MODE_ON, INTERACTION_POWER_SAVE_MODE_OFF,
)

internal enum class SharedUsageDisposition { KEEP, ERASE, REDACT_ACTIVITY_CLASS, REDACT_USER }

internal fun sharedUsageDisposition(
    moduleId: AndroidCollectionSource,
    event: ExtractedUsageEvent,
): SharedUsageDisposition {
    val lifecycle = event.appPackageName == ANDROID_SYSTEM_PACKAGE &&
        event.interactionType in LIFECYCLE_INTERACTIONS
    return when (moduleId) {
        AndroidCollectionSource.USAGE_EVENTS ->
            if (lifecycle) SharedUsageDisposition.KEEP else SharedUsageDisposition.ERASE
        AndroidCollectionSource.DEVICE_LIFECYCLE ->
            if (lifecycle) SharedUsageDisposition.ERASE else SharedUsageDisposition.KEEP
        AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS ->
            if (!lifecycle && event.activityClass != null) SharedUsageDisposition.REDACT_ACTIVITY_CLASS
            else SharedUsageDisposition.KEEP
        AndroidCollectionSource.USER_IDENTIFICATION ->
            if (event.user.isNotEmpty()) SharedUsageDisposition.REDACT_USER else SharedUsageDisposition.KEEP
        else -> SharedUsageDisposition.KEEP
    }
}

internal fun eraseSharedUsageEvent(moduleId: AndroidCollectionSource, event: ExtractedUsageEvent): ExtractedUsageEvent? =
    when (sharedUsageDisposition(moduleId, event)) {
        SharedUsageDisposition.KEEP -> event
        SharedUsageDisposition.ERASE -> null
        SharedUsageDisposition.REDACT_ACTIVITY_CLASS -> event.copy(activityClass = null)
        SharedUsageDisposition.REDACT_USER -> event.copy(user = "")
    }

/** Runs under the caller's exclusive queue mutation and Room transaction. */
internal fun eraseSharedQueueModule(db: ChronicleDb, moduleId: AndroidCollectionSource) {
    val queue = db.queueEntryData()
    val countedEvents = hashSetOf<UUID>()
    var cursorTimestamp = Long.MIN_VALUE
    var cursorId = Long.MIN_VALUE
    while (true) {
        val page = queue.getEntriesAfter(cursorTimestamp, cursorId, 500)
        if (page.isEmpty()) break
        page.forEach { entry -> eraseSharedQueueRow(db, moduleId, entry, countedEvents) }
        val last = page.last()
        cursorTimestamp = last.writeTimestamp
        cursorId = last.id
    }
}

/** [eraseSharedQueueModule] for one queue row: rewrites or deletes it, or quarantines a row it cannot read. */
private fun eraseSharedQueueRow(
    db: ChronicleDb,
    moduleId: AndroidCollectionSource,
    entry: QueueEntry,
    countedEvents: MutableSet<UUID>,
) {
    val mapped = runCatching { JsonSerializer.deserializeQueueEntry(entry.data) }.getOrNull()
    val events = mapped?.map { it as? ExtractedUsageEvent }
    if (events == null || events.any { it == null }) {
        quarantineAmbiguousSharedRow(db, entry)
        return
    }
    var changed = false
    var erased = 0L
    val kept = mutableListOf<ExtractedUsageEvent>()
    events.filterNotNull().forEach { event ->
        val retained = eraseSharedUsageEvent(moduleId, event)
        if (retained != event) {
            changed = true
            if (event.clientEventId?.let(countedEvents::add) != false) erased++
        }
        if (retained != null) kept += retained
    }
    if (!changed) return
    if (erased > 0) recordPolicyErasureCountInTransaction(
        db, erased, LocalUploadModuleFamily.USAGE_LIFECYCLE, LocalOperationalIssue.MODULE_POLICY_ERASED,
    )
    if (kept.isEmpty()) db.queueEntryData().deleteEntry(entry)
    else db.updateUsageData(entry, JsonSerializer.serializeQueueEntry(ChronicleData(kept)))
}

private fun quarantineAmbiguousSharedRow(db: ChronicleDb, entry: QueueEntry) {
    val sourceId = "${entry.writeTimestamp}:${entry.id}"
    val server = db.uploadServerDao().getConfiguredServer()
    val inserted = db.localDataQuarantineDao().insert(LocalDataQuarantineEntity(
        id = "dataQueue:$sourceId", sourceTable = "dataQueue", sourceId = sourceId,
        studyId = server?.studyId, participantId = server?.participantId,
        randomDeviceId = server?.sourceRandomDeviceId, rawData = entry.data,
        reason = "SAMPLE_QUARANTINED", createdAt = OffsetDateTime.now().toString(),
    ))
    queueDelete(db, entry)
    if (inserted != -1L) {
        recordPolicyErasureCountInTransaction(
            db, 1L, LocalUploadModuleFamily.USAGE_LIFECYCLE,
            LocalOperationalIssue.SAMPLE_QUARANTINED,
        )
    }
}

/** Runs after live queue erasure, in the same transaction, including newly quarantined rows. */
internal fun eraseSharedQueueModuleQuarantine(db: ChronicleDb, moduleId: AndroidCollectionSource) {
    val quarantine = db.localDataQuarantineDao()
    db.forEachArchive(UploadQueueTable.USAGE) { row ->
        val mapped = runCatching { JsonSerializer.deserializeQueueEntry(row.rawData) }.getOrNull()
        val events = mapped?.map { it as? ExtractedUsageEvent }
        if (events == null || events.any { it == null }) {
            quarantine.delete(row)
        } else {
            val kept = events.filterNotNull().mapNotNull { event -> eraseSharedUsageEvent(moduleId, event) }
            if (kept.isEmpty()) quarantine.delete(row)
            else if (kept != events) {
                quarantine.update(row.copy(rawData = JsonSerializer.serializeQueueEntry(ChronicleData(kept))))
            }
        }
    }
}

private fun queueDelete(db: ChronicleDb, entry: QueueEntry) {
    db.queueEntryData().deleteEntry(entry)
}
