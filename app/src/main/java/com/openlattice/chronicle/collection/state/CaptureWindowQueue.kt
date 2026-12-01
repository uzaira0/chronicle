package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.upload.BATCH_SIZE
import com.openlattice.chronicle.storage.CaptureClockEvidence
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.UploadQueueEvidence
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.capturedMillis
import com.openlattice.chronicle.storage.updateUsageData
import com.openlattice.chronicle.services.upload.MalformedSample
import com.openlattice.chronicle.services.upload.quarantineMalformedSample
import com.openlattice.chronicle.services.upload.uploadFamily
import com.openlattice.chronicle.storage.queueKey
import com.openlattice.chronicle.time.HistoricalClockFrame
import android.database.Cursor
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

// Below SQLite's default host-parameter ceiling of 999.
private const val DELETE_CHUNK = 900
internal const val AMBIGUOUS_CAPTURE_CLOCK = "AMBIGUOUS_CAPTURE_CLOCK"

internal enum class WindowDecision { KEEP, ERASE, HOLD }

internal class QueueCaptureWindows(
    private val windows: List<LongRange>,
    private val hardStop: Long,
    private val currentOffset: Long,
    private val previous: List<HistoricalClockFrame>,
    val canReportPreviouslyHeldCaptures: Boolean = true,
    private val captureClockEpoch: String? = null,
) {
    val empty get() = windows.isEmpty() && hardStop == Long.MIN_VALUE

    fun beforeHardStop(raw: Long): Boolean {
        if (hardStop == Long.MIN_VALUE) return false
        if (raw + currentOffset < hardStop) return true
        return previous.any { frame ->
            val serverTime = raw + frame.offset
            serverTime in frame.possibleServerTimes && serverTime < hardStop
        }
    }

    fun decide(raw: Long, queuedBy: Long?, observed: CaptureClockEvidence? = null, clockKnown: Boolean = true): WindowDecision {
        if (observed != null) return decideObserved(observed)
        if (!clockKnown && !empty) return WindowDecision.HOLD
        if (queuedBy != null && queuedBy < hardStop) return WindowDecision.ERASE
        // A row already in the queue before a pause began cannot have been collected during that pause.
        fun closed(at: Long) = at < hardStop || windows.any { at in it && (queuedBy == null || queuedBy >= it.first) }
        val currentClosed = closed(raw + currentOffset)
        for (frame in previous) {
            val other = raw + frame.offset
            if (other in frame.possibleServerTimes && closed(other) != currentClosed) return WindowDecision.HOLD
        }
        return if (currentClosed) WindowDecision.ERASE else WindowDecision.KEEP
    }

    private fun decideObserved(evidence: CaptureClockEvidence): WindowDecision {
        if (evidence.clockEpoch != captureClockEpoch) return WindowDecision.HOLD
        val observed = evidence.serverTimes
        if (observed.last < hardStop || windows.any { observed.first in it && observed.last in it }) return WindowDecision.ERASE
        if (observed.first < hardStop || windows.any { it.first <= observed.last && observed.first <= it.last }) {
            return WindowDecision.HOLD
        }
        return WindowDecision.KEEP
    }
}

/** Runs under the research stop. Definite erasures and encrypted holds commit with removal from the upload queue. */
internal fun dropQueuedCapturesInside(db: ChronicleDb, windows: QueueCaptureWindows) {
    if (windows.empty) return
    db.runInTransaction {
        UploadQueueTable.entries.filter { it.uploaded && it != UploadQueueTable.USAGE }
            .forEach { dropSamplesInside(db, it, windows) }
        dropUsageInside(db, windows)
        val labels = db.userQueueEntryData()
        labels.deleteEntries(labels.getUserTimestamps().filter { windows.beforeHardStop(it.writeTimestamp) })
    }
}

/** Inside the sink transaction, classify only sensor rows inserted by this write. */
internal fun settleNewSensorCaptures(db: ChronicleDb, windows: QueueCaptureWindows, afterRow: Long, clockKnown: Boolean) {
    if (!windows.empty) dropSamplesInside(db, UploadQueueTable.SENSOR, windows, afterRow, clockKnown)
}

/** An unmeasured live write cannot be dated against published windows. Archive only its own new rows. */
internal fun settleUnmeasuredLiveCaptures(db: ChronicleDb, type: UploadQueueTable, windows: QueueCaptureWindows, afterRow: Long) {
    if (windows.empty) return
    if (type == UploadQueueTable.USAGE) holdNewLifecycleEntries(db, afterRow, windows.canReportPreviouslyHeldCaptures)
    else dropSamplesInside(db, type, windows, afterRow, clockKnown = false)
}

private fun holdNewLifecycleEntries(db: ChronicleDb, afterRow: Long, reportOlderHolds: Boolean) {
    val type = UploadQueueTable.USAGE
    val query = """SELECT q.writeTimestamp, q.id, q.data FROM dataQueue q JOIN upload_queue_evidence e
        ON e.payloadType = ? AND e.rowId = q.writeTimestamp || ':' || q.id WHERE e.rowid > ?"""
    val entries = db.openHelper.writableDatabase.query(query, arrayOf<Any?>(type.name, afterRow)).use { rows ->
        buildList { while (rows.moveToNext()) add(QueueEntry(rows.getLong(0), rows.getLong(1), rows.getBlob(2))) }
    }
    val evidence = db.uploadQueueEvidenceDao()
    val queue = db.queueEntryData()
    entries.forEach { row ->
        val capture = evidence.get(type.name, listOf(row.queueKey)).single()
        hold(db, type, row.queueKey, row.data, capture, reportOlderHolds)
        queue.deleteEntry(row)
    }
}

