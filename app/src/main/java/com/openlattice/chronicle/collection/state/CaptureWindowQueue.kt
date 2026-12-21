package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.services.upload.decisionHeld
import com.openlattice.chronicle.services.upload.pruneErasedSizeRetries
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.upload.BATCH_SIZE
import com.openlattice.chronicle.storage.CaptureClockEvidence
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.android.ChronicleSample
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.UploadQueueEvidence
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.capturedMillis
import com.openlattice.chronicle.storage.captureClockEvidence
import com.openlattice.chronicle.storage.updateUsageData
import com.openlattice.chronicle.services.upload.MalformedSampleQuarantine
import com.openlattice.chronicle.services.upload.quarantineMalformedSample
import com.openlattice.chronicle.storage.queueKey
import com.openlattice.chronicle.time.HistoricalClockFrame
import android.database.Cursor
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

// Below SQLite's default host-parameter ceiling of 999.
internal const val DELETE_CHUNK = 900
// The queue-time upper bound includes request latency. Leave room for clock sampling noise.
private const val QUEUE_TIME_SLACK_MILLIS = 1_000L
internal const val AMBIGUOUS_CAPTURE_CLOCK = "AMBIGUOUS_CAPTURE_CLOCK"

internal enum class WindowDecision { KEEP, ERASE, HOLD }

/**
 * The one hold owner (owner ruling 2026-12-01, "hold only near a pause"): the pause, stop and withdrawal windows the
 * device knows, on the server's clock, with the clock frames that place a capture on it. Writes, check-ins, uploads and
 * the release of held captures all ask [decide].
 */
internal class QueueCaptureWindows(
    private val windows: List<LongRange>,
    private val hardStop: Long,
    private val currentOffset: Long,
    private val previous: List<HistoricalClockFrame>,
    val canReportPreviouslyHeldCaptures: Boolean = true,
    private val captureClockEpoch: String? = null,
) {
    val empty get() = windows.isEmpty() && hardStop == Long.MIN_VALUE

    fun erasedByStop(interval: LongRange, raw: Long, queuedBy: Long?, observed: CaptureClockEvidence?): Boolean {
        if (hardStop != interval.first) return false
        val possible = possibleServerTimes(raw, queuedBy, observed)
        return possible.last < hardStop || (possible.first in interval && possible.last in interval)
    }

    fun beforeHardStop(raw: Long): Boolean {
        if (hardStop == Long.MIN_VALUE) return false
        if (raw + currentOffset < hardStop) return true
        return previous.any { frame ->
            val serverTime = raw + frame.offset
            serverTime in frame.possibleServerTimes && serverTime < hardStop
        }
    }

    /** A complete UsageStats receipt window must be forgotten if any part could be inside a closed window. */
    fun overlapsUsageWindow(raw: LongRange): Boolean {
        val ranges = previous.map { frame ->
            maxOf(raw.first + frame.offset, frame.possibleServerTimes.first)..
                minOf(raw.last + frame.offset, frame.possibleServerTimes.last)
        } + listOf((raw.first + currentOffset)..(raw.last + currentOffset))
        return ranges.filterNot(LongRange::isEmpty).any { possible ->
            possible.first < hardStop || windows.any { it.first <= possible.last && possible.first <= it.last }
        }
    }

    /**
     * A capture whose possible times all lie inside one window, or before the hard stop, is erased; one whose possible
     * times overlap a window is held; every other capture uploads as recorded. Without a server measurement in this boot
     * ([clockKnown] false) a capture is never erased, only held.
     */
    fun decide(raw: Long, queuedBy: Long?, observed: CaptureClockEvidence? = null, clockKnown: Boolean = true): WindowDecision {
        val possible = possibleServerTimes(raw, queuedBy, observed)
        val decision = when {
            possible.last < hardStop || windows.any { possible.first in it && possible.last in it } -> WindowDecision.ERASE
            possible.first < hardStop || windows.any { it.first <= possible.last && possible.first <= it.last } ->
                WindowDecision.HOLD
            else -> WindowDecision.KEEP
        }
        return if (decision == WindowDecision.ERASE && !clockKnown) WindowDecision.HOLD else decision
    }

    /**
     * A snapshot [observation] (from its admission to its write) dates a capture stamped [raw] only when the stamp, read
     * under the current offset, lies inside it: a row stamped at another moment keeps the evidence of its own stamp.
     */
    fun snapshotFor(raw: Long, observation: CaptureClockEvidence?): CaptureClockEvidence? = observation?.takeIf {
        raw + currentOffset in it.serverTimes.first - QUEUE_TIME_SLACK_MILLIS..it.serverTimes.last + QUEUE_TIME_SLACK_MILLIS
    }

    /**
     * Every server time a capture stamped [raw] on the device clock may have happened at: its elapsed-clock bounds when
     * they were measured in the current clock epoch; otherwise the span of the stamp under the current offset, under each
     * earlier offset whose frame admits it, and of bounds from an earlier epoch. It was captured no later than [queuedBy];
     * a stamp past that is one the clock corrected afterwards, so that bound is all that is known.
     */
    private fun possibleServerTimes(raw: Long, queuedBy: Long?, observed: CaptureClockEvidence?): LongRange {
        if (observed != null && observed.clockEpoch == captureClockEpoch) return observed.serverTimes
        val stamps = previous.mapNotNull { frame -> (raw + frame.offset).takeIf { it in frame.possibleServerTimes } } +
            (raw + currentOffset)
        val first = minOf(stamps.min(), observed?.serverTimes?.first ?: Long.MAX_VALUE)
        val last = maxOf(stamps.max(), observed?.serverTimes?.last ?: Long.MIN_VALUE)
        return when {
            queuedBy == null -> first..last
            first > queuedBy + QUEUE_TIME_SLACK_MILLIS -> Long.MIN_VALUE..queuedBy
            else -> minOf(first, queuedBy)..minOf(last, queuedBy)
        }
    }
}

