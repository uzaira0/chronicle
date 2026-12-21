package com.openlattice.chronicle.collection.state

import android.content.Context
import android.database.Cursor
import com.openlattice.chronicle.collection.directboot.DirectBootStop
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.upload.BACKUP_DECISION_HELD
import com.openlattice.chronicle.services.upload.PROXY_PENDING
import com.openlattice.chronicle.services.upload.PROXY_SIZE
import com.openlattice.chronicle.services.upload.SERVER_DISCARDED_CAPTURE
import com.openlattice.chronicle.services.upload.SERVER_SIZE
import com.openlattice.chronicle.services.upload.UPLOAD_REJECTED_REASON
import com.openlattice.chronicle.services.upload.backupDestination
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UNKNOWN_DECISION_PREFIX
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.storage.CaptureClockEvidence
import com.openlattice.chronicle.time.ServerClock
import java.time.OffsetDateTime
import java.util.UUID
import org.json.JSONObject

/** A missing-decision hold belongs to the enrollment and decision, across settings revisions. */
internal const val STOP_EVIDENCE_HELD = """EXISTS(SELECT 1 FROM upload_servers u JOIN lifecycle_state l
    ON l.key='$UNKNOWN_DECISION_PREFIX' || u.id || ':' || u.createdAt || ':' || e.decisionSeq)"""

internal fun heldEvidence(type: UploadQueueTable, id: String) = """EXISTS(SELECT 1 FROM upload_queue_evidence e
    WHERE e.payloadType='${type.name}' AND e.rowId=$id AND $STOP_EVIDENCE_HELD)"""

private val liveTables = UploadQueueTable.entries.filter { it.uploaded }
private val sensors = AndroidCollectionSource.entries.mapNotNull { source ->
    source.sensorType?.let { it.name to source.id }
}.toMap()

private fun UploadQueueTable.source() = queueSource().id

private fun UploadQueueTable.liveKey() =
    if (this == UploadQueueTable.USAGE) "writeTimestamp || ':' || id" else "id"

internal val stopHolds = """(reason IN ('$SERVER_DISCARDED_CAPTURE','$AMBIGUOUS_CAPTURE_CLOCK',
    '$SERVER_SIZE','$PROXY_SIZE','$PROXY_PENDING') OR reason GLOB '$SERVER_DISCARDED_CAPTURE:*')"""

private const val STOP_ARCHIVES = """(studyId=? AND participantId=? AND randomDeviceId=? AND instr(sourceId,?)=1)"""

private fun UploadServerEntity.archiveArgs() =
    arrayOf(studyId, participantId, sourceRandomDeviceId, "$backupDestination:")

private fun archivesToDelete(terminal: Boolean): String {
    if (terminal) return STOP_ARCHIVES
    return """$STOP_ARCHIVES AND ($stopHolds OR reason GLOB '$UPLOAD_REJECTED_REASON*'
        OR EXISTS(SELECT 1 FROM collection_module_state WHERE serverEnabled AND requiredApplied AND decision='DECLINED'))
        AND NOT ${heldEvidence(UploadQueueTable.QUARANTINE, "local_data_quarantine.id")}"""
}

// A receipt from the current database remains protected unless the participant declined its source.
// A pending copy or a replay still awaiting acceptance cannot be delivered after the stop.
private fun copiesToDelete(terminal: Boolean): String {
    if (terminal) return "c.destination=?"
    return """c.destination=? AND NOT $BACKUP_DECISION_HELD AND (c.accepted IS NULL
        OR c.lineage<>(SELECT lineage FROM backup_status WHERE destination=c.destination)
        OR c.queueKey NOT GLOB 'ACK:*' AND EXISTS(SELECT 1 FROM collection_module_state m WHERE m.decision='DECLINED'
            AND instr(p.sources, ',' || m.moduleId || ',')>0))"""
}

/** Only rows definitely erased by the matching closed stop interval or its pre-stop boundary. */
internal class ResumedStopCounts(val interval: LongRange) {
    val counts = mutableMapOf<String, Int>()
    private val usage = hashSetOf<UUID>()
    private val bursts = hashSetOf<Long>()

    fun buffered(context: Context, db: ChronicleDb, owner: UploadServerEntity, windows: QueueCaptureWindows) {
        val queuedBy = ServerClock.of(context).serverUpperBoundNow() ?: return
        val removed = mutableMapOf<String, String>()
        DirectBootStop.settle(context, db, owner) { sample ->
            val source = sensors[sample.sensorType] ?: return@settle false
            val raw = runCatching { OffsetDateTime.parse(sample.timestamp).toInstant().toEpochMilli() }
                .getOrNull() ?: return@settle false
            val start = sample.serverCaptureStartMillis
            val end = sample.serverCaptureEndMillis
            val epoch = sample.captureClockEpoch
            val observed = epoch?.let {
                if (start != null && end != null && end >= start) CaptureClockEvidence(start..end, it) else null
            }
            if (!windows.erasedByStop(interval, raw, queuedBy, observed)) return@settle false
            removed[sample.id] = source
            true
        }
        db.excludeRoomCopies(owner, removed)
        removed.values.forEach { add(it) }
    }

