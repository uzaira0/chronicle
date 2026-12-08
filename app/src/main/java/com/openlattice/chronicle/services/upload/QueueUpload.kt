package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.services.enrollment.enqueueEnrollmentStatusRefresh

import android.content.Context
import android.util.Log
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.api.CollectedUploadHeaders
import com.openlattice.chronicle.collection.state.AMBIGUOUS_CAPTURE_CLOCK
import com.openlattice.chronicle.collection.state.CollectionAckRetryQueue
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.collection.state.WindowDecision
import com.openlattice.chronicle.collection.state.heldSampleIds
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.serialization.ChronicleCallException
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UploadQueueEvidence
import com.openlattice.chronicle.storage.captureClockEvidence
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.storage.UploadSizeRejection
import com.openlattice.chronicle.storage.insertOwnedDay
import com.openlattice.chronicle.storage.serializeMalformedRow
import java.lang.reflect.Type
import java.net.HttpURLConnection
import java.time.OffsetDateTime
import java.util.UUID
import retrofit2.HttpException

internal const val MAX_SQL_BIND_PARAMETERS = 900

/** One local queue as the upload loop sees it: what to select, how to send it, how to settle it. */
internal interface QueueStream<T : Any, D : Any> {
    val table: UploadQueueTable
    val elementType: Type
    val batchRows: Int get() = QueueUpload.DEFAULT_BATCH_ROWS

    fun next(limit: Int): List<T>

    /** The queue row that carries the item; it keys the capture evidence. */
    fun rowId(item: T): String
    fun toWire(item: T): D

    /** The server's per-row receipt, or null when a 2xx accepts the whole body. */
    fun post(headers: Map<String, String>, body: CollectedUploadBody<D>): UploadReceipt?

    /** Runs inside the acknowledgment transaction. Only accepted items can settle queued copies. */
    fun remove(done: List<T>, accepted: List<T>)
    fun wireId(row: D): UUID = error("${table.name} uploads have no row receipts")
    fun quarantineId(item: T): String = rowId(item)
    fun raw(item: T): ByteArray = serializeMalformedRow(item)

    /** Runs inside the acknowledgment transaction with the rows the server accepted. */
    fun delivered(items: List<T>) = Unit
}

internal const val UNPROCESSABLE_PAYLOAD_STATUS = 422
internal const val UPLOAD_REJECTED_REASON = "UPLOAD_REJECTED"
internal const val SERVER_DISCARDED_CAPTURE = "SERVER_DISCARDED_CAPTURE"

/**
 * The upload loop for one local queue. Select a bounded batch of rows captured under one settings revision and one
 * decision sequence, POST it with both, then in one transaction remove accepted rows and quarantine discarded rows.
 * Repeat until the queue is empty, the worker stops, or the next rows wait for a decision the server has not received.
 * A lost response deletes nothing: the next attempt sends the same row identities and the server stores each once.
 */