/** Runs under the research stop. Definite erasures and encrypted holds commit with removal from the upload queue. */
internal fun dropQueuedCapturesInside(db: ChronicleDb, windows: QueueCaptureWindows, stop: ResumedStopCounts? = null) {
    if (windows.empty) return
    db.runInTransaction {
        UploadQueueTable.entries.filter { it.uploaded && it != UploadQueueTable.USAGE }
            .forEach { dropSamplesInside(db, it, windows, stop = stop) }
        dropUsageInside(db, windows, stop)
        db.pruneErasedSizeRetries()
        val labels = db.userQueueEntryData()
        labels.deleteEntries(labels.getUserTimestamps().filter { windows.beforeHardStop(it.writeTimestamp) })
    }
}

/**
 * Inside the write transaction: settles every queue row this write inserted after evidence row [afterRow]. A snapshot
 * observation dates the rows of its own queue stamped during it ([snapshot], [QueueCaptureWindows.snapshotFor]).
 */
internal fun settleNewCaptures(db: ChronicleDb, windows: QueueCaptureWindows, afterRow: Long, clockKnown: Boolean,
                               snapshot: Pair<UploadQueueTable, CaptureClockEvidence>? = null) {
    val types = db.uploadQueueEvidenceDao().newPayloadTypes(afterRow).toSet()
    UploadQueueTable.entries.filter { it.uploaded && it.name in types }.forEach { type ->
        val observed = snapshot?.takeIf { it.first == type }?.second
        if (type == UploadQueueTable.USAGE) settleUsageRows(db, windows, newUsageRows(db, afterRow), clockKnown, observed)
        else dropSamplesInside(db, type, windows, afterRow, clockKnown, observed)
    }
}

/** At upload: the ids among [ids] of sample queue [type] whose capture the owner does not let leave now. */
internal fun heldSampleIds(db: ChronicleDb, type: UploadQueueTable, windows: QueueCaptureWindows, ids: List<String>): Set<String> =
    ids.chunked(DELETE_CHUNK).flatMapTo(hashSetOf()) { chunk ->
        val query = """SELECT q.id, q.${capturedAtColumn(type)}, e.queuedByServerMillis${observedColumns(type)} FROM `${type.tableName}` q
            LEFT JOIN upload_queue_evidence e ON e.payloadType = ? AND e.rowId = q.id
            WHERE q.id IN (${chunk.joinToString(",") { "?" }})"""
        db.openHelper.writableDatabase.query(query, (listOf(type.name) + chunk).toTypedArray()).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val raw = capturedMillis(rows.getString(1)) ?: continue
                    val queuedBy = if (rows.isNull(2)) null else rows.getLong(2)
                    if (windows.decide(raw, queuedBy, rows.captureClockEvidence()) != WindowDecision.KEEP) add(rows.getString(0))
                }
            }
        }
    }

