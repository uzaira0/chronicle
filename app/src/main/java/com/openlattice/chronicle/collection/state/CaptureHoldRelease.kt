package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.services.upload.decisionHeld
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.storage.CaptureClockEvidence
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LocalDataQuarantineDao
import com.openlattice.chronicle.storage.LocalDataQuarantineEntity
import androidx.sqlite.db.SupportSQLiteDatabase
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.SIZE_RETRY_PREFIX
import com.openlattice.chronicle.storage.UploadQueueEvidence
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.capturedMillis
import com.openlattice.chronicle.storage.captureClockEvidence
import com.openlattice.chronicle.storage.updateUsageData
import com.openlattice.chronicle.storage.queueKey
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

private const val RELEASE_PAGE = 256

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
            val held = releasableRefusal(holds, id, keptAside, eligible) ?: continue
            when (val route = refusedRoute(db, id, held)) {
                RefusedRoute.Alone -> prepareRelease(db, windows, held, columns)?.invoke()
                is RefusedRoute.Burst -> bursts.getOrPut(route.group) { mutableListOf() }.add(id)
                RefusedRoute.Kept -> Unit
            }
        }
        after = ids.lastOrNull() ?: break
    }
    releaseBursts(db, windows, bursts, columns)
}

/** The held row [id] unless it is not [eligible] or its reason is one of [keptAside]. */
private fun releasableRefusal(holds: LocalDataQuarantineDao, id: String, keptAside: List<String>,
                              eligible: (String) -> Boolean): LocalDataQuarantineEntity? {
    if (!eligible(id)) return null
    val held = holds.byId(id) ?: return null
    return held.takeUnless { keptAside.any(held.reason::startsWith) }
}

/** How a refused row returns: alone, with the rest of its sensor burst, or not at all. */
private sealed interface RefusedRoute {
    object Alone : RefusedRoute
    object Kept : RefusedRoute
    class Burst(val group: String) : RefusedRoute
}

/** A row refused for its size (413) returns only by the grouping archived with it. */
private fun refusedRoute(db: ChronicleDb, id: String, held: LocalDataQuarantineEntity): RefusedRoute {
    if (held.httpStatus != 413) return RefusedRoute.Alone
    // Older archives lack the original grouping. Never infer it from current settings.
    val value = db.lifecycleStateDao().get("$SIZE_RETRY_PREFIX$id")?.value ?: return RefusedRoute.Kept
    return when {
        ":burst:" in value -> RefusedRoute.Burst(value.substringAfter(":burst:"))
        ":row:" in value -> RefusedRoute.Alone
        else -> RefusedRoute.Kept
    }
}

/** A burst returns only once every member is archived, each in one transaction. */
private fun releaseBursts(db: ChronicleDb, windows: QueueCaptureWindows, bursts: Map<String, List<String>>,
                          columns: MutableMap<UploadQueueTable, List<TableColumn>>) {
    for ((group, ids) in bursts) {
        if (group.substringBefore(':').toIntOrNull() != ids.size) continue
        db.runInTransaction { releaseBurst(db, windows, ids, columns) }
    }
}

private fun releaseBurst(db: ChronicleDb, windows: QueueCaptureWindows, ids: List<String>,
                         columns: MutableMap<UploadQueueTable, List<TableColumn>>) {
    val holds = db.localDataQuarantineDao()
    // Decide every member against the same windows before moving even one reading.
    if (!completeBurst(db, ids)) return
    val prepared = ids.map { id ->
        val held = holds.byId(id) ?: return
        prepareRelease(db, windows, held, columns) ?: return
    }
    prepared.forEach { it() }
}

private fun completeBurst(db: ChronicleDb, ids: List<String>): Boolean {
    val sql = db.openHelper.readableDatabase
    val identities = mutableSetOf<Triple<Long, Int, Long>>()
    return ids.chunked(DELETE_CHUNK).all { chunk -> burstChunkMatches(sql, chunk, ids.size, identities) }
}

