package com.openlattice.chronicle.services.upload

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidCollectionSource.ACCESSIBILITY_INTERACTION
import com.openlattice.chronicle.collection.AndroidCollectionSource.ACTIVITY_RECOGNITION
import com.openlattice.chronicle.collection.AndroidCollectionSource.APP_NETWORK_USAGE
import com.openlattice.chronicle.collection.AndroidCollectionSource.AUDIO_ACTIVITY
import com.openlattice.chronicle.collection.AndroidCollectionSource.AUDIO_CONTENT
import com.openlattice.chronicle.collection.AndroidCollectionSource.BATTERY
import com.openlattice.chronicle.collection.AndroidCollectionSource.CONNECTIVITY
import com.openlattice.chronicle.collection.AndroidCollectionSource.DEVICE_LIFECYCLE
import com.openlattice.chronicle.collection.AndroidCollectionSource.DEVICE_SETTINGS
import com.openlattice.chronicle.collection.AndroidCollectionSource.HEALTH_CONNECT
import com.openlattice.chronicle.collection.AndroidCollectionSource.NOTIFICATIONS
import com.openlattice.chronicle.collection.AndroidCollectionSource.NOTIFICATION_ACTIVITY
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_ACCELEROMETER
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_GRAVITY
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_GYROSCOPE
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_LIGHT
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_LINEAR_ACCELERATION
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_MAGNETOMETER
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_PROXIMITY
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_ROTATION_VECTOR
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_SCREEN_ORIENTATION
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_SIGNIFICANT_MOTION
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_STEP_COUNTER
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_TILT_DETECTOR
import com.openlattice.chronicle.collection.AndroidCollectionSource.SLEEP_SEGMENTS
import com.openlattice.chronicle.collection.AndroidCollectionSource.UPLOAD_DIAGNOSTICS
import com.openlattice.chronicle.collection.AndroidCollectionSource.USAGE_EVENTS
import com.openlattice.chronicle.collection.AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS
import com.openlattice.chronicle.collection.AndroidCollectionSource.USER_IDENTIFICATION
import com.openlattice.chronicle.collection.state.capturedAtText
import com.openlattice.chronicle.collection.state.SharedUsageDisposition
import com.openlattice.chronicle.collection.state.sharedUsageDisposition
import com.openlattice.chronicle.collection.state.queueSource
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.storage.BackupStatus
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.DELIVERED_DECISION_PREFIX
import com.openlattice.chronicle.storage.RETIRED_BACKUP_PREFIX
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.UNKNOWN_DECISION_PREFIX
import com.openlattice.chronicle.storage.UploadQueueEvidence
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.storage.storedInstant
import java.util.UUID
import org.json.JSONObject

private val releaseOrder = listOf(
    SENSOR_GRAVITY, SENSOR_LINEAR_ACCELERATION, SENSOR_ROTATION_VECTOR, SENSOR_MAGNETOMETER,
    SENSOR_GYROSCOPE, SENSOR_ACCELEROMETER, SENSOR_LIGHT, SENSOR_PROXIMITY, SENSOR_SCREEN_ORIENTATION,
    SENSOR_TILT_DETECTOR, SENSOR_SIGNIFICANT_MOTION, SENSOR_STEP_COUNTER, APP_NETWORK_USAGE, AUDIO_ACTIVITY,
    SLEEP_SEGMENTS, ACTIVITY_RECOGNITION, HEALTH_CONNECT, AUDIO_CONTENT, ACCESSIBILITY_INTERACTION,
    NOTIFICATION_ACTIVITY, USER_IDENTIFICATION, NOTIFICATIONS, DEVICE_SETTINGS, CONNECTIVITY, BATTERY,
    DEVICE_LIFECYCLE, USAGE_EVENTS_ACTIVITY_CLASS, USAGE_EVENTS, UPLOAD_DIAGNOSTICS,
)

/** `dataQueue` holds App Usage rows only; the other usage-log owners have their own queues. */
internal val sharedUsageSources = listOf(USAGE_EVENTS)

private fun sources(table: UploadQueueTable, row: Any): List<AndroidCollectionSource> = when (row) {
    is UsageItem -> sharedUsageSources
        .filter { sharedUsageDisposition(it, row.sample as ExtractedUsageEvent) != SharedUsageDisposition.KEEP }
    is SensorSampleEntry -> listOf(AndroidCollectionSource.entries.single { it.sensorType?.name == row.sensorType })
    else -> listOf(table.queueSource())
}

internal fun discardSource(table: UploadQueueTable, row: Any): String = sources(table, row).first().id