/** Move the original burst order before the queue deletion trigger can discard it. */
internal fun ChronicleDb.archiveBurstMember(id: String, archiveId: String) {
    openHelper.writableDatabase.execSQL(
        "UPDATE capture_order SET queueKey=? WHERE queueKey=? AND burstSeq IS NOT NULL",
        arrayOf("QUARANTINE:$archiveId", "SENSOR:$id"))
}

private fun hold(db: ChronicleDb, type: UploadQueueTable, id: String, bytes: ByteArray, capture: UploadQueueEvidence?,
                 reportOlderHolds: Boolean) {
    val owner = checkNotNull(db.uploadServerDao().getConfiguredServer())
    quarantineMalformedSample(db, owner, type, "clock:$id:${UUID.randomUUID()}", bytes,
        metadata = MalformedSampleQuarantine(reason = AMBIGUOUS_CAPTURE_CLOCK, settingsVersion = capture?.settingsVersion,
            reportOlderHolds = reportOlderHolds),
        onInserted = { archiveId ->
            if (type == UploadQueueTable.SENSOR) db.archiveBurstMember(id, archiveId)
            if (capture != null) db.uploadQueueEvidenceDao().put(listOf(
                capture.copy(payloadType = UploadQueueTable.QUARANTINE.name, rowId = archiveId)))
        })
}

private fun Cursor.originalSample(): ByteArray = JSONObject().apply {
    for (i in columnNames.indices) put(getColumnName(i), originalCell(i))
}.toString().toByteArray(Charsets.UTF_8)

private fun Cursor.originalCell(index: Int): Any = when (getType(index)) {
    Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
    Cursor.FIELD_TYPE_INTEGER -> getLong(index)
    Cursor.FIELD_TYPE_FLOAT -> getDouble(index).let { if (it.isFinite()) it else it.toString() }
    Cursor.FIELD_TYPE_STRING -> getString(index)
    else -> error("Unexpected binary column in a timestamped sensor queue")
}

/** The column holding a row's capture time: a Shared Device Use row is captured when the answer was saved. */
private fun capturedAtColumn(type: UploadQueueTable) = if (type == UploadQueueTable.SHARED_DEVICE_USE) "answeredAt" else "timestamp"

/** A queued row's capture time from its columns by name ([capturedAtColumn]); empty when it has none. */
internal fun JSONObject.capturedAtText(): String = optString("timestamp").ifEmpty { optString("answeredAt") }

private fun observedColumns(type: UploadQueueTable) = if (type == UploadQueueTable.SENSOR) {
    ", COALESCE(q.serverCaptureStartMillis, e.serverCaptureStartMillis), " +
        "COALESCE(q.serverCaptureEndMillis, e.serverCaptureEndMillis), COALESCE(q.captureClockEpoch, e.captureClockEpoch)"
} else ", e.serverCaptureStartMillis, e.serverCaptureEndMillis, e.captureClockEpoch"

private fun dropSamplesInside(db: ChronicleDb, type: UploadQueueTable, windows: QueueCaptureWindows,
                              afterRow: Long? = null, clockKnown: Boolean = true, snapshot: CaptureClockEvidence? = null,
                              stop: ResumedStopCounts? = null) {
    val sql = db.openHelper.writableDatabase
    val table = type.tableName
    val newRowsOnly = if (afterRow == null) "" else "AND e._rowid_ > ?"
    val sensor = stop != null && type == UploadQueueTable.SENSOR
    val columns = if (sensor) ", q.sensorType, o.burstSeq" else ""
    val join = if (sensor) "LEFT JOIN capture_order o ON o.queueKey='SENSOR:' || q.id" else ""
    val query = """SELECT q.id, q.${capturedAtColumn(type)}, e.queuedByServerMillis${observedColumns(type)}$columns FROM `$table` q $join
        LEFT JOIN upload_queue_evidence e ON e.payloadType = ? AND e.rowId = q.id
        WHERE (? IS NULL OR q.id > ?) $newRowsOnly AND NOT $STOP_EVIDENCE_HELD ORDER BY q.id LIMIT 512"""
    var after: String? = null
    while (true) {
        val args = if (afterRow == null) arrayOf<Any?>(type.name, after, after) else arrayOf<Any?>(type.name, after, after, afterRow)
        val (last, ids) = sql.query(query, args).use { rows -> settleSamplePage(db, type, windows, rows, clockKnown, snapshot, stop) }
        if (ids.isNotEmpty()) sql.delete(table, "id IN (${ids.joinToString(",") { "?" }})", ids.toTypedArray())
        after = last ?: return
    }
}

