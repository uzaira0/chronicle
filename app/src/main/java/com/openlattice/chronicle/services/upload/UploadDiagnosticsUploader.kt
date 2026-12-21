package com.openlattice.chronicle.services.upload

import android.content.Context
import android.util.Log
import com.openlattice.chronicle.api.CollectedUploadHeaders
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.state.CollectionGate
import com.openlattice.chronicle.collection.state.CollectionLoopStore
import com.openlattice.chronicle.collection.AndroidReleaseDiagnostics
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.time.ServerClock
import com.openlattice.chronicle.utils.recoverCallFailure
import java.time.OffsetDateTime
import java.util.UUID

private const val UPLOAD_DIAGNOSTICS_TAG = "UploadDiagnosticsUploader"

internal fun ChronicleDb.diagnosticsAllowed(): Boolean =
    CollectionLoopStore(collectionModuleStateDao()).collects(AndroidCollectionSource.UPLOAD_DIAGNOSTICS)

/** Uploads previously recorded failures without recursively recording its own failures. */
internal class UploadDiagnosticsUploader(private val context: Context, private val db: ChronicleDb) {
    fun execute(onFailure: (Exception) -> Unit = {}): Int =
        ResearchPersistenceGate.runIfEnrolled(context) { executeActive(onFailure) } ?: 0

    private fun executeActive(onFailure: (Exception) -> Unit): Int {
        if (!CollectionGate.collects(context, AndroidCollectionSource.UPLOAD_DIAGNOSTICS)) return 0
        val server = exactActiveEnrollmentServer(context, db) ?: return 0
        val store = LocalUploadDiagnosticsStore.of(context)
        val clock = ServerClock.of(context)
        val observedAt = OffsetDateTime.now().let { now ->
            if (clock.serverUpperBoundNow() == null) now
            else clock.toServer(now.toInstant().toEpochMilli()).atOffset(now.offset)
        }
        if (ResearchErasureFence(context).canReportPreviouslyHeldCaptures) {
            importHeldCaptureDiagnostics(db, server, observedAt)
        }
        val pending = store.pending()
        val failures = if (pending.isEmpty()) 0 else uploadBatch(server, store, pending, onFailure)
        return failures + recoverCallFailure({
            val batch = db.pendingReleases(server) ?: return failures
            check(exactActiveEnrollmentServer(context, db) == server)
            val headers = CollectedUploadHeaders(server.sourceRandomDeviceId, server.apiKey).toMap()
            val api = UploadWorker.getChronicleStudyApi(server.url)
            val body = checkNotNull(CollectedUploadBody.encodeSnapshot(batch, AndroidReleaseDiagnostics::class.java))
            val (receipt, backup) = BackupResponse.read {
                api.uploadAndroidReleaseDiagnostics(UUID.fromString(server.studyId), server.participantId, headers, body).receipt
            }
            db.confirmReleases(server, batch, receipt, backup)
            0
        }) { error ->
            Log.w(UPLOAD_DIAGNOSTICS_TAG, "Release reports remain queued for retry")
            onFailure(error)
            1
        }
    }

    private fun uploadBatch(server: UploadServerEntity, store: LocalUploadDiagnosticsStore,
                            batch: List<LocalUploadIssueBucket>, onFailure: (Exception) -> Unit): Int {
        val events = store.toWireEvents(batch)
        if (events.size != batch.size) {
            val valid = events.mapTo(hashSetOf()) { it.id }
            store.quarantineMalformed(batch.mapTo(hashSetOf()) { it.id } - valid)
        }
        return recoverCallFailure({
            val headers = CollectedUploadHeaders(server.sourceRandomDeviceId, server.apiKey).toMap()
            val api = UploadWorker.getChronicleStudyApi(server.url)
            // A bounded batch of closed issue codes always fits one request.
            val body = checkNotNull(CollectedUploadBody.encode(events, AndroidUploadDiagnosticEvent::class.java))
            val (receipt, backup) = BackupResponse.read {
                api.uploadAndroidUploadDiagnostics(UUID.fromString(server.studyId), server.participantId, headers, body).receipt
            }
            // A short or malformed receipt throws here, before any row is settled.
            receipt.validateSubmitted(events.mapTo(linkedSetOf()) { UUID.fromString(it.id) })
            store.settle(receipt, backup)
            0
        }) { error ->
            Log.w(UPLOAD_DIAGNOSTICS_TAG, "Upload diagnostics remain queued for retry", error)
            onFailure(error)
            1
        }
    }
}