internal val UploadServerEntity.backupDestination get() = "$id:$createdAt"

internal const val BACKUP_DECISION_HELD = """EXISTS(SELECT 1 FROM lifecycle_state l
    WHERE l.key='$UNKNOWN_DECISION_PREFIX' || c.destination || ':' || c.decisionSeq)"""

internal data class BackupRow(
    val item: String,
    val queueKey: String,
    val position: Int,
    val modules: List<AndroidCollectionSource>,
)

/** All mutations run inside the same Room transaction as the corresponding queue mutation. */
internal class BackupHolds(private val db: ChronicleDb, server: UploadServerEntity) {
    private val sql = db.openHelper.writableDatabase
    private val destination = server.backupDestination
    private val retiredPrefix = "$RETIRED_BACKUP_PREFIX$destination:"
    private val optional = mutableMapOf<Pair<String, Int>, Boolean>()

    private fun explicitlyOptional(source: AndroidCollectionSource, version: Int?): Boolean {
        if (version == null) return false
        return optional.getOrPut(source.id to version) {
            sql.query("""SELECT 1 FROM capture_policy p JOIN collection_module_state m USING(moduleId)
                WHERE p.moduleId=? AND p.revision=? AND p.required=0 AND m.serverEnabled=1 AND m.requiredApplied=0
                AND m.appliedVersion>=p.revision AND NOT EXISTS (
                    SELECT 1 FROM capture_policy later WHERE later.moduleId=p.moduleId
                    AND later.revision>p.revision AND later.required=1)""", arrayOf<Any?>(source.id, version)).use { it.moveToFirst() }
        }
    }

    /** Only an installation that has never seen the protocol may use the old receipt-only contract. */
    fun observe(response: BackupResponse?, upload: Boolean): Boolean {
        val previous = sql.query("SELECT lineage,boundary,release,protobuf FROM backup_status WHERE destination=?",
            arrayOf(destination)).use {
            if (it.moveToFirst()) BackupStatus(destination, it.getString(0), it.getString(1), it.getInt(2) == 1, it.getInt(3) == 1)
            else null
        }
        if (response == null && previous == null) return false
        if (upload) check(response?.lineage != null && response.accepted != null) { "Missing backup acceptance mark" }
        // Keep requiring marks after a partial advertisement. Only a valid status can authorize new bursts.
        if (previous == null) sql.execSQL("INSERT INTO backup_status VALUES(?,NULL,NULL,0,0)", arrayOf(destination))
        val lineage = response?.lineage
        if (lineage == null) {
            if (previous?.protobuf == true) sql.execSQL("UPDATE backup_status SET protobuf=0 WHERE destination=?",
                arrayOf(destination))
            return false
        }
        return applyLineage(response, lineage, previous, upload)
    }

    private fun applyLineage(response: BackupResponse, lineage: String, previous: BackupStatus?, upload: Boolean): Boolean {
        if (sql.query("SELECT 1 FROM lifecycle_state WHERE key=?", arrayOf(retiredPrefix + lineage)).use { it.moveToFirst() }) {
            check(!upload) { "Backup acceptance from a retired database" }
            return false
        }
        val current = previous?.takeIf { it.lineage == lineage }
        val priorBoundary = current?.boundary
        // A late upload can still acknowledge its own rows, but cannot revert policy or capabilities.
        if (priorBoundary != null && response.boundary != null && response.boundary < priorBoundary) return upload
        if (previous != null && current == null) {
            // Older queues recorded the pair only on copies until the first backup boundary arrived.
            sql.execSQL("""INSERT OR IGNORE INTO lifecycle_state(key,value,observedAt)
                SELECT ? || lineage,'retired',0 FROM (
                    SELECT lineage FROM backup_status WHERE destination=?
                    UNION SELECT lineage FROM backup_copy WHERE destination=?
                ) WHERE lineage<>?""", arrayOf(retiredPrefix, destination, destination, lineage))
            // Restore original decisions before their observations. Both operational queues validate the enrolled owner.
            sql.execSQL("""INSERT OR IGNORE INTO pending_collection_acks(stableKey,record)
                SELECT substr(c.queueKey,5),CAST(p.payload AS TEXT) FROM backup_copy c JOIN backup_payload p USING(item)
                WHERE c.destination=? AND c.accepted IS NOT NULL AND c.lineage<>? AND c.queueKey GLOB 'ACK:*'
                AND EXISTS(SELECT 1 FROM upload_servers WHERE id || ':' || createdAt=c.destination)
                ORDER BY c.decisionSeq,p.seq""", arrayOf(destination, lineage))
            sql.execSQL("""DELETE FROM lifecycle_state WHERE key IN (
                SELECT '$DELIVERED_DECISION_PREFIX' || destination || ':' || settingsVersion || ':' || decisionSeq
                FROM backup_copy WHERE destination=? AND accepted IS NOT NULL AND lineage<>? AND queueKey GLOB 'ACK:*')""",
                arrayOf(destination, lineage))
            sql.execSQL("""UPDATE upload_diagnostics SET deliveryState='PENDING'
                WHERE enrollmentEpoch=? AND deliveryState='DELIVERED' AND 'DIAGNOSTICS:' || id IN
                (SELECT queueKey FROM backup_copy WHERE destination=? AND accepted IS NOT NULL AND lineage<>?)""",
                arrayOf(destination, destination, lineage))
        }
        val boundary = response.boundary ?: priorBoundary
        val release = response.release ?: (current?.release == true)
        val protobuf = if (upload) current?.protobuf == true else response.protobuf
        sql.execSQL("UPDATE backup_status SET lineage=?,boundary=?,release=?,protobuf=? WHERE destination=?",
            arrayOf<Any?>(lineage, boundary, if (release) 1 else 0, if (protobuf) 1 else 0, destination))
        return true
    }