private fun settleSamplePage(db: ChronicleDb, type: UploadQueueTable, windows: QueueCaptureWindows,
                             rows: Cursor, clockKnown: Boolean, snapshot: CaptureClockEvidence?,
                             stop: ResumedStopCounts?): Pair<String?, List<String>> {
    var last: String? = null
    val removed = mutableListOf<String>()
    while (rows.moveToNext()) {
        val id = rows.getString(0)
        last = id
        if (settleSample(db, type, windows, rows, clockKnown, snapshot, stop)) removed.add(id)
    }
    return last to removed
}

/** Returns true when the active row is settled, including an archived clock dispute. */
private fun settleSample(db: ChronicleDb, type: UploadQueueTable, windows: QueueCaptureWindows,
                         row: Cursor, clockKnown: Boolean, snapshot: CaptureClockEvidence?,
                         stop: ResumedStopCounts?): Boolean {
    val raw = capturedMillis(row.getString(1)) ?: return false
    val queuedBy = if (row.isNull(2)) null else row.getLong(2)
    val observed = row.captureClockEvidence() ?: windows.snapshotFor(raw, snapshot)?.also {
        rememberCapture(db, type, row.getString(0), it)
    }
    val decision = windows.decide(raw, queuedBy, observed, clockKnown)
    if (decision == WindowDecision.ERASE && stop != null && windows.erasedByStop(stop.interval, raw, queuedBy, observed)) {
        stop.sample(type, row)
    }
    if (decision == WindowDecision.HOLD) {
        val id = row.getString(0)
        val bytes = db.openHelper.writableDatabase.query("SELECT * FROM `${type.tableName}` WHERE id = ?", arrayOf(id)).use {
            check(it.moveToFirst())
            it.originalSample()
        }
        val capture = db.uploadQueueEvidenceDao().get(type.name, listOf(id)).singleOrNull()
        hold(db, type, id, bytes, capture, windows.canReportPreviouslyHeldCaptures)
    }
    return decision != WindowDecision.KEEP
}

private fun Cursor.captureClockEvidence(): CaptureClockEvidence? {
    if (isNull(3) || isNull(4) || isNull(5)) return null
    val bounds = getLong(3)..getLong(4)
    return bounds.takeUnless { it.isEmpty() }?.let { CaptureClockEvidence(it, getString(5)) }
}

private fun rememberCapture(db: ChronicleDb, type: UploadQueueTable, id: String, observed: CaptureClockEvidence) =
    db.uploadQueueEvidenceDao().recordCapture(type.name, id, observed.serverTimes.first, observed.serverTimes.last, observed.clockEpoch)

private fun dropUsageInside(db: ChronicleDb, windows: QueueCaptureWindows, stop: ResumedStopCounts?) {
    val queue = db.queueEntryData()
    var cursor: QueueEntry? = null
    while (true) {
        val rows = queue.getEntriesAfter(cursor?.writeTimestamp ?: Long.MIN_VALUE, cursor?.id ?: Long.MIN_VALUE, BATCH_SIZE)
        if (rows.isEmpty()) break
        cursor = rows.last()
        settleUsageRows(db, windows, rows, clockKnown = true, stop = stop)
    }
}

