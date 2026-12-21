package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.services.enrollment.enqueueEnrollmentStatusRefresh

import android.content.Context
import android.util.Log
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.api.CollectedUploadHeaders
import com.openlattice.chronicle.collection.state.AMBIGUOUS_CAPTURE_CLOCK
import com.openlattice.chronicle.collection.state.enrollmentIdentity
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.collection.state.WindowDecision
import com.openlattice.chronicle.collection.state.heldSampleIds
import com.openlattice.chronicle.collection.state.archiveBurstMember
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.serialization.ChronicleCallException
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.UploadQueueEvidence
import com.openlattice.chronicle.storage.captureClockEvidence
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.storage.UploadSizeRejection
import com.openlattice.chronicle.storage.insertOwnedDay
import com.openlattice.chronicle.storage.serializeMalformedRow
import com.openlattice.chronicle.time.ServerClock
import java.lang.reflect.Type
import java.net.HttpURLConnection
import java.time.OffsetDateTime
import java.util.UUID
import retrofit2.HttpException

internal const val MAX_SQL_BIND_PARAMETERS = 900

/** Reload just the eligible saved rows, in request order, before applying the normal page limit. */
internal fun <T : Any> ChronicleDb.retryRows(
    table: UploadQueueTable,
    ids: List<String>,
    getByIds: (List<String>) -> List<T>,
    idOf: (T) -> String,
): List<T> {
    val loaded = ids.chunked(MAX_SQL_BIND_PARAMETERS).flatMap { chunk ->
        val eligible = uploadQueueEvidenceDao().sendableIds(table.name, chunk)
        if (eligible.isEmpty()) emptyList() else getByIds(eligible)
    }.associateBy(idOf)
    return ids.mapNotNull(loaded::get)
}

/** An accepted burst retains all members for replay. The server reports only how many it trimmed. */
internal data class SensorTrim<T>(val members: List<T>, val source: String, val count: Int)

@androidx.annotation.Keep
sealed interface QueueReceipt
internal class UuidReceipt(val value: UploadReceipt) : QueueReceipt

/** What the upload loop selects from one local queue. */
internal interface QueueSelection<T : Any> {
    val table: UploadQueueTable
    val batchRows: Int get() = QueueUpload.DEFAULT_BATCH_ROWS

    fun next(limit: Int): List<T>
    fun retryPage(ids: List<String>): List<T>
    fun retryOrder(rows: List<T>): List<T> = rows
    fun acceptedCopies(rows: List<T>): List<T> = emptyList()

    /** The queue row that carries the item; it keys the capture evidence. */
    fun rowId(item: T): String
    fun quarantineId(item: T): String = rowId(item)
}

/** How the upload loop sends the selected rows and reads the server's answer. */
internal interface QueueWire<T : Any, D : Any> : QueueSelection<T> {
    val elementType: Type

    fun toWire(item: T): D
    fun encode(rows: List<D>): CollectedUploadBody<D>? = CollectedUploadBody.encode(rows, elementType)
    fun replayBursts(enabled: Boolean) = Unit
    fun trimmedReadings(): List<SensorTrim<UUID>> = emptyList()
    fun rejectionOrder(): List<String> = emptyList()
    fun splitGroups(): List<Set<UUID>>? = null
    fun rejectionId(row: D): String = wireId(row).toString()

    fun post(headers: Map<String, String>, body: CollectedUploadBody<D>): QueueReceipt
    fun wireId(row: D): UUID = error("${table.name} uploads have no row receipts")
}

/** How the upload loop settles the rows the server answered for. */
internal interface QueueSettlement<T : Any> {
    /** Only a definitive receipt can settle duplicate queued copies. */
    fun remove(done: List<T>, accepted: List<T>)
    fun raw(item: T): ByteArray = serializeMalformedRow(item)

    /** Runs inside the acknowledgment transaction with the rows the server accepted. */
    fun delivered(items: List<T>) = Unit
    fun delivered(items: List<T>, count: Int) {
        check(count == items.size)
        delivered(items)
    }
}

/** One local queue as the upload loop sees it: what to select, how to send it, how to settle it. */
internal interface QueueStream<T : Any, D : Any> : QueueWire<T, D>, QueueSettlement<T>