    private fun <T : Any, D : Any> itemKey(stream: QueueStream<T, D>, row: T): String {
        val id = if (row is UsageItem) checkNotNull((row.sample as ExtractedUsageEvent).clientEventId).toString()
            else stream.quarantineId(row)
        return "${stream.table.name}:$id"
    }

    /** A restored refusal already owns a backup copy. Only a first acceptance counts as a delivery. */
    fun <T : Any, D : Any> hold(stream: QueueStream<T, D>, row: T, evidence: UploadQueueEvidence?, response: BackupResponse): Boolean {
        val raw = stream.raw(row)
        val at = when (row) {
            is UsageItem -> (row.sample as ExtractedUsageEvent).timestamp.toString()
            is SensorSampleEntry -> row.timestamp
            else -> JSONObject(raw.toString(Charsets.UTF_8)).capturedAtText()
        }
        val observed = if (row is SensorSampleEntry && row.captureClockEpoch != null) {
            (evidence ?: UploadQueueEvidence(stream.table.name, stream.rowId(row), null)).copy(
                serverCaptureStartMillis = row.serverCaptureStartMillis, serverCaptureEndMillis = row.serverCaptureEndMillis,
                captureClockEpoch = row.captureClockEpoch)
        } else evidence
        val backup = BackupRow(itemKey(stream, row), "${stream.table.name}:${stream.rowId(row)}",
            (row as? UsageItem)?.index ?: 0, sources(stream.table, row))
        return save(backup, at, raw, evidence?.settingsVersion,
            evidence?.decisionSeq, response, observed)
    }

    fun save(row: BackupRow, at: String,
             raw: ByteArray, version: Int?, decision: Long?, response: BackupResponse,
             evidence: UploadQueueEvidence? = null): Boolean {
        val (item, queueKey, position) = row
        val rank = row.modules.maxOf { releaseOrder.indexOf(it).also { rank -> check(rank >= 0) } } + 1
        val required = row.modules.any { !explicitlyOptional(it, version) }
        val names = row.modules.joinToString(",", ",", ",") { it.id }
        if (queueKey.startsWith("AVAILABILITY:")) {
            sql.execSQL("INSERT INTO capture_order(queueKey) VALUES(?)", arrayOf(queueKey))
        }
        sql.execSQL("""INSERT OR IGNORE INTO backup_payload VALUES(?,?,?,
            COALESCE((SELECT seq FROM capture_order WHERE queueKey=?),0),?,?,?,?,?)""",
            arrayOf<Any?>(item, names, rank, queueKey, position, storedInstant(at), version, decision, raw))
        val inserted = sql.insert("backup_copy", SQLiteDatabase.CONFLICT_IGNORE, ContentValues().apply {
            put("item", item)
            put("destination", destination)
            put("required", required)
            put("queueKey", queueKey)
            put("settingsVersion", version)
            put("decisionSeq", decision)
            put("queuedByServerMillis", evidence?.queuedByServerMillis)
            put("serverCaptureStartMillis", evidence?.serverCaptureStartMillis)
            put("serverCaptureEndMillis", evidence?.serverCaptureEndMillis)
            put("captureClockEpoch", evidence?.captureClockEpoch)
        })
        val lineage = checkNotNull(response.lineage)
        sql.execSQL("""UPDATE backup_copy SET lineage=?,accepted=? WHERE item=? AND destination=?
            AND (accepted IS NULL OR lineage<>?)""", arrayOf(lineage, checkNotNull(response.accepted), item, destination, lineage))
        return inserted != -1L
    }