internal class QueueUpload<T : Any, D : Any>(
    private val context: Context,
    private val db: ChronicleDb,
    private val server: UploadServerEntity,
    private val stream: QueueStream<T, D>,
) {
    private val table = stream.table
    private val family = uploadFamily(table)

    private data class Quarantined<T>(val row: T, val reason: String, val httpStatus: Int?)

    private inner class Outcome {
        val done = mutableListOf<T>()
        val quarantined = mutableListOf<Quarantined<T>>()
        val accepted = mutableListOf<T>()
    }

    /** What a batch was captured under; it travels in the request headers. */
    private data class Capture(val settingsVersion: Int?, val decisionSeq: Long?)

    /** @return 1 when the run failed and its rows stay queued for retry, otherwise 0. */
    // Transport, receipt and storage failures all leave the unacknowledged rows queued.
    @Suppress("TooGenericExceptionCaught")
    fun execute(stopped: () -> Boolean, maxBatches: Int = Int.MAX_VALUE,
                onFailure: (Exception) -> Unit = ::recordFailure): Int = try {
        drain(stopped, maxBatches)
        0
    } catch (error: Exception) {
        onFailure(error)
        1
    }

    private fun drain(stopped: () -> Boolean, maxBatches: Int) {
        repeat(maxBatches) {
            if (stopped()) return
            val selected = stream.next(stream.batchRows)
            if (selected.isEmpty()) return
            val evidence = selected.map(stream::rowId).distinct().chunked(MAX_SQL_BIND_PARAMETERS)
                .flatMap { db.uploadQueueEvidenceDao().get(table.name, it) }.associateBy { it.rowId }
            val (rows, capture) = sameCapture(selected, evidence) ?: return
            val outcome = Outcome()
            try {
                // A prior build could requeue a terminal receipt. Its original stays in the archive.
                val previousDiscards = previousDiscards(rows)
                val mapped = rows.mapNotNull { row ->
                    if (previousDiscards.isNotEmpty() && refusalArchiveId(row) in previousDiscards) {
                        outcome.done += row
                        return@mapNotNull null
                    }
                    // A row the current app cannot map is kept in quarantine rather than sent or dropped.
                    @Suppress("TooGenericExceptionCaught")
                    try {
                        row to stream.toWire(row)
                    } catch (error: Exception) {
                        Log.w(TAG, "Quarantined ${table.name} row after mapping failure", error)
                        outcome.quarantined += Quarantined(row, LocalOperationalIssue.SAMPLE_QUARANTINED.name, null)
                        null
                    }
                }
                val held = heldByCaptureWindows(mapped, evidence)
                outcome.quarantined += held.map { Quarantined(it, AMBIGUOUS_CAPTURE_CLOCK, null) }
                val sendable = if (held.isEmpty()) mapped else mapped.filterNot { it.first in held }
                if (sendable.isNotEmpty()) send(sendable, capture, outcome)
            } finally {
                acknowledge(outcome, capture, evidence)
            }
            if (outcome.accepted.isNotEmpty()) Log.i(TAG, "Uploaded ${outcome.accepted.size} ${table.name}")
        }
    }

    /**
     * The rows the one hold owner keeps on the device now: their possible capture time overlaps a pause, stop or
     * withdrawal window. They are held, never sent or dropped here; a later check-in releases them.
     */
    private fun heldByCaptureWindows(mapped: List<Pair<T, D>>, evidence: Map<String, UploadQueueEvidence>): Set<T> {
        val windows = ResearchErasureFence(context).queuedCaptureWindows()
        if (windows.empty || mapped.isEmpty()) return emptySet()
        val heldSamples = if (table == UploadQueueTable.USAGE) emptySet()
            else heldSampleIds(db, table, windows, mapped.map { stream.rowId(it.first) }.distinct())
        return mapped.filter { (row, wire) ->
            stream.rowId(row) in heldSamples || wire is ChronicleUsageEvent && windows.decide(
                wire.timestamp.toInstant().toEpochMilli(), evidence[stream.rowId(row)]?.queuedByServerMillis,
                evidence[stream.rowId(row)]?.captureClockEvidence) != WindowDecision.KEEP
        }.mapTo(hashSetOf()) { it.first }
    }

    private fun refusalArchiveId(row: T) =
        "${table.tableName}:${server.id}:${server.createdAt}:${stream.quarantineId(row)}"

    private fun previousDiscards(rows: List<T>): Set<String> =
        if (table !in RECEIPT_TABLES) emptySet()
        else rows.map(::refusalArchiveId).chunked(MAX_SQL_BIND_PARAMETERS).flatMap { ids ->
            db.localDataQuarantineDao().matchingIds(ids, SERVER_DISCARDED_CAPTURE, server.studyId, server.participantId,
                server.sourceRandomDeviceId)
        }.toHashSet()

    /**
     * The rows captured under the first row's revision and decision sequence, or null while that row waits for a
     * decision this phone has not delivered (B7): the server must judge it with the decision that covers it.
     */
    private fun sameCapture(rows: List<T>, evidence: Map<String, UploadQueueEvidence>): Pair<List<T>, Capture>? {
        fun forRow(row: T): Capture {
            val original = evidence[stream.rowId(row)]
            return Capture(original?.settingsVersion, original?.decisionSeq)
        }
        val capture = forRow(rows.first())
        val floor = CollectionAckRetryQueue.pendingDecisionFloor(db)
        if (capture.decisionSeq != null && floor != null && capture.decisionSeq >= floor) return null
        return rows.filter { forRow(it) == capture } to capture
    }

    private fun send(rows: List<Pair<T, D>>, capture: Capture, outcome: Outcome) {
        val body = CollectedUploadBody.encode(rows.map { it.second }, stream.elementType)
            ?: return split(rows, capture, outcome, UploadSizeRejection.SINGLE_SAMPLE_EXCEEDS_REQUEST_BUDGET.name, null)
        val receipt = try {
            stream.post(CollectedUploadHeaders(server.sourceRandomDeviceId, server.apiKey, capture.settingsVersion,
                capture.decisionSeq).toMap(), body)
        } catch (error: HttpException) {
            return refused(rows, capture, outcome, error, error.code())
        } catch (error: ChronicleCallException) {
            return refused(rows, capture, outcome, error, error.code)
        }
        if (receipt == null) {
            outcome.done += rows.map { it.first }
            outcome.accepted += rows.map { it.first }
            return
        }
        val byId = rows.associateBy { stream.wireId(it.second) }
        // A short or malformed receipt throws here, before any row is removed.
        receipt.validateSubmitted(byId.keys)
        // A receipt gives no reason for a discard. Hold its original bytes for recovery without retrying it.
        outcome.quarantined += receipt.discardedIds.map { Quarantined(byId.getValue(it).first, SERVER_DISCARDED_CAPTURE, null) }
        outcome.done += receipt.acceptedIds.map { byId.getValue(it).first }
        outcome.accepted += receipt.acceptedIds.map { byId.getValue(it).first }
    }

    /**
     * A body the server refused for its size, or a 400 naming a defect in a row (the row-level code), is split;
     * any other HTTP failure, a request-level 400 included, fails the run and keeps every row queued. A 400 that lists
     * the refused rows by id (`rejectedRows`, the sensor and battery receipts) quarantines exactly those, each with the
     * server's reason, and sends the rest again. A 403 is the server refusing this enrollment (withdrawn, not enrolled,
     * a required module declined, collection unavailable): the status poll runs now, and a hard stop it reports clears
     * the queue.
     */
    private fun refused(rows: List<Pair<T, D>>, capture: Capture, outcome: Outcome, error: Exception, status: Int) {
        when (status) {
            HttpURLConnection.HTTP_ENTITY_TOO_LARGE -> split(rows, capture, outcome,
                UploadSizeRejection.SERVER_LIMIT_BELOW_CLIENT_CONTRACT.name, status)
            HttpURLConnection.HTTP_BAD_REQUEST -> {
                val body = serverErrorBody(error)
                if (serverErrorCode(body) != UploadLimits.UPLOAD_ROW_REJECTED_CODE) throw error
                val named = namedRefusals(rows, body)
                if (named == null) split(rows, capture, outcome, UPLOAD_REJECTED_REASON, status)
                else refuseNamed(rows, named, capture, outcome, status)
            }
            HttpURLConnection.HTTP_FORBIDDEN -> {
                enqueueEnrollmentStatusRefresh(context)
                throw error
            }
            else -> throw error
        }
    }

    /** The rows a refusal names, by their own ids, with the server's reason; null when it names none of this batch. */
    private fun namedRefusals(rows: List<Pair<T, D>>, body: String?): Map<T, String>? {
        val refused = rejectedUploadRows(body)?.takeIf { it.isNotEmpty() } ?: return null
        if (table !in RECEIPT_TABLES) return null
        val byId = rows.associateBy { stream.wireId(it.second) }
        // An id this batch did not send breaks the contract: split as for an unnamed refusal.
        return refused.associate { (id, reason) -> (byId[id]?.first ?: return null) to reason }
    }

    /** Quarantines exactly the named rows and sends the others again: the server stored none of the batch. */
    private fun refuseNamed(rows: List<Pair<T, D>>, named: Map<T, String>, capture: Capture, outcome: Outcome, status: Int) {
        named.forEach { (row, reason) -> outcome.quarantined += Quarantined(row, reason, status) }
        val rest = rows.filterNot { it.first in named }
        if (rest.isNotEmpty()) send(rest, capture, outcome)
    }

    /** Halves a refused or oversized body; a single refused row moves to quarantine. */
    private fun split(rows: List<Pair<T, D>>, capture: Capture, outcome: Outcome, reason: String, status: Int?) {
        if (rows.size == 1) {
            outcome.quarantined += Quarantined(rows.single().first, reason, status)
            return
        }
        rows.chunked((rows.size + 1) / 2).forEach { send(it, capture, outcome) }
    }

    private fun acknowledge(outcome: Outcome, capture: Capture, evidence: Map<String, UploadQueueEvidence>) {
        if (outcome.done.isEmpty() && outcome.quarantined.isEmpty()) return
        db.runInTransaction {
            outcome.quarantined.forEach { (row, reason, httpStatus) ->
                val captureHold = reason == SERVER_DISCARDED_CAPTURE || reason == AMBIGUOUS_CAPTURE_CLOCK
                // A refused row may be sent again under a later server release, with the authorization it was captured under.
                val resendable = reason.startsWith(UPLOAD_REJECTED_REASON)
                quarantineMalformedSample(db, server, table, stream.quarantineId(row), stream.raw(row),
                    metadata = MalformedSampleQuarantine(reason = reason, httpStatus = httpStatus, settingsVersion = capture.settingsVersion,
                    reportOlderHolds = captureHold &&
                        ResearchErasureFence(context).canReportPreviouslyHeldCaptures), onInserted = { archiveId ->
                        if (captureHold || resendable) db.uploadQueueEvidenceDao().put(listOf(
                            evidence[stream.rowId(row)]?.copy(payloadType = UploadQueueTable.QUARANTINE.name, rowId = archiveId)
                                ?: UploadQueueEvidence(UploadQueueTable.QUARANTINE.name, archiveId, capture.settingsVersion, capture.decisionSeq)))
                    })
            }
            stream.remove(outcome.done + outcome.quarantined.map { it.row }, outcome.accepted)
            if (outcome.accepted.isNotEmpty()) stream.delivered(outcome.accepted)
        }
    }

    private fun recordFailure(error: Exception) {
        Log.e(TAG, "Failed to upload ${table.name}", error)
        LocalUploadDiagnosticsStore.of(context).recordFailure(family, error)
    }

    companion object {
        private val RECEIPT_TABLES = setOf(UploadQueueTable.USAGE, UploadQueueTable.BATTERY, UploadQueueTable.SENSOR)
        private const val TAG = "QueueUpload"
        const val DEFAULT_BATCH_ROWS = 5000
    }
}