private fun hold(db: ChronicleDb, type: UploadQueueTable, id: String, bytes: ByteArray, capture: UploadQueueEvidence?,
                 reportOlderHolds: Boolean) {
    val owner = checkNotNull(db.uploadServerDao().getConfiguredServer())
    quarantineMalformedSample(db, owner, MalformedSample(type.tableName, "clock:$id:${UUID.randomUUID()}", bytes, uploadFamily(type),
        reason = AMBIGUOUS_CAPTURE_CLOCK, settingsVersion = capture?.settingsVersion), reportOlderHolds = reportOlderHolds,
        onInserted = { archiveId ->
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

private fun dropSamplesInside(db: ChronicleDb, type: UploadQueueTable, windows: QueueCaptureWindows,
                              afterRow: Long? = null, clockKnown: Boolean = true) {
    val sql = db.openHelper.writableDatabase
    val table = type.tableName
    val observed = if (type == UploadQueueTable.SENSOR) {
        ", q.serverCaptureStartMillis, q.serverCaptureEndMillis, q.captureClockEpoch"
    } else ", NULL, NULL, NULL"
    val newRowsOnly = if (afterRow == null) "" else "AND e.rowid > ?"
    val query = """SELECT q.id, q.timestamp, e.queuedByServerMillis$observed FROM `$table` q LEFT JOIN upload_queue_evidence e
        ON e.payloadType = ? AND e.rowId = q.id WHERE (? IS NULL OR q.id > ?) $newRowsOnly ORDER BY q.id LIMIT 512"""
    var after: String? = null
    while (true) {
        val args = if (afterRow == null) arrayOf<Any?>(type.name, after, after) else arrayOf<Any?>(type.name, after, after, afterRow)
        val (last, ids) = sql.query(query, args).use { rows -> settleSamplePage(db, type, windows, rows, clockKnown) }
        if (ids.isNotEmpty()) sql.delete(table, "id IN (${ids.joinToString(",") { "?" }})", ids.toTypedArray())
        after = last ?: return
    }
}

private fun settleSamplePage(db: ChronicleDb, type: UploadQueueTable, windows: QueueCaptureWindows,
                             rows: Cursor, clockKnown: Boolean): Pair<String?, List<String>> {
    var last: String? = null
    val removed = mutableListOf<String>()
    while (rows.moveToNext()) {
        val id = rows.getString(0)
        last = id
        if (settleSample(db, type, windows, rows, clockKnown)) removed.add(id)
    }
    return last to removed
}

/** Returns true when the active row is settled, including an archived clock dispute. */
private fun settleSample(db: ChronicleDb, type: UploadQueueTable, windows: QueueCaptureWindows,
                         row: Cursor, clockKnown: Boolean): Boolean {
    val raw = capturedMillis(row.getString(1)) ?: return false
    val queuedBy = if (row.isNull(2)) null else row.getLong(2)
    val decision = windows.decide(raw, queuedBy, row.captureClockEvidence(), clockKnown)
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

private fun dropUsageInside(db: ChronicleDb, windows: QueueCaptureWindows) {
    val queue = db.queueEntryData()
    var cursor: QueueEntry? = null
    while (true) {
        val rows = queue.getEntriesAfter(cursor?.writeTimestamp ?: Long.MIN_VALUE, cursor?.id ?: Long.MIN_VALUE, BATCH_SIZE)
        if (rows.isEmpty()) break
        cursor = rows.last()
        val captures = rows.map { it.queueKey }.chunked(DELETE_CHUNK).flatMap {
            db.uploadQueueEvidenceDao().get(UploadQueueTable.USAGE.name, it)
        }.associateBy { it.rowId }
        rows.forEach { row ->
            // An unreadable row is the upload path's to quarantine; it is not judged here.
            val samples = try { JsonSerializer.deserializeQueueEntry(row.data) } catch (_: IOException) { return@forEach }
            val capture = captures[row.queueKey]
            val kept = samples.filter { sample ->
                if (sample !is ExtractedUsageEvent) return@filter true
                when (windows.decide(sample.timestamp.toInstant().toEpochMilli(), capture?.queuedByServerMillis)) {
                    WindowDecision.KEEP -> true
                    WindowDecision.ERASE -> false
                    WindowDecision.HOLD -> {
                        hold(db, UploadQueueTable.USAGE, "${row.queueKey}:${sample.clientEventId ?: "legacy"}",
                            JsonSerializer.serializeQueueEntry(listOf(sample)), capture, windows.canReportPreviouslyHeldCaptures)
                        false
                    }
                }
            }
            if (kept.size == samples.size) return@forEach
            if (kept.isEmpty()) queue.deleteEntry(row)
            else db.updateUsageData(row, JsonSerializer.serializeQueueEntry(kept))
        }
    }
}