    /** Never settle prior acceptances with a pre-restore watermark. Only a fresh upload can replace
     * this local replay marker. Server lineages are numeric system-id:timeline pairs. */
    fun retryDecision(sequence: Long) {
        // A retry grant establishes protocol support even before the first status poll.
        // Persist that fact in the same transaction so unmarked responses can never drop the only copy.
        sql.execSQL("INSERT OR IGNORE INTO backup_status VALUES(?,NULL,NULL,0,0)", arrayOf(destination))
        val replay = "decision-retry"
        sql.execSQL("""UPDATE backup_copy SET lineage=? WHERE destination=? AND decisionSeq=?
            AND accepted IS NOT NULL AND NOT EXISTS(
                SELECT 1 FROM backup_status WHERE destination=? AND lineage<>backup_copy.lineage)
            AND queueKey NOT GLOB 'ACK:*' AND queueKey NOT GLOB 'DIAGNOSTICS:*'""",
            arrayOf<Any?>(replay, destination, sequence, destination))
        sql.execSQL("""INSERT OR IGNORE INTO lifecycle_state(key,value,observedAt)
            SELECT ?,'retired',0 WHERE EXISTS(SELECT 1 FROM backup_copy WHERE destination=? AND lineage=?)""",
            arrayOf(retiredPrefix + replay, destination, replay))
    }

    /** A late replay must not recreate a covered, erased or already acknowledged copy. */
    fun reaccepted(item: String, response: BackupResponse) {
        sql.execSQL("""UPDATE backup_copy SET lineage=?,accepted=? WHERE item=? AND destination=?
            AND accepted IS NOT NULL AND lineage<>?""", arrayOf(checkNotNull(response.lineage),
            checkNotNull(response.accepted), item, destination, response.lineage))
    }

    /** A fresh exact terminal receipt owns only this destination's still-pending replay. */
    fun discardReplay(copy: BackupReplay) {
        sql.compileStatement("""DELETE FROM backup_copy WHERE item=? AND destination=? AND accepted IS NOT NULL
            AND lineage<>(SELECT lineage FROM backup_status WHERE destination=?) AND settingsVersion=? AND decisionSeq=?""").use {
            it.bindString(1, copy.item)
            it.bindString(2, destination)
            it.bindString(3, destination)
            it.bindLong(4, checkNotNull(copy.evidence.settingsVersion).toLong())
            it.bindLong(5, checkNotNull(copy.evidence.decisionSeq))
            check(it.executeUpdateDelete() == 1)
        }
    }

    /** A replay refused by a proxy returns through the live queue with a pending backup copy.
     * Delete only that destination's matching pending copy. The last-copy trigger clears the payload. */
    fun <T : Any, D : Any> discardRestored(stream: QueueStream<T, D>, row: T, evidence: UploadQueueEvidence) {
        sql.execSQL("""DELETE FROM backup_copy WHERE item=? AND destination=? AND accepted IS NULL
            AND queueKey=? AND settingsVersion=? AND decisionSeq=?
            AND lineage<>(SELECT lineage FROM backup_status WHERE destination=?)""",
            arrayOf<Any?>(itemKey(stream, row), destination, "${stream.table.name}:${evidence.rowId}",
                evidence.settingsVersion, evidence.decisionSeq, destination))
    }

    /** The archive owns retry after a refusal. A pending copy still prevents pressure release. */
    fun quarantined(item: String) {
        sql.execSQL("""UPDATE backup_copy SET accepted=NULL WHERE item=? AND destination=?
            AND lineage<>(SELECT lineage FROM backup_status WHERE destination=?)""", arrayOf(item, destination, destination))
    }

