package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.collection.state.AMBIGUOUS_CAPTURE_CLOCK
import com.openlattice.chronicle.collection.state.currentAppVersion
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LocalDataQuarantineEntity
import com.openlattice.chronicle.storage.UploadDiagnosticEntity
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.storage.UploadQueueTable
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

internal data class MalformedSampleQuarantine(
    val reason: String = LocalOperationalIssue.SAMPLE_QUARANTINED.name,
    val httpStatus: Int? = null,
    val settingsVersion: Int? = null,
    val reportOlderHolds: Boolean = true,
)

/** Keeps the original record before a cursor or successful batch may pass it. */
internal fun quarantineMalformedSample(
    db: ChronicleDb,
    server: UploadServerEntity,
    table: UploadQueueTable,
    sourceId: String,
    rawData: ByteArray,
    metadata: MalformedSampleQuarantine = MalformedSampleQuarantine(),
    onInserted: (String) -> Unit = {},
) = with(metadata) {
    val sourceTable = table.tableName
    val now = OffsetDateTime.now()
    val scopedSourceId = "${server.id}:${server.createdAt}:$sourceId"
    db.runInTransaction {
        if (reportOlderHolds && (reason.substringBefore(':') == SERVER_DISCARDED_CAPTURE || reason == AMBIGUOUS_CAPTURE_CLOCK)) {
            importHeldCaptureDiagnostics(db, server, now)
        }
        val inserted = db.localDataQuarantineDao().insert(LocalDataQuarantineEntity(
            id = "$sourceTable:$scopedSourceId",
            sourceTable = sourceTable,
            sourceId = scopedSourceId,
            studyId = server.studyId,
            participantId = server.participantId,
            randomDeviceId = server.sourceRandomDeviceId,
            rawData = rawData,
            reason = reason,
            createdAt = now.toString(),
            settingsVersion = settingsVersion,
            httpStatus = httpStatus,
            appVersion = currentAppVersion(),
        ))
        if (inserted != -1L) {
            val archiveId = "$sourceTable:$scopedSourceId"
            onInserted(archiveId)
            if (reason == PROXY_PENDING || !db.diagnosticsAllowed()) return@runInTransaction
            val holdReason = captureHoldReason(reason, reason.substringBefore(':') == SERVER_DISCARDED_CAPTURE &&
                hasOriginalHeldAuthorization(db, archiveId))
            db.uploadDiagnosticDao().upsert(UploadDiagnosticEntity(
                id = UUID.randomUUID().toString(),
                studyId = server.studyId,
                participantId = server.participantId,
                randomDeviceId = server.sourceRandomDeviceId,
                enrollmentEpoch = "${server.id}:${server.createdAt}",
                day = LocalDate.now().toString(),
                moduleFamily = uploadFamily(table).name,
                issueCode = holdReason?.name ?: LocalOperationalIssue.SAMPLE_QUARANTINED.name,
                count = 1,
                firstOccurredAt = now.toString(),
                lastOccurredAt = now.toString(),
                httpStatus = httpStatus,
                errorType = null,
            ))
        }
    }
}