    fun event(event: ExtractedUsageEvent) {
        if (event.clientEventId?.let(usage::add) != false) add(event.stopSource())
    }

    fun sample(type: UploadQueueTable, row: Cursor) {
        if (type != UploadQueueTable.SENSOR) return add(type.source())
        if (!row.isNull(7) && !bursts.add(row.getLong(7))) return
        sensors[row.getString(6)]?.let { add(it) }
    }

    private fun add(source: String) {
        counts[source] = (counts[source] ?: 0) + 1
    }
}

private fun ExtractedUsageEvent.stopSource() =
    (snapshotSource ?: AndroidCollectionSource.USAGE_EVENTS).id

/**
 * Count logical observations, never diagnostic messages, labels, evidence or acknowledgments.
 * A usage entry may hold multiple events, and a held sensor burst occupies multiple SQLite rows.
 * The caller owns the write barrier and the transaction that removes these copies.
 */
internal fun ChronicleDb.stopCounts(owner: UploadServerEntity, terminal: Boolean = false,
                                    context: Context? = null): Map<String, Int> {
    check(inTransaction())
    val current = checkNotNull(uploadServerDao().getConfiguredServer())
    check(current.backupDestination == owner.backupDestination && current.enrollmentIdentity() == owner.enrollmentIdentity())
    val observations = StopObservations(this, owner, terminal)
    observations.countArchived()
    observations.countLive()
    observations.countReplays()
    if (context != null) {
        // A partial drain can leave the same encrypted readings both here and in Room, including
        // evidence we are not permitted to erase. Never count the file copy of those readings.
        val buffered = mutableMapOf<String, String>()
        DirectBootStop.visit(context, this, owner, terminal) { batch ->
            for (sample in batch) sensors[sample.sensorType]?.let { buffered[sample.id] = it }
        }
        excludeRoomCopies(owner, buffered)
        buffered.values.forEach { observations.add(it) }
    }
    return observations.counts
}

// A partial drain can put one observation in several stores. Deduplicate in the same order they are read.
private class StopObservations(db: ChronicleDb, private val owner: UploadServerEntity, private val terminal: Boolean) {
    private val sql = db.openHelper.readableDatabase
    val counts = mutableMapOf<String, Int>()
    private val usage = hashSetOf<UUID>()
    private val archived = hashSetOf<String>()
    private val bursts = hashSetOf<Long>()
    fun add(source: String, count: Int = 1) {
        if (count > 0) counts[source] = Math.addExact(counts[source] ?: 0, count)
    }

    private fun addUsage(bytes: ByteArray) {
        val events = runCatching { JsonSerializer.deserializeQueueEntry(bytes) }.getOrNull()
        if (events == null) return add(AndroidCollectionSource.USAGE_EVENTS.id)
        for (event in events) {
            if (event is ExtractedUsageEvent) {
                if (event.clientEventId?.let(usage::add) == false) continue
                add(event.stopSource())
            } else add(AndroidCollectionSource.USAGE_EVENTS.id)
        }
    }

    fun countArchived() {
        sql.query("""SELECT q.sourceTable,q.sourceId,substr(q.rawData,1,1048576),o.burstSeq
            FROM local_data_quarantine q LEFT JOIN capture_order o ON o.queueKey='QUARANTINE:' || q.id
            WHERE ${archivesToDelete(terminal).replace("local_data_quarantine.id", "q.id")}""", owner.archiveArgs()).use { rows ->
            while (rows.moveToNext()) addArchive(rows)
        }
    }

    private fun addArchive(rows: Cursor) {
        val table = liveTables.firstOrNull { it.tableName == rows.getString(0) } ?: return
        if (table == UploadQueueTable.USAGE) {
            return addUsage(rows.getBlob(2))
        }
        val id = rows.getString(1).removePrefix("${owner.backupDestination}:").removePrefix("clock:").substringBefore(':')
        if (!archived.add("${table.name}:$id")) return
        if (!rows.isNull(3) && !bursts.add(rows.getLong(3))) return
        if (table == UploadQueueTable.SENSOR) {
            val type = runCatching { JSONObject(rows.getBlob(2).toString(Charsets.UTF_8)).getString("sensorType") }.getOrNull()
            sensors[type]?.let { add(it) }
        } else add(table.source())
    }

