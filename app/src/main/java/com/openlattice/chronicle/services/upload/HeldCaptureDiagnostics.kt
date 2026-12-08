package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.collection.AndroidCaptureHoldReason
import com.openlattice.chronicle.collection.state.AMBIGUOUS_CAPTURE_CLOCK
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LifecycleStateEntity
import com.openlattice.chronicle.storage.UploadDiagnosticEntity
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.UploadServerEntity
import java.time.OffsetDateTime
import java.util.UUID

internal fun heldCaptureCounts(db: ChronicleDb, server: UploadServerEntity): Map<String, Int> =
    db.localDataQuarantineDao().captureHoldCounts(server.studyId, server.participantId, server.sourceRandomDeviceId,
        "${server.id}:${server.createdAt}:", listOf(SERVER_DISCARDED_CAPTURE, AMBIGUOUS_CAPTURE_CLOCK))
        .groupingBy { captureHoldReason(it.reason, it.hasOriginalAuthorization)?.name ?: it.reason }
        .fold(0) { total, group -> total + group.count }

internal fun captureHoldReason(reason: String, hasOriginalAuthorization: Boolean): AndroidCaptureHoldReason? = when (reason) {
    SERVER_DISCARDED_CAPTURE -> if (hasOriginalAuthorization) AndroidCaptureHoldReason.SERVER_REFUSED_CAPTURE
        else AndroidCaptureHoldReason.ORIGINAL_AUTHORIZATION_MISSING
    else -> null
}

/** Report older holds once, before the first new hold or upload for this enrollment. */
internal fun importHeldCaptureDiagnostics(db: ChronicleDb, server: UploadServerEntity, observedAt: OffsetDateTime) {
    val epoch = "${server.id}:${server.createdAt}"
    val key = "capture_hold_diagnostics:$epoch"
    db.runInTransaction {
        val lifecycle = db.lifecycleStateDao()
        if (lifecycle.get(key) != null) return@runInTransaction
        heldCaptureCounts(db, server).forEach { (reason, count) ->
            db.uploadDiagnosticDao().upsert(UploadDiagnosticEntity(
                id = UUID.randomUUID().toString(), studyId = server.studyId, participantId = server.participantId,
                randomDeviceId = server.sourceRandomDeviceId, enrollmentEpoch = epoch, day = observedAt.toLocalDate().toString(),
                moduleFamily = LocalUploadModuleFamily.LOCAL_STORE.name,
                issueCode = if (reason == AMBIGUOUS_CAPTURE_CLOCK) LocalOperationalIssue.SAMPLE_QUARANTINED.name else reason,
                count = count,
                firstOccurredAt = observedAt.toString(), lastOccurredAt = observedAt.toString(), httpStatus = null, errorType = null,
            ))
        }
        lifecycle.upsert(LifecycleStateEntity(key, "1", observedAt.toInstant().toEpochMilli()))
    }
}

internal fun hasOriginalHeldAuthorization(db: ChronicleDb, id: String): Boolean =
    db.uploadQueueEvidenceDao().get(UploadQueueTable.QUARANTINE.name, listOf(id)).singleOrNull()
        ?.let { it.settingsVersion != null && it.decisionSeq != null } == true