private fun newUsageRows(db: ChronicleDb, afterRow: Long): List<QueueEntry> {
    val query = """SELECT q.writeTimestamp, q.id, q.data FROM dataQueue q JOIN upload_queue_evidence e
        ON e.payloadType = ? AND e.rowId = q.writeTimestamp || ':' || q.id WHERE e._rowid_ > ?"""
    return db.openHelper.writableDatabase.query(query, arrayOf<Any?>(UploadQueueTable.USAGE.name, afterRow)).use { rows ->
        buildList { while (rows.moveToNext()) add(QueueEntry(rows.getLong(0), rows.getLong(1), rows.getBlob(2))) }
    }
}

private fun settleUsageRows(db: ChronicleDb, windows: QueueCaptureWindows, rows: List<QueueEntry>, clockKnown: Boolean,
                            snapshot: CaptureClockEvidence? = null, stop: ResumedStopCounts? = null) {
    val captures = rows.map { it.queueKey }.chunked(DELETE_CHUNK).flatMap {
        db.uploadQueueEvidenceDao().get(UploadQueueTable.USAGE.name, it)
    }.associateBy { it.rowId }
    val owner = db.uploadServerDao().getConfiguredServer()
    val protected = captures.values.filter {
        owner != null && db.decisionHeld(owner, it.settingsVersion, it.decisionSeq)
    }.mapTo(hashSetOf()) { it.rowId }
    val settlement = UsageSettlement(db, windows, clockKnown, snapshot, stop)
    rows.forEach { row -> settlement.settle(row, captures[row.queueKey], row.queueKey in protected) }
}

/** Settles queued usage rows against the capture windows: each event is kept, erased (counted for [stop]) or held. */
private class UsageSettlement(
    private val db: ChronicleDb,
    private val windows: QueueCaptureWindows,
    private val clockKnown: Boolean,
    private val snapshot: CaptureClockEvidence?,
    private val stop: ResumedStopCounts?,
) {
    private val queue = db.queueEntryData()

    /** [protected]: the owner still holds the decision the row was queued under, so the row is left as it is. */
    fun settle(row: QueueEntry, recorded: UploadQueueEvidence?, protected: Boolean) {
        // An unreadable row is the upload path's to quarantine; it is not judged here.
        val samples = try { JsonSerializer.deserializeQueueEntry(row.data) } catch (_: IOException) { return }
        if (protected) return
        var capture = recorded
        val observed = capture?.captureClockEvidence ?: snapshot?.takeIf { observation ->
            samples.all { it is ExtractedUsageEvent && windows.snapshotFor(it.timestamp.toInstant().toEpochMilli(), observation) != null }
        }
        if (observed != null && capture?.captureClockEvidence == null) {
            rememberCapture(db, UploadQueueTable.USAGE, row.queueKey, observed)
            capture = capture?.copy(serverCaptureStartMillis = observed.serverTimes.first,
                serverCaptureEndMillis = observed.serverTimes.last, captureClockEpoch = observed.clockEpoch)
        }
        val kept = samples.filter { keeps(row, it, capture, observed) }
        if (kept.size == samples.size) return
        if (kept.isEmpty()) queue.deleteEntry(row)
        else db.updateUsageData(row, JsonSerializer.serializeQueueEntry(kept))
    }

    /** Whether [sample] stays in [row]; an erased event is counted for the stop, a held one moves to its own hold. */
    private fun keeps(row: QueueEntry, sample: ChronicleSample, capture: UploadQueueEvidence?, observed: CaptureClockEvidence?): Boolean {
        if (sample !is ExtractedUsageEvent) return true
        val raw = sample.timestamp.toInstant().toEpochMilli()
        val evidence = observed ?: windows.snapshotFor(raw, snapshot)
        return when (windows.decide(raw, capture?.queuedByServerMillis, evidence, clockKnown)) {
            WindowDecision.KEEP -> true
            WindowDecision.ERASE -> {
                if (stop != null && windows.erasedByStop(stop.interval, raw, capture?.queuedByServerMillis, evidence)) {
                    stop.event(sample)
                }
                false
            }
            WindowDecision.HOLD -> {
                hold(db, UploadQueueTable.USAGE, "${row.queueKey}:${sample.clientEventId ?: "legacy"}",
                    JsonSerializer.serializeQueueEntry(listOf(sample)), capture, windows.canReportPreviouslyHeldCaptures)
                false
            }
        }
    }
}