/** Deletes finished rows by ID. */
internal fun <T> deleteFinishedRows(idOf: (T) -> String, delete: (List<String>) -> Unit): (List<T>) -> Unit = { done ->
    done.map(idOf).chunked(MAX_SQL_BIND_PARAMETERS).forEach(delete)
}

/** Counts accepted rows on the day's stats and the enrollment; call inside the acknowledgment transaction. */
internal fun recordDelivered(db: ChronicleDb, server: UploadServerEntity, table: UploadQueueTable, count: Int,
                             newestSensorTimestamp: String? = null) {
    val now = OffsetDateTime.now()
    val today = now.toLocalDate().toString()
    val stats = db.uploadStatsDao()
    val servers = db.uploadServerDao()
    stats.insertOwnedDay(server, today)
    val updated = when (table) {
        UploadQueueTable.USAGE -> {
            stats.incrementUsageCount(server.id, today, count)
            servers.recordUsageUploadSuccess(server.id, now.toString(), count)
        }
        UploadQueueTable.SENSOR -> {
            stats.incrementSensorCount(server.id, today, count)
            servers.recordSensorUploadSuccess(server.id, now.toString(), newestSensorTimestamp, count)
        }
        UploadQueueTable.BATTERY -> {
            stats.incrementBatteryCount(server.id, today, count)
            servers.recordBatteryUploadSuccess(server.id, now.toString(), count)
        }
        else -> return
    }
    check(updated == 1) { "Upload acknowledgment lost its enrollment owner" }
}
