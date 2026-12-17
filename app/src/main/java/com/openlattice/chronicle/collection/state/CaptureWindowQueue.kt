package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.services.upload.decisionHeld
import com.openlattice.chronicle.services.upload.pruneErasedSizeRetries
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.upload.BATCH_SIZE
import com.openlattice.chronicle.storage.CaptureClockEvidence
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LocalDataQuarantineEntity
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.SIZE_RETRY_PREFIX
import com.openlattice.chronicle.storage.UploadQueueEvidence
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.capturedMillis
import com.openlattice.chronicle.storage.captureClockEvidence
import com.openlattice.chronicle.storage.updateUsageData
import com.openlattice.chronicle.services.upload.MalformedSampleQuarantine
import com.openlattice.chronicle.services.upload.quarantineMalformedSample
import com.openlattice.chronicle.storage.queueKey
import com.openlattice.chronicle.time.HistoricalClockFrame
import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

// Below SQLite's default host-parameter ceiling of 999.
private const val DELETE_CHUNK = 900
// The queue-time upper bound includes request latency. Leave room for clock sampling noise.
private const val QUEUE_TIME_SLACK_MILLIS = 1_000L
private const val RELEASE_PAGE = 256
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
        val query = """SELECT q.id, q.timestamp, e.queuedByServerMillis${observedColumns(type)} FROM `${type.tableName}` q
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
    val query = """SELECT q.id, q.timestamp, e.queuedByServerMillis${observedColumns(type)}$columns FROM `$table` q $join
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
    val queue = db.queueEntryData()
    val captures = rows.map { it.queueKey }.chunked(DELETE_CHUNK).flatMap {
        db.uploadQueueEvidenceDao().get(UploadQueueTable.USAGE.name, it)
    }.associateBy { it.rowId }
    val owner = db.uploadServerDao().getConfiguredServer()
    val protected = captures.values.filter {
        owner != null && db.decisionHeld(owner, it.settingsVersion, it.decisionSeq)
    }.mapTo(hashSetOf()) { it.rowId }
    rows.forEach { row ->
        // An unreadable row is the upload path's to quarantine; it is not judged here.
        val samples = try { JsonSerializer.deserializeQueueEntry(row.data) } catch (_: IOException) { return@forEach }
        var capture = captures[row.queueKey]
        if (row.queueKey in protected) return@forEach
        val observed = capture?.captureClockEvidence ?: snapshot?.takeIf { observation ->
            samples.all { it is ExtractedUsageEvent && windows.snapshotFor(it.timestamp.toInstant().toEpochMilli(), observation) != null }
        }
        if (observed != null && capture?.captureClockEvidence == null) {
            rememberCapture(db, UploadQueueTable.USAGE, row.queueKey, observed)
            capture = capture?.copy(serverCaptureStartMillis = observed.serverTimes.first,
                serverCaptureEndMillis = observed.serverTimes.last, captureClockEpoch = observed.clockEpoch)
        }
        val kept = samples.filter { sample ->
            if (sample !is ExtractedUsageEvent) return@filter true
            val raw = sample.timestamp.toInstant().toEpochMilli()
            val evidence = observed ?: windows.snapshotFor(raw, snapshot)
            when (windows.decide(raw, capture?.queuedByServerMillis, evidence, clockKnown)) {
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
        if (kept.size == samples.size) return@forEach
        if (kept.isEmpty()) queue.deleteEntry(row)
        else db.updateUsageData(row, JsonSerializer.serializeQueueEntry(kept))
    }
}

/**
 * At check-in, under the research stop: each capture of this enrollment held for its clock ([AMBIGUOUS_CAPTURE_CLOCK],
 * build 92's holds included) whose possible time now lies outside every window returns to its queue with its own row
 * id and original authorization; one the owner still holds or erases stays held. Each release commits alone, and a
 * repeat finds nothing left to release.
 */
internal fun releaseClockHolds(db: ChronicleDb, windows: QueueCaptureWindows) {
    val owner = db.uploadServerDao().getConfiguredServer() ?: return
    val holds = db.localDataQuarantineDao()
    val columns = mutableMapOf<UploadQueueTable, List<TableColumn>>()
    var after = ""
    while (true) {
        val ids = holds.heldIds(AMBIGUOUS_CAPTURE_CLOCK, owner.studyId, owner.participantId, owner.sourceRandomDeviceId,
            "${owner.id}:${owner.createdAt}:", after, RELEASE_PAGE)
        ids.forEach { id -> holds.byId(id)?.let { prepareRelease(db, windows, it, columns)?.invoke() } }
        after = ids.lastOrNull() ?: return
    }
}

/**
 * Under the research stop, when the server names a new release: every row of this enrollment it refused by name
 * ([reasonPrefix]) returns to its queue with its own row id, exact archived values and original authorization, unless a
 * capture window now holds it. The upload sends it once more; a refusal under the new release quarantines it again.
 */
internal fun releaseRefusedRows(db: ChronicleDb, windows: QueueCaptureWindows, reasonPrefix: String, keptAside: List<String>,
                                eligible: (String) -> Boolean = { true }) {
    val owner = db.uploadServerDao().getConfiguredServer() ?: return
    val holds = db.localDataQuarantineDao()
    val columns = mutableMapOf<UploadQueueTable, List<TableColumn>>()
    // A 413 represents one wire item. Members of a sensor burst may span several archive pages.
    val bursts = mutableMapOf<String, MutableList<String>>()
    var after = ""
    while (true) {
        val ids = holds.heldIdsWithReasonPrefix(reasonPrefix, owner.studyId, owner.participantId, owner.sourceRandomDeviceId,
            "${owner.id}:${owner.createdAt}:", after, RELEASE_PAGE)
        for (id in ids) {
            if (!eligible(id)) continue
            val held = holds.byId(id) ?: continue
            if (keptAside.any(held.reason::startsWith)) continue
            if (held.httpStatus == 413) {
                // Older archives lack the original grouping. Never infer it from current settings.
                val value = db.lifecycleStateDao().get("$SIZE_RETRY_PREFIX$id")?.value ?: continue
                if (":burst:" in value) {
                    bursts.getOrPut(value.substringAfter(":burst:")) { mutableListOf() }.add(id)
                    continue
                }
                if (":row:" !in value) continue
            }
            prepareRelease(db, windows, held, columns)?.invoke()
        }
        after = ids.lastOrNull() ?: break
    }
    for ((group, ids) in bursts) {
        if (group.substringBefore(':').toIntOrNull() != ids.size) continue
        db.runInTransaction {
            // Decide every member against the same windows before moving even one reading.
            if (!completeBurst(db, ids)) return@runInTransaction
            val prepared = ids.map { id ->
                val held = holds.byId(id) ?: return@runInTransaction
                prepareRelease(db, windows, held, columns) ?: return@runInTransaction
            }
            prepared.forEach { it() }
        }
    }
}

private fun completeBurst(db: ChronicleDb, ids: List<String>): Boolean {
    val sql = db.openHelper.readableDatabase
    var identity: Triple<Long, Int, Long>? = null
    for (chunk in ids.chunked(DELETE_CHUNK)) {
        val query = """SELECT o.burstSeq, o.burstSize, e.settingsVersion, e.decisionSeq
            FROM capture_order o JOIN upload_queue_evidence e ON o.queueKey='QUARANTINE:' || e.rowId
            WHERE e.payloadType='QUARANTINE' AND e.rowId IN (${chunk.joinToString(",") { "?" }})
            AND o.producer IS NOT NULL AND o.burstSeq IS NOT NULL"""
        sql.query(query, chunk.toTypedArray()).use { rows ->
            if (rows.count != chunk.size) return false
            while (rows.moveToNext()) {
                val member = Triple(rows.getLong(0), rows.getInt(2), rows.getLong(3))
                if (identity == null) identity = member
                if (member != identity || rows.getInt(1) != ids.size) return false
            }
        }
    }
    return true
}

/** [required]: NOT NULL with no default, so a sample archived without it cannot return to its queue. */
private class TableColumn(val name: String, val type: String, val notNull: Boolean, val required: Boolean)

private fun prepareRelease(db: ChronicleDb, windows: QueueCaptureWindows, held: LocalDataQuarantineEntity,
                           columns: MutableMap<UploadQueueTable, List<TableColumn>>): (() -> Unit)? {
    val type = UploadQueueTable.entries.firstOrNull { it.uploaded && it.tableName == held.sourceTable } ?: return null
    val capture = db.uploadQueueEvidenceDao().get(UploadQueueTable.QUARANTINE.name, listOf(held.id)).singleOrNull()
    val owner = db.uploadServerDao().getConfiguredServer() ?: return null
    if (capture != null && db.decisionHeld(owner, capture.settingsVersion, capture.decisionSeq)) return null
    if (held.httpStatus == 413 && ((capture?.decisionSeq ?: 0) <= 0 || (capture?.settingsVersion ?: 0) <= 0 ||
            capture?.settingsVersion != held.settingsVersion)) return null
    // An archive this build cannot read stays held.
    val insert: () -> String? = try {
        if (type == UploadQueueTable.USAGE) usageRelease(db, windows, held, capture)
        else sampleRelease(db, windows, type, held, capture, columns.getOrPut(type) { tableColumns(db, type) })
    } catch (_: JSONException) {
        null
    } catch (_: IOException) {
        null
    } ?: return null
    return {
        db.runInTransaction {
            // Null: the queue already holds this row id, and the server stores an id once.
            insert()?.let { rowId ->
                db.uploadQueueEvidenceDao().put(listOf(capture?.copy(payloadType = type.name, rowId = rowId)
                    ?: UploadQueueEvidence(type.name, rowId, held.settingsVersion)))
                // Replacing the evidence above can delete its queue order. Restore the original burst last.
                if (type == UploadQueueTable.SENSOR) {
                    db.openHelper.writableDatabase.execSQL(
                        "UPDATE OR REPLACE capture_order SET queueKey=? WHERE queueKey=? AND burstSeq IS NOT NULL",
                        arrayOf("SENSOR:$rowId", "QUARANTINE:${held.id}"))
                }
            }
            // Zero marks an active retry. Erasing an archive otherwise erases its schedule too.
            if (held.httpStatus == 413) db.openHelper.writableDatabase.execSQL(
                "UPDATE lifecycle_state SET observedAt=0 WHERE key=?", arrayOf("$SIZE_RETRY_PREFIX${held.id}"))
            db.localDataQuarantineDao().delete(held)
        }
    }
}

private fun usageRelease(db: ChronicleDb, windows: QueueCaptureWindows, held: LocalDataQuarantineEntity,
                         capture: UploadQueueEvidence?): (() -> String?)? {
    val samples = JsonSerializer.deserializeQueueEntry(held.rawData)
    if (samples.any { it is ExtractedUsageEvent &&
            windows.decide(it.timestamp.toInstant().toEpochMilli(), capture?.queuedByServerMillis,
                capture?.captureClockEvidence) != WindowDecision.KEEP }) return null
    val owner = db.uploadServerDao().getConfiguredServer() ?: return null
    val key = held.sourceId.removePrefix("${owner.id}:${owner.createdAt}:").removePrefix("clock:").split(':', limit = 3)
    val written = key.getOrNull(0)?.toLongOrNull()
    val id = key.getOrNull(1)?.toLongOrNull()
    return if (written == null || id == null) null else {
        val queue = db.queueEntryData()
        val row = QueueEntry(written, id, held.rawData)
        val existing = queue.getByKeys(listOf(row.queueKey)).singleOrNull()
        val merged = existing?.let { (JsonSerializer.deserializeQueueEntry(it.data) + samples)
            .distinctBy { sample -> (sample as? ExtractedUsageEvent)?.clientEventId ?: sample } }
        val restored = merged?.let(JsonSerializer::serializeQueueEntry)
        val restore: () -> String? = {
            if (existing == null) queue.insertBoundedEntries(listOf(row))
            else db.updateUsageData(existing, checkNotNull(restored))
            row.queueKey
        }
        restore
    }
}

/** Both archive formats carry a sample's columns by name: build 92's upload hold as JSON values, its clock hold as cells. */
private fun sampleRelease(db: ChronicleDb, windows: QueueCaptureWindows, type: UploadQueueTable,
                          held: LocalDataQuarantineEntity, capture: UploadQueueEvidence?, columns: List<TableColumn>): (() -> String?)? {
    val row = JSONObject(held.rawData.toString(Charsets.UTF_8))
    val raw = capturedMillis(row.optString("timestamp")) ?: return null
    val observed = capture?.captureClockEvidence ?: if (type == UploadQueueTable.SENSOR) row.captureClockEvidence() else null
    if (windows.decide(raw, capture?.queuedByServerMillis, observed) != WindowDecision.KEEP) return null
    val values = row.columnValues(columns) ?: return null
    return values.getAsString("id")?.let { id ->
        if (type == UploadQueueTable.SENSOR && held.httpStatus == 413 &&
            db.sensorSampleDao().getByIds(listOf(id)).isNotEmpty()) return null
        val restore: () -> String? = {
            val inserted = db.openHelper.writableDatabase.insert(type.tableName, SQLiteDatabase.CONFLICT_IGNORE, values)
            id.takeIf { inserted != -1L }
        }
        restore
    }
}

private fun JSONObject.captureClockEvidence(): CaptureClockEvidence? {
    val start = optLong("serverCaptureStartMillis", Long.MIN_VALUE)
    val end = optLong("serverCaptureEndMillis", Long.MIN_VALUE)
    if (start == Long.MIN_VALUE || end < start || isNull("captureClockEpoch")) return null
    return CaptureClockEvidence(start..end, getString("captureClockEpoch"))
}

/** An archived sample's columns as its table takes them; null when a column its table requires is missing. */
private fun JSONObject.columnValues(columns: List<TableColumn>): ContentValues? {
    val values = ContentValues()
    for (column in columns) {
        val value = opt(column.name)
        // A non-finite REAL was archived as its name.
        val real = (value as? Number)?.toDouble() ?: (value as? String)?.toDoubleOrNull()
        when {
            value == null || value == JSONObject.NULL -> if (column.required) return null else if (!column.notNull) values.putNull(column.name)
            value is Boolean -> values.put(column.name, if (value) 1 else 0)
            column.type == "REAL" && real != null -> values.put(column.name, real)
            column.type == "INTEGER" && value is Number -> values.put(column.name, value.toLong())
            else -> values.put(column.name, value.toString())
        }
    }
    return values
}

private fun tableColumns(db: ChronicleDb, type: UploadQueueTable): List<TableColumn> =
    db.openHelper.writableDatabase.query("PRAGMA table_info(`${type.tableName}`)").use { rows ->
        val name = rows.getColumnIndexOrThrow("name")
        val sqlType = rows.getColumnIndexOrThrow("type")
        val notNull = rows.getColumnIndexOrThrow("notnull")
        val default = rows.getColumnIndexOrThrow("dflt_value")
        buildList {
            while (rows.moveToNext()) {
                val required = rows.getInt(notNull) == 1
                add(TableColumn(rows.getString(name), rows.getString(sqlType).uppercase(), required, required && rows.isNull(default)))
            }
        }
    }