    fun countLive() {
        for (table in liveTables) countTable(table)
    }

    private fun countTable(table: UploadQueueTable) {
        val filter = if (terminal) "1" else "NOT " + heldEvidence(table, table.liveKey())
        val name = table.tableName
        when (table) {
            UploadQueueTable.USAGE -> sql.query("SELECT data FROM dataQueue WHERE $filter").use { rows ->
                while (rows.moveToNext()) addUsage(rows.getBlob(0))
            }
            UploadQueueTable.SENSOR -> sql.query("""SELECT id,sensorType,o.burstSeq FROM sensor_samples
                LEFT JOIN capture_order o ON o.queueKey='SENSOR:' || id WHERE $filter""").use { rows ->
                while (rows.moveToNext()) addSensor(rows)
            }
            else -> sql.query("SELECT count(*) FROM `$name` WHERE $filter").use { rows ->
                check(rows.moveToFirst())
                add(table.source(), rows.getInt(0))
            }
        }
    }

    private fun addSensor(rows: Cursor) {
        if (archived.isNotEmpty() && "SENSOR:${rows.getString(0)}" in archived) return
        if (!rows.isNull(2) && !bursts.add(rows.getLong(2))) return
        sensors[rows.getString(1)]?.let { add(it) }
    }

    fun countReplays() {
        // Pending replays also have a live or archived representation. Count each item at most once.
        sql.query("""SELECT p.item,p.sources,o.burstSeq FROM backup_copy c JOIN backup_payload p USING(item)
            LEFT JOIN capture_order o ON o.queueKey=p.item
            WHERE ${copiesToDelete(terminal)} AND NOT EXISTS(SELECT 1 FROM upload_queue_evidence e
                WHERE e.payloadType=substr(c.item,1,instr(c.item,':')-1) AND e.rowId=substr(c.item,instr(c.item,':')+1))""",
            arrayOf(owner.backupDestination)).use { rows ->
            while (rows.moveToNext()) addReplay(rows)
        }
    }

    private fun addReplay(rows: Cursor) {
        val item = rows.getString(0)
        if (item in archived || liveTables.none { item.startsWith("${it.name}:") }) return
        if (item.startsWith("USAGE:") && !usage.add(UUID.fromString(item.substringAfter(':')))) return
        if (!rows.isNull(2) && !bursts.add(rows.getLong(2))) return
        val source = rows.getString(1).trim(',').substringBefore(',')
        if (AndroidCollectionSource.fromIdOrNull(source) != null) add(source)
    }
}

private fun ChronicleDb.excludeRoomCopies(owner: UploadServerEntity, buffered: MutableMap<String, String>) {
    if (buffered.isEmpty()) return
    val sql = openHelper.readableDatabase
    sql.query("""SELECT sourceId FROM local_data_quarantine WHERE sourceTable='sensor_samples'
        AND instr(sourceId,?)=1""", arrayOf("${owner.backupDestination}:")).use { rows ->
        while (rows.moveToNext()) {
            buffered.remove(rows.getString(0).removePrefix("${owner.backupDestination}:")
                .removePrefix("clock:").substringBefore(':'))
        }
    }
    for (ids in buffered.keys.chunked(400)) {
        val binds = ids.joinToString(",") { "?" }
        sql.query("SELECT id FROM sensor_samples WHERE id IN ($binds)", ids.toTypedArray()).use { rows ->
            while (rows.moveToNext()) buffered.remove(rows.getString(0))
        }
        sql.query("SELECT item FROM backup_copy WHERE destination=? AND item IN ($binds)",
            (listOf(owner.backupDestination) + ids.map { "SENSOR:$it" }).toTypedArray()).use { rows ->
            while (rows.moveToNext()) buffered.remove(rows.getString(0).removePrefix("SENSOR:"))
        }
    }
}

/** Use the same predicates as the counter. Queue triggers own the corresponding evidence and last-copy payload. */
internal fun ChronicleDb.clearResumableCopies(owner: UploadServerEntity) {
    val sql = openHelper.writableDatabase
    for (table in liveTables) {
        sql.execSQL("DELETE FROM `${table.tableName}` WHERE NOT ${heldEvidence(table, table.liveKey())}")
    }
    sql.execSQL("DELETE FROM local_data_quarantine WHERE ${archivesToDelete(false)}", owner.archiveArgs())
    sql.execSQL("""DELETE FROM backup_copy WHERE rowid IN (SELECT c.rowid FROM backup_copy c
        JOIN backup_payload p USING(item) WHERE ${copiesToDelete(false)})""", arrayOf(owner.backupDestination))
}
