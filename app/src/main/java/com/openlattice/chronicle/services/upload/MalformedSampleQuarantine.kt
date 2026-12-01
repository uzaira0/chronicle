package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.collection.state.currentAppVersion
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LocalDataQuarantineEntity
import com.openlattice.chronicle.storage.UploadDiagnosticEntity
import com.openlattice.chronicle.storage.UploadServerEntity
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** Keeps the original record before a cursor or successful batch may pass it. */
internal fun quarantineMalformedSample(
    db: ChronicleDb,
    server: UploadServerEntity,
    sample: MalformedSample,
    reportOlderHolds: Boolean = true,
    onInserted: (String) -> Unit = {},
) {
    val now = OffsetDateTime.now()
    val scopedSourceId = "${server.id}:${server.createdAt}:${sample.sourceId}"
    db.runInTransaction {
        if (reportOlderHolds && captureHoldReason(sample.reason, false) != null) importHeldCaptureDiagnostics(db, server, now)
        val inserted = db.localDataQuarantineDao().insert(LocalDataQuarantineEntity(
            id = "${sample.sourceTable}:$scopedSourceId",
            sourceTable = sample.sourceTable,
            sourceId = scopedSourceId,
            studyId = server.studyId,
            participantId = server.participantId,
            randomDeviceId = server.sourceRandomDeviceId,
            rawData = sample.rawData,
            reason = sample.reason,
            createdAt = now.toString(),
            settingsVersion = sample.settingsVersion,
            httpStatus = sample.httpStatus,
            appVersion = currentAppVersion(),
        ))
        if (inserted != -1L) {
            val archiveId = "${sample.sourceTable}:$scopedSourceId"
            onInserted(archiveId)
            val holdReason = captureHoldReason(sample.reason, sample.reason == SERVER_DISCARDED_CAPTURE &&
                hasOriginalHeldAuthorization(db, archiveId))
            db.uploadDiagnosticDao().upsert(UploadDiagnosticEntity(
                id = UUID.randomUUID().toString(),
                studyId = server.studyId,
                participantId = server.participantId,
                randomDeviceId = server.sourceRandomDeviceId,
                enrollmentEpoch = "${server.id}:${server.createdAt}",
                day = LocalDate.now().toString(),
                moduleFamily = sample.family.name,
                issueCode = holdReason?.name ?: LocalOperationalIssue.SAMPLE_QUARANTINED.name,
                count = 1,
                firstOccurredAt = now.toString(),
                lastOccurredAt = now.toString(),
                httpStatus = sample.httpStatus,
                errorType = null,
            ))
        }
    }
}

/** A queued record and why the device or the server refused it. */
internal class MalformedSample(
    val sourceTable: String,
    val sourceId: String,
    val rawData: ByteArray,
    val family: LocalUploadModuleFamily,
    val reason: String = LocalOperationalIssue.SAMPLE_QUARANTINED.name,
    val httpStatus: Int? = null,
    val settingsVersion: Int? = null,
)