/**
 * Every member of [chunk] is archived with its burst order, of a burst of [size], and shares the burst and decision of
 * every member seen so far ([identities] holds that one identity).
 */
private fun burstChunkMatches(sql: SupportSQLiteDatabase, chunk: List<String>, size: Int,
                              identities: MutableSet<Triple<Long, Int, Long>>): Boolean {
    val query = """SELECT o.burstSeq, o.burstSize, e.settingsVersion, e.decisionSeq
        FROM capture_order o JOIN upload_queue_evidence e ON o.queueKey='QUARANTINE:' || e.rowId
        WHERE e.payloadType='QUARANTINE' AND e.rowId IN (${chunk.joinToString(",") { "?" }})
        AND o.producer IS NOT NULL AND o.burstSeq IS NOT NULL"""
    sql.query(query, chunk.toTypedArray()).use { rows ->
        if (rows.count != chunk.size) return false
        while (rows.moveToNext()) {
            identities += Triple(rows.getLong(0), rows.getInt(2), rows.getLong(3))
            if (identities.size > 1 || rows.getInt(1) != size) return false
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
    if (!mayRelease(db, held, capture)) return null
    val insert = readRelease(db, windows, type, held, capture, columns) ?: return null
    return { commitRelease(db, type, held, capture, insert) }
}

/** No release while the owner holds the row's decision, nor for a size retry without the decision it was archived under. */
private fun mayRelease(db: ChronicleDb, held: LocalDataQuarantineEntity, capture: UploadQueueEvidence?): Boolean {
    val owner = db.uploadServerDao().getConfiguredServer() ?: return false
    if (capture != null && db.decisionHeld(owner, capture.settingsVersion, capture.decisionSeq)) return false
    return held.httpStatus != 413 || (capture?.decisionSeq ?: 0) > 0 && (capture?.settingsVersion ?: 0) > 0 &&
        capture?.settingsVersion == held.settingsVersion
}

/** The insert that returns [held] to its queue; null when the windows keep it held. An archive this build cannot read stays held. */
private fun readRelease(db: ChronicleDb, windows: QueueCaptureWindows, type: UploadQueueTable, held: LocalDataQuarantineEntity,
                        capture: UploadQueueEvidence?, columns: MutableMap<UploadQueueTable, List<TableColumn>>): (() -> String?)? =
    try {
        if (type == UploadQueueTable.USAGE) usageRelease(db, windows, held, capture)
        else sampleRelease(db, windows, type, held, capture, columns.getOrPut(type) { tableColumns(db, type) })
    } catch (_: JSONException) {
        null
    } catch (_: IOException) {
        null
    }

private fun commitRelease(db: ChronicleDb, type: UploadQueueTable, held: LocalDataQuarantineEntity, capture: UploadQueueEvidence?,
                          insert: () -> String?) {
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
    val values = keptColumnValues(windows, type, row, capture, columns) ?: return null
    val id = values.getAsString("id") ?: return null
    if (type == UploadQueueTable.SENSOR && held.httpStatus == 413 &&
        db.sensorSampleDao().getByIds(listOf(id)).isNotEmpty()) return null
    return {
        val inserted = db.openHelper.writableDatabase.insert(type.tableName, SQLiteDatabase.CONFLICT_IGNORE, values)
        id.takeIf { inserted != -1L }
    }
}

/** The archived sample's column values when the capture windows keep it; null when they do not or a required column is missing. */
private fun keptColumnValues(windows: QueueCaptureWindows, type: UploadQueueTable, row: JSONObject, capture: UploadQueueEvidence?,
                             columns: List<TableColumn>): ContentValues? {
    val raw = capturedMillis(row.capturedAtText()) ?: return null
    val observed = capture?.captureClockEvidence ?: if (type == UploadQueueTable.SENSOR) row.captureClockEvidence() else null
    if (windows.decide(raw, capture?.queuedByServerMillis, observed) != WindowDecision.KEEP) return null
    return row.columnValues(columns)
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