    fun settle() {
        // Reports have their own acceptance marks. Releasing one must never create another span.
        sql.execSQL("""DELETE FROM release_span WHERE id IN (
            SELECT r.id FROM release_span r JOIN backup_status s USING(destination)
            JOIN lifecycle_state a ON a.key='release-span:' || r.id
            WHERE r.destination=? AND a.value GLOB s.lineage || ':*'
            AND (s.release=1 OR substr(a.value,-17)<s.boundary))""", arrayOf(destination))
        sql.execSQL("""DELETE FROM backup_copy WHERE rowid IN (
            SELECT c.rowid FROM backup_copy c JOIN backup_status s USING(destination)
            WHERE c.destination=? AND c.lineage=s.lineage AND c.accepted<s.boundary AND NOT $BACKUP_DECISION_HELD)""",
            arrayOf(destination))
        if (sql.query("SELECT 1 FROM backup_status WHERE destination=? AND release=1", arrayOf<Any?>(destination))
                .use { it.moveToFirst() }) {
            do {
                val released = db.releasePage(pressure = false)
            } while (released > 0)
        }
    }
}

/** Select whole payloads only. Every pending destination blocks deletion, even when another opted out. */
internal fun ChronicleDb.releasePage(pressure: Boolean, limit: Int = 256): Int {
    val sql = openHelper.writableDatabase
    check(sql.inTransaction())
    // A protobuf burst has one replay identity. Never truncate it at the pressure page boundary.
    // ACK copies share the stored diagnostics rank (29). Release them last, including older copies.
    val keys = sql.query("""SELECT GROUP_CONCAT(DISTINCT p.rowid)
        FROM backup_payload p JOIN backup_copy c USING(item)
        LEFT JOIN backup_status s USING(destination) LEFT JOIN capture_order o ON o.queueKey=p.item
        GROUP BY COALESCE(o.burstSeq,p.item)
        HAVING COUNT(CASE WHEN c.lineage=s.lineage AND NOT $BACKUP_DECISION_HELD THEN c.accepted END)=COUNT(*)
            AND (o.burstSeq IS NULL OR COUNT(DISTINCT p.item)=MAX(o.burstSize))
            AND (?=1 OR MIN(COALESCE(s.release,0))=1)
        ORDER BY CASE WHEN p.rank=29 THEN 2 ELSE MAX(c.required) END,p.rank,p.item GLOB 'ACK:*',
            MIN(p.seq),p.position,p.item LIMIT ?""",
        arrayOf<Any?>(if (pressure) 1 else 0, limit)).use { rows ->
        buildList {
            while (size < limit && rows.moveToNext()) {
                val ids = rows.getString(0).split(',').map(String::toLong)
                if (size + ids.size > MAX_SQL_BIND_PARAMETERS) break
                addAll(ids)
            }
        }
    }
    if (keys.isEmpty()) return 0
    val selected = keys.joinToString(",") { "?" }
    val args = keys.toTypedArray()
    if (diagnosticsAllowed()) recordReleaseSpans(selected, args)
    sql.execSQL("DELETE FROM backup_copy WHERE item IN (SELECT item FROM backup_payload WHERE rowid IN ($selected))", args)
    return keys.size
}

private fun ChronicleDb.recordReleaseSpans(selected: String, args: Array<Long>) {
    val sql = openHelper.writableDatabase
    val groups = """FROM backup_payload p JOIN backup_copy c USING(item) LEFT JOIN backup_status s USING(destination)
        WHERE p.rowid IN ($selected) GROUP BY c.destination,p.sources,substr(p.captured,1,10),c.lineage,c.accepted"""
    sql.query("""SELECT c.destination,p.sources,MIN(p.captured),MAX(p.captured),COUNT(*),c.lineage,c.accepted,
        CASE WHEN s.lineage=c.lineage THEN s.boundary END $groups""", args).use { rows ->
        while (rows.moveToNext()) {
            val destination = rows.getString(0)
            val day = rows.getString(2).take(10)
            rows.getString(1).trim(',').split(',').forEach { source ->
                // The UUIDv7 timestamp is also the immutable release time for every retry.
                val random = UUID.randomUUID()
                val id = UUID((System.currentTimeMillis() shl 16) or 0x7000L or (random.mostSignificantBits and 0xfff),
                    random.leastSignificantBits)
                sql.execSQL("INSERT INTO release_span VALUES(?,?,?,?,?,?,?,?,?)", arrayOf<Any?>(id.toString(),
                    destination, source, rows.getString(2), rows.getString(3), rows.getLong(4), rows.getString(5),
                    rows.getString(6), rows.getString(7)))
                sql.execSQL("INSERT OR IGNORE INTO release_count VALUES(?,?,?,0)", arrayOf<Any?>(destination, source, day))
                sql.execSQL("""UPDATE release_count SET releasedUnconfirmed=releasedUnconfirmed+? WHERE
                    destination=? AND source=? AND day=?""", arrayOf<Any?>(rows.getLong(4), destination, source, day))
            }
        }
    }
}