internal const val UNPROCESSABLE_PAYLOAD_STATUS = 422
internal const val UPLOAD_REJECTED_REASON = "UPLOAD_REJECTED"
internal const val SERVER_DISCARDED_CAPTURE = "SERVER_DISCARDED_CAPTURE"

/**
 * The upload loop for one local queue. Select a bounded batch of rows captured under one settings revision and one
 * decision sequence, POST it with both, then in one transaction settle accepted rows, count proved deletions and quarantine ambiguous discards.
 * Repeat until the queue is empty, the worker stops, or the next rows wait for a decision the server has not received.
 * A lost response deletes nothing: the next attempt sends the same row identities and the server stores each once.
 */
internal class QueueUpload<T : Any, D : Any>(
    private val context: Context,
    private val db: ChronicleDb,
    private val server: UploadServerEntity,
    private val rowType: Class<T>,
    private val stream: QueueStream<T, D>,
) {
    private val table = stream.table
    private val family = uploadFamily(table)
    private val clock = ServerClock.of(context)
    private val sizes = SizeRefusals(db, server, table, clock)

    private data class Quarantined<T>(val row: T, val reason: String, val httpStatus: Int?, val sizeGroup: String? = null)

    private inner class Outcome {
        val unresolved = mutableMapOf<String, MutableList<SensorSampleEntry>>()
        val resolved = mutableSetOf<Long>()
        val trimmed = mutableListOf<SensorTrim<T>>()
        var successes = 0
        val done = mutableListOf<T>()
        val quarantined = mutableListOf<Quarantined<T>>()
        val accepted = mutableListOf<T>()
        val deleted = mutableListOf<T>()
        val counts = mutableMapOf<Pair<String, String>, Int>()
        val batches = mutableListOf<Pair<List<T>, BackupResponse?>>()

        /** A row the server proved it deleted. [firstOfBurst] counts one wire burst once, however many rows it names. */
        fun provedDeleted(row: T, reason: String, firstOfBurst: Boolean) {
            done += row
            deleted += row
            if (firstOfBurst) {
                val key = discardSource(table, row) to reason
                counts[key] = (counts[key] ?: 0) + 1
            }
        }
    }

    /** What a batch was captured under; it travels in the request headers. */
    private data class Capture(val settingsVersion: Int?, val decisionSeq: Long?)

    /** @return 1 when the run failed and its rows stay queued for retry, otherwise 0. */
    // Transport, receipt and storage failures all leave the unacknowledged rows queued.
    @Suppress("TooGenericExceptionCaught")
    fun execute(stopped: () -> Boolean, maxBatches: Int = Int.MAX_VALUE,
                onFailure: (Exception) -> Unit = ::recordFailure): Int {
        return try {
            if (!sizes.ready(ResearchErasureFence(context).queuedCaptureWindows())) return 1
            var remaining = maxBatches
            while (remaining > 0 && !stopped() && replay()) remaining--
            drain(stopped, remaining)
            0
        } catch (error: Exception) {
            onFailure(error)
            1
        }
    }

    /** Use the normal encoder and receipt validator, but never settle live rows or count a replay as a new capture. */
    private fun replay(): Boolean {
        val windows = ResearchErasureFence(context).queuedCaptureWindows()
        val page = db.replayPage(server, table, windows, minOf(stream.batchRows, 500), sizes.delayedIds()) { copy ->
            copy.row != null
        }
        val first = page.firstOrNull() ?: return false
        val capture = Capture(first.evidence.settingsVersion, first.evidence.decisionSeq)
        val originals = page.associateBy { copy ->
            val row = checkNotNull(rowType.cast(copy.row))
            check(stream.rowId(row) == copy.evidence.rowId)
            row
        }
        check(originals.size == page.size)
        val outcome = Outcome()
        stream.replayBursts(first.burst != null)
        try {
            sendGroups(originals.keys.map { it to stream.toWire(it) }, capture, outcome)
        } finally {
            stream.replayBursts(false)
            acknowledge(outcome, capture, emptyMap(), originals)
        }
        return true
    }

    private fun drain(stopped: () -> Boolean, maxBatches: Int) {
        var retry = sizes.delayedIds()
        repeat(maxBatches) {
            if (stopped()) return
            val selected = stream.retryPage(retry).ifEmpty { stream.next(stream.batchRows) }
            retry = emptyList()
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
                if (sendable.isNotEmpty()) sendGroups(sendable, capture, outcome)
            } finally {
                acknowledge(outcome, capture, evidence)
            }
            if (outcome.accepted.isNotEmpty()) {
                ServerRelease.uploadAccepted(context, server, family)
                // The server took rows from this phone: any silence the silence form measures ends here.
                SilenceForm.delivered(context)
            }
            if (outcome.successes > 0) Log.i(TAG, "Uploaded ${outcome.successes} ${table.name}")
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
        if (capture.settingsVersion == null || capture.decisionSeq == null) return null
        return rows.filter { forRow(it) == capture } to capture
    }

    private fun sendGroups(rows: List<Pair<T, D>>, capture: Capture, outcome: Outcome) {
        val groups = rows.groupBy { sizes.group(refusalArchiveId(it.first)) }
        groups.forEach { (key, group) -> if (key != null) send(group, capture, outcome) }
        groups[null]?.let { send(it, capture, outcome) }
    }

    private fun send(rows: List<Pair<T, D>>, capture: Capture, outcome: Outcome) {
        val version = checkNotNull(capture.settingsVersion)
        val sequence = checkNotNull(capture.decisionSeq)
        check(db.decisionDelivered(server, version, sequence))
        // An earlier half of a split may have put this decision on hold.
        if (db.decisionHeld(server, version, sequence)) return
        val body = stream.encode(rows.map { it.second })
            ?: return split(rows, capture, outcome, UploadSizeRejection.SINGLE_SAMPLE_EXCEEDS_REQUEST_BUDGET.name, null)
        val (reply, backup) = post(rows, capture, body, outcome) ?: return
        when (reply) {
            is UuidReceipt -> settleReceipt(rows, reply.value, version, backup, outcome)
            is DedicatedRowReceipt -> {
                val submitted = rows.map { it.first }
                reply.validate(submitted.map(stream::rowId), version)
                check(backup?.lineage != null && backup.accepted != null) { "Missing backup acceptance mark" }
                outcome.batches += submitted to backup
                outcome.done += submitted
                outcome.accepted += submitted
            }
        }
    }

    /** Posts one body; null when the server refused it and [refused] settled the rows or kept them queued. */
    private fun post(rows: List<Pair<T, D>>, capture: Capture, body: CollectedUploadBody<D>,
                     outcome: Outcome): Pair<QueueReceipt, BackupResponse?>? {
        var delay: Long? = null
        return try {
            BackupResponse.read(onFailureHeaders = { delay = it.retryDelayMillis() }) {
                stream.post(CollectedUploadHeaders(server.sourceRandomDeviceId, server.apiKey, capture.settingsVersion,
                    capture.decisionSeq).toMap(), body)
            }
        } catch (error: HttpException) {
            refused(rows, capture, outcome, error, error.code(), error.response()?.headers()?.retryDelayMillis())
            null
        } catch (error: ChronicleCallException) {
            refused(rows, capture, outcome, error, error.code, delay)
            null
        }
    }

    private fun settleReceipt(rows: List<Pair<T, D>>, receipt: UploadReceipt, version: Int, backup: BackupResponse?,
                              outcome: Outcome) {
        val byId = rows.associateBy { stream.wireId(it.second) }
        // A short or malformed receipt throws here, before any row is removed.
        require(byId.size == rows.size)
        receipt.validateSubmitted(byId.keys)
        val reasons = receipt.discarded.associate { it.id to it.reason }
        require(receipt.settingsVersion > 0 && receipt.settingsVersion == version)
        if (reasons.isNotEmpty()) {
            require(reasons.size == receipt.discarded.size && reasons.keys == receipt.discardedIds)
        }
        for ((members, source, count) in stream.trimmedReadings()) {
            outcome.trimmed += SensorTrim(members.map { byId.getValue(it).first }, source, count)
        }
        outcome.resolved += stream.rejectionOrder().map { it.substringAfter(':').toLong() }
        val counted = settleDiscards(receipt.discardedIds, byId, reasons, outcome)
        val accepted = receipt.acceptedIds.map { byId.getValue(it).first }
        outcome.done += accepted
        outcome.accepted += accepted
        if (accepted.isNotEmpty() || counted) outcome.batches += accepted to backup
    }

    /** Settles the discarded rows; returns whether a proved deletion was counted. */
    private fun settleDiscards(discarded: Set<UUID>, byId: Map<UUID, Pair<T, D>>, reasons: Map<UUID, String>,
                               outcome: Outcome): Boolean {
        // One wire burst can name many queue readings. Remove every member, count the burst once.
        val counted = hashSetOf<String>()
        discarded.forEach { id ->
            val (row, wire) = byId.getValue(id)
            val reason = reasons[id]
            if (reason == "NOT_CONSENTED" || reason == "ERASED") {
                outcome.provedDeleted(row, reason, counted.add(stream.rejectionId(wire)))
            } else {
                outcome.quarantined += Quarantined(row, discardHold(reason), null)
            }
        }
        return counted.isNotEmpty()
    }

    /** A legacy receipt does not prove why a row was discarded. Unknown codes are archival only. */
    private fun discardHold(reason: String?): String {
        val token = reason?.let { if (DISCARD_TOKEN.matches(it)) it else "UNRECOGNIZED" }
        return if (token == null) SERVER_DISCARDED_CAPTURE else "$SERVER_DISCARDED_CAPTURE:$token"
    }

    /**
     * A body the server refused for its size, or a 400 naming a defect in a row (the row-level code), is split;
     * any other HTTP failure, a request-level 400 included, fails the run and keeps every row queued; that 400 is also
     * noted for the Uploads screen ([ServerRelease.uploadRefused]). A 400 that lists
     * the refused rows by id (`rejectedRows`, the sensor and battery receipts) quarantines exactly those, each with the
     * server's reason, and sends the rest again. A 403 is the server refusing this enrollment (withdrawn, not enrolled,
     * a required module declined, collection unavailable): the status poll runs now, and a hard stop it reports clears
     * the queue.
     */
    private fun refused(rows: List<Pair<T, D>>, capture: Capture, outcome: Outcome, error: Exception, status: Int, delay: Long?) {
        val settled = when (status) {
            HttpURLConnection.HTTP_ENTITY_TOO_LARGE -> tooLarge(rows, capture, outcome, error, delay)
            HttpURLConnection.HTTP_BAD_REQUEST -> badRequest(rows, capture, outcome, error)
            HttpURLConnection.HTTP_FORBIDDEN -> {
                enqueueEnrollmentStatusRefresh(context)
                false
            }
            else -> false
        }
        if (!settled) throw error
    }

    /** Splits a body refused for its size; false while the server asked to wait, which fails the run. */
    private fun tooLarge(rows: List<Pair<T, D>>, capture: Capture, outcome: Outcome, error: Exception, delay: Long?): Boolean {
        if (delay != null) {
            sizes.waitFor(delay, stream.retryOrder(rows.map { it.first }).map(::refusalArchiveId))
            return false
        }
        val reason = if (serverSizeLimit(serverErrorBody(error))) SERVER_SIZE else PROXY_PENDING
        split(rows, capture, outcome, reason, HttpURLConnection.HTTP_ENTITY_TOO_LARGE)
        return true
    }

    /** Settles a 400 naming an unknown decision or refused rows; false for a refusal of the request as a whole. */
    private fun badRequest(rows: List<Pair<T, D>>, capture: Capture, outcome: Outcome, error: Exception): Boolean {
        val status = HttpURLConnection.HTTP_BAD_REQUEST
        val body = serverErrorBody(error)
        if (isDecisionUnknown(status, body) && capture.settingsVersion != null && capture.decisionSeq != null) {
            db.holdUnknownDecision(server, capture.settingsVersion, capture.decisionSeq)
            return true
        }
        val code = serverErrorCode(body)
        if (code != UploadLimits.UPLOAD_ROW_REJECTED_CODE) {
            // The server refused the request as a whole: Uploads says so until it accepts this data type again.
            ServerRelease.uploadRefused(context, server, family, code, status)
            return false
        }
        val named = namedRefusals(rows, body)
        if (named == null) split(rows, capture, outcome, UPLOAD_REJECTED_REASON, status)
        else refuseNamed(rows, named, capture, outcome, status)
        return true
    }

    /** The rows a refusal names, by their own ids, with the server's reason; null when it names none of this batch. */
    private fun namedRefusals(rows: List<Pair<T, D>>, body: String?): Map<T, String>? {
        val order = stream.rejectionOrder()
        val refused = rejectedUploadRows(body, order)?.takeIf { it.isNotEmpty() }
        if (refused == null) {
            require(order.isEmpty() || body?.contains(CUTOFF_UNRESOLVED) != true)
            return null
        }
        if (table !in RECEIPT_TABLES) return null
        val byId = rows.groupBy { stream.rejectionId(it.second) }
        if (order.isNotEmpty()) require(refused.all { it.first in byId })
        // A rejected sensor burst names all of its original samples.
        return refused.flatMap { (id, reason) -> (byId[id] ?: return null).map { it.first to reason } }.toMap()
    }

    /** Quarantines exactly the named rows and sends the others again: the server stored none of the batch. */
    private fun refuseNamed(rows: List<Pair<T, D>>, named: Map<T, String>, capture: Capture, outcome: Outcome, status: Int) {
        val burst = stream.rejectionOrder().isNotEmpty()
        rows.forEach { (row, wire) ->
            val reason = named[row] ?: return@forEach
            val code = reason.substringAfter(':').substringBefore(':')
            if (burst && code == CUTOFF_UNRESOLVED) {
                outcome.unresolved.getOrPut(stream.rejectionId(wire)) { mutableListOf() }.add(row as SensorSampleEntry)
            } else {
                if (burst) outcome.resolved += stream.rejectionId(wire).substringAfter(':').toLong()
                val refusal = if (code == BEFORE_CUTOFF) "$UPLOAD_REJECTED_REASON:$BEFORE_CUTOFF" else reason
                outcome.quarantined += Quarantined(row, refusal, status)
            }
        }
        val rest = rows.filterNot { it.first in named }
        if (rest.isNotEmpty()) send(rest, capture, outcome)
    }

    /** Halves a refused or oversized body; a single refused row moves to quarantine. */
    private fun split(rows: List<Pair<T, D>>, capture: Capture, outcome: Outcome, reason: String, status: Int?) {
        val bursts = stream.splitGroups()
        val parts = bursts?.map { ids -> rows.filter { stream.wireId(it.second) in ids } }
            ?: rows.chunked((rows.size + 1) / 2)
        if (parts.size == 1) {
            val group = if (status == HttpURLConnection.HTTP_ENTITY_TOO_LARGE) {
                val kind = if (bursts == null) "row" else "burst:${rows.size}"
                "$kind:${UUID.randomUUID()}"
            } else null
            val settled = if (reason == PROXY_PENDING && sizes.attempt(refusalArchiveId(rows.first().first)) >= 7)
                PROXY_SIZE else reason
            outcome.quarantined += rows.map { Quarantined(it.first, settled, status, group) }
            return
        }
        parts.forEach { send(it, capture, outcome) }
    }

    private fun acknowledge(outcome: Outcome, capture: Capture, evidence: Map<String, UploadQueueEvidence>,
                            replay: Map<T, BackupReplay>? = null) {
        if (outcome.done.isEmpty() && outcome.quarantined.isEmpty() && outcome.unresolved.isEmpty()) return
        db.runInTransaction {
            if (db.decisionHeld(server, capture.settingsVersion, capture.decisionSeq)) return@runInTransaction
            val deletedCopies = stream.acceptedCopies(outcome.deleted)
            if (outcome.deleted.isNotEmpty() || outcome.unresolved.isNotEmpty() || outcome.resolved.isNotEmpty()) {
                checkRemovalsCurrent(outcome, capture, evidence, replay != null, deletedCopies)
            }
            Settlement(outcome, capture, evidence, replay, BackupHolds(db, server)).settle(deletedCopies)
        }
    }

    /** A receipt removes rows only for the same enrollment and decision, and only rows still queued as sent. */
    private fun checkRemovalsCurrent(outcome: Outcome, capture: Capture, evidence: Map<String, UploadQueueEvidence>,
                                     replayed: Boolean, deletedCopies: List<T>) {
        val current = checkNotNull(db.uploadServerDao().getById(server.id))
        check(current.stillEnrolledAs(server))
        check(db.decisionDelivered(server, checkNotNull(capture.settingsVersion), checkNotNull(capture.decisionSeq)))
        if (replayed) return
        // Ignore a late receipt for rows erased or replaced while the request was in flight.
        val removals = (outcome.deleted + deletedCopies).map(stream::rowId) +
            outcome.unresolved.values.flatten().map { it.id }
        removals.distinct().chunked(MAX_SQL_BIND_PARAMETERS).forEach { chunk ->
            val currentRows = db.uploadQueueEvidenceDao().get(table.name, chunk)
            check(currentRows.size == chunk.size && currentRows.all {
                it.settingsVersion == capture.settingsVersion && it.decisionSeq == capture.decisionSeq &&
                    (it.rowId !in evidence || evidence[it.rowId] == it)
            })
        }
    }

    /** Settles one acknowledged batch inside its transaction. A [replay] settles held copies, never live rows. */
    private inner class Settlement(
        private val outcome: Outcome,
        private val capture: Capture,
        private val evidence: Map<String, UploadQueueEvidence>,
        private val replay: Map<T, BackupReplay>?,
        private val holds: BackupHolds,
    ) {
        private val now by lazy(LazyThreadSafetyMode.NONE) { SizeRetryTime(clock) }

        fun settle(deletedCopies: List<T>) {
            outcome.unresolved.forEach { (wire, samples) ->
                db.holdSensorCutoff(server, wire, samples, checkNotNull(capture.settingsVersion),
                    checkNotNull(capture.decisionSeq), replay != null)
            }
            outcome.resolved.forEach { db.clearSensorCutoff(server, it) }
            outcome.done.forEach { sizes.settled(refusalArchiveId(it)) }
            deletedCopies.forEach { sizes.settled(refusalArchiveId(it)) }
            stream.acceptedCopies(outcome.accepted).forEach { sizes.settled(refusalArchiveId(it)) }
            outcome.quarantined.forEach(::quarantine)
            sizes.flushSettled()
            val (tracked, delivered) = observeBatches()
            if (outcome.deleted.isNotEmpty()) discardDeleted()
            if (tracked) holds.settle()
            if (replay != null) return
            stream.remove(outcome.done + deletedCopies + outcome.quarantined.map { it.row }, outcome.accepted)
            val successes = delivered.size - trimmedOnFirstDelivery(delivered)
            if (successes > 0) stream.delivered(delivered, successes)
            outcome.successes = successes
        }

        private fun quarantine(refusal: Quarantined<T>) {
            val row = refusal.row
            val reason = refusal.reason
            val copy = replay?.getValue(row)
            val original = copy?.evidence ?: evidence[stream.rowId(row)]
            val captureHold = reason.substringBefore(':') == SERVER_DISCARDED_CAPTURE || reason == AMBIGUOUS_CAPTURE_CLOCK
            // A refused row may be sent again under a later server release, with the authorization it was captured under.
            val resendable = reason.startsWith(UPLOAD_REJECTED_REASON) || refusal.sizeGroup != null
            if (refusal.sizeGroup == null && reason != AMBIGUOUS_CAPTURE_CLOCK) sizes.settled(refusalArchiveId(row))
            val metadata = MalformedSampleQuarantine(reason = reason, httpStatus = refusal.httpStatus,
                settingsVersion = capture.settingsVersion,
                reportOlderHolds = captureHold && ResearchErasureFence(context).canReportPreviouslyHeldCaptures)
            quarantineMalformedSample(db, server, table, stream.quarantineId(row), copy?.payload ?: stream.raw(row),
                metadata = metadata, onInserted = { archiveId ->
                    archived(refusal, archiveId, original, keepEvidence = captureHold || resendable || copy != null)
                })
            if (copy != null) holds.quarantined(copy.item)
        }

        private fun archived(refusal: Quarantined<T>, archiveId: String, original: UploadQueueEvidence?, keepEvidence: Boolean) {
            val sizeGroup = refusal.sizeGroup
            if (sizeGroup != null) sizes.hold(archiveId, sizeGroup, refusal.reason, now)
            if (table == UploadQueueTable.SENSOR && (sizeGroup != null || refusal.reason == AMBIGUOUS_CAPTURE_CLOCK)) {
                db.archiveBurstMember(stream.rowId(refusal.row), archiveId)
            }
            if (keepEvidence) db.uploadQueueEvidenceDao().put(listOf(
                original?.copy(payloadType = UploadQueueTable.QUARANTINE.name, rowId = archiveId)
                    ?: UploadQueueEvidence(UploadQueueTable.QUARANTINE.name, archiveId, capture.settingsVersion, capture.decisionSeq)))
        }

        /** Whether any batch is tracked by a backup hold, and the rows delivered for the first time. */
        private fun observeBatches(): Pair<Boolean, List<T>> {
            var tracked = false
            val delivered = mutableListOf<T>()
            outcome.batches.forEach { (rows, response) ->
                if (holds.observe(response, upload = true)) {
                    tracked = true
                    rows.filterTo(delivered) { row -> hold(row, checkNotNull(response)) }
                } else {
                    check(replay == null) { "Missing replacement acceptance" }
                    delivered += rows
                }
            }
            return tracked to delivered
        }

        /** Holds an accepted row until the backup covers it; true when it is a first delivery. */
        private fun hold(row: T, response: BackupResponse): Boolean {
            if (replay == null) return holds.hold(stream, row, evidence[stream.rowId(row)], response)
            holds.reaccepted(replay.getValue(row).item, response)
            return false
        }

        private fun discardDeleted() {
            outcome.deleted.forEach { row ->
                if (replay != null) holds.discardReplay(replay.getValue(row))
                else holds.discardRestored(stream, row, evidence.getValue(stream.rowId(row)))
            }
            db.recordDeletions(server, outcome.counts)
        }

        /**
         * A previously accepted burst may return through the ordinary queue after a proxy refusal. Account for trims
         * only on first delivery, never on a restored copy. Returns the readings trimmed from [delivered].
         */
        private fun trimmedOnFirstDelivery(delivered: List<T>): Int {
            if (outcome.trimmed.isEmpty()) return 0
            val firstDelivery = delivered.toHashSet()
            val losses = mutableMapOf<Pair<String, String>, Int>()
            var trimmed = 0
            for ((members, source, count) in outcome.trimmed) {
                val fresh = members.count(firstDelivery::contains)
                if (fresh == 0) continue
                check(fresh == members.size) { "Partial sensor burst delivery" }
                val key = source to "TRIMMED"
                losses[key] = (losses[key] ?: 0) + count
                trimmed += count
            }
            if (losses.isNotEmpty()) db.recordDeletions(server, losses)
            return trimmed
        }
    }

    private fun recordFailure(error: Exception) {
        Log.e(TAG, "Failed to upload ${table.name}", error)
        LocalUploadDiagnosticsStore.of(context).recordFailure(family, error)
    }

    companion object {
        private val DISCARD_TOKEN = Regex("[A-Z_]{1,40}")
        private val RECEIPT_TABLES = setOf(UploadQueueTable.USAGE, UploadQueueTable.BATTERY, UploadQueueTable.SENSOR)
        private const val TAG = "QueueUpload"
        const val DEFAULT_BATCH_ROWS = 5000
    }
}

/** The stored server is still the enabled, fully enrolled destination [server] was read as. */
private fun UploadServerEntity.stillEnrolledAs(server: UploadServerEntity): Boolean {
    if (apiKey != server.apiKey || !enabled || !enrollmentSetupComplete) return false
    val sameEnrollment = enrollmentIdentity() == server.enrollmentIdentity() &&
        enrollmentIssuedAtEpochMillis == server.enrollmentIssuedAtEpochMillis
    return sameEnrollment && backupDestination == server.backupDestination && url == server.url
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
