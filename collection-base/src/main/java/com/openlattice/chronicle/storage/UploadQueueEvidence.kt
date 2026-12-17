package com.openlattice.chronicle.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.openlattice.chronicle.collection.CollectionUploadEvidence

/**
 * What a queued row was captured under: the settings revision and the phone's latest decision sequence. The server
 * authorizes the row by both, never by its capture time.
 */
@Entity(tableName = "upload_queue_evidence", primaryKeys = ["payloadType", "rowId"])
data class UploadQueueEvidence(val payloadType: String, val rowId: String, val settingsVersion: Int?, val decisionSeq: Long? = null,
    val queuedByServerMillis: Long? = null, val serverCaptureStartMillis: Long? = null, val serverCaptureEndMillis: Long? = null,
    val captureClockEpoch: String? = null)

val UploadQueueEvidence.captureClockEvidence: CaptureClockEvidence?
    get() {
        val start = serverCaptureStartMillis ?: return null
        val end = serverCaptureEndMillis ?: return null
        return captureClockEpoch?.takeIf { start <= end }?.let { CaptureClockEvidence(start..end, it) }
    }

@Dao
interface UploadQueueEvidenceDao {
    @Query("SELECT COALESCE(MAX(_rowid_), 0) FROM upload_queue_evidence")
    fun lastRowNumber(): Long

    /** The queues that received rows after evidence row [after]. */
    @Query("SELECT DISTINCT payloadType FROM upload_queue_evidence WHERE _rowid_ > :after")
    fun newPayloadTypes(after: Long): List<String>

    @Query("UPDATE upload_queue_evidence SET queuedByServerMillis=:upper WHERE _rowid_ > :after AND queuedByServerMillis IS NULL")
    fun markNewRowsQueuedBy(after: Long, upper: Long)

    @Query("UPDATE upload_queue_evidence SET serverCaptureStartMillis=:start, serverCaptureEndMillis=:end, captureClockEpoch=:epoch " +
        "WHERE payloadType=:type AND rowId=:id AND captureClockEpoch IS NULL")
    fun recordCapture(type: String, id: String, start: Long, end: Long, epoch: String)

    @Query("SELECT * FROM upload_queue_evidence WHERE payloadType = :type AND rowId IN (:ids)")
    fun get(type: String, ids: List<String>): List<UploadQueueEvidence>

    // Plain queue retries require the same authorization as ordinary paging. A sensor
    // with a burst identity may only be selected through the complete-burst loader.
    @Query("""SELECT e.rowId FROM upload_queue_evidence e
        WHERE e.payloadType=:type AND e.rowId IN (:ids) AND $SENDABLE_EVIDENCE
        AND (e.payloadType!='SENSOR' OR NOT EXISTS(
            SELECT 1 FROM capture_order WHERE queueKey='SENSOR:' || e.rowId AND burstSeq IS NOT NULL))""")
    fun sendableIds(type: String, ids: List<String>): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun put(rows: List<UploadQueueEvidence>)
}

const val APPLIED_DECISION_PREFIX = "applied-decision:"
const val DECISION_RECEIPT_PREFIX = "decision-receipt:"
const val DELIVERED_DECISION_PREFIX = "delivered-decision:"
const val SIZE_RETRY_PREFIX = "size:row:"
const val UNKNOWN_DECISION_PREFIX = "unknown-decision:"

// upload_servers has a single enrollment. Match its epoch and the two original capture headers before LIMIT.
internal const val DECISION_HELD = """EXISTS(SELECT 1 FROM upload_servers u JOIN lifecycle_state l
    ON l.key='$UNKNOWN_DECISION_PREFIX' || u.id || ':' || u.createdAt || ':' || e.decisionSeq)"""
internal const val DECISION_DELIVERED = """EXISTS(SELECT 1 FROM upload_servers u JOIN lifecycle_state l
    ON l.key='$DELIVERED_DECISION_PREFIX' || u.id || ':' || u.createdAt || ':' ||
        COALESCE((SELECT value FROM lifecycle_state WHERE key='$APPLIED_DECISION_PREFIX' || u.id || ':' ||
            u.createdAt || ':' || e.settingsVersion || ':' || e.decisionSeq), e.settingsVersion) || ':' || e.decisionSeq)"""
internal const val SENDABLE_EVIDENCE = "e.settingsVersion>0 AND e.decisionSeq>0 AND $DECISION_DELIVERED AND NOT $DECISION_HELD"
internal const val SENDABLE_SAMPLE = "SELECT 1 FROM upload_queue_evidence e WHERE e.rowId=s.id AND $SENDABLE_EVIDENCE"

const val QUEUE_CAPTURE_VERSION_KEY = "queue_capture_settings_version"

/** The sequence number of the phone's latest participant decision; it also identifies that decision's acknowledgment. */
const val DECISION_SEQ_KEY = "decision_seq"

/** Numbers the next decision. Call inside the transaction that queues its acknowledgment. */
fun ChronicleDb.nextDecisionSeq(): Long {
    val dao = lifecycleStateDao()
    val next = Math.addExact(dao.get(DECISION_SEQ_KEY)?.value?.toLong() ?: 0L, 1L)
    dao.upsert(LifecycleStateEntity(DECISION_SEQ_KEY, next.toString(), System.currentTimeMillis()))
    return next
}

/** Every insert stamps the applied policy in the same SQLite transaction as its queue row. */
val UPLOAD_EVIDENCE_CALLBACK = object : RoomDatabase.Callback() {
    override fun onOpen(db: SupportSQLiteDatabase) = installUploadEvidenceTriggers(db)
}

private fun installUploadEvidenceTriggers(db: SupportSQLiteDatabase) {
    installBackupTriggers(db)
    val eraseDelivered = """DELETE FROM lifecycle_state
        WHERE instr(key, '$DELIVERED_DECISION_PREFIX' || OLD.id || ':' || OLD.createdAt || ':')=1
        OR instr(key, '$DECISION_RECEIPT_PREFIX' || OLD.id || ':' || OLD.createdAt || ':')=1
        OR instr(key, '$APPLIED_DECISION_PREFIX' || OLD.id || ':' || OLD.createdAt || ':')=1;"""
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS erase_delivered_decisions AFTER DELETE ON upload_servers BEGIN $eraseDelivered END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS reset_delivered_decisions AFTER UPDATE ON upload_servers
        WHEN OLD.createdAt IS NOT NEW.createdAt OR OLD.url IS NOT NEW.url OR OLD.studyId IS NOT NEW.studyId
        OR OLD.participantId IS NOT NEW.participantId OR OLD.sourceRandomDeviceId IS NOT NEW.sourceRandomDeviceId
        OR OLD.enrollmentIssuedAtEpochMillis IS NOT NEW.enrollmentIssuedAtEpochMillis BEGIN $eraseDelivered END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS erase_sensor_cutoffs AFTER DELETE ON upload_servers BEGIN
        DELETE FROM lifecycle_state WHERE key='sensor-cutoff:' || OLD.id || ':' || OLD.createdAt
            OR instr(key, '$SENSOR_CUTOFF_HOLD' || OLD.id || ':' || OLD.createdAt || ':')=1; END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS erase_unknown_decisions AFTER DELETE ON upload_servers BEGIN
        DELETE FROM lifecycle_state WHERE instr(key, '$UNKNOWN_DECISION_PREFIX' || OLD.id || ':' || OLD.createdAt || ':')=1; END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS erase_size_retry AFTER DELETE ON local_data_quarantine BEGIN
        DELETE FROM lifecycle_state WHERE key='$SIZE_RETRY_PREFIX' || OLD.id AND observedAt>0; END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS erase_size_wait AFTER DELETE ON upload_servers BEGIN
        DELETE FROM lifecycle_state WHERE key GLOB 'size:*:' || OLD.id || ':' || OLD.createdAt || ':*'; END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS erase_quarantine_evidence AFTER DELETE ON local_data_quarantine BEGIN
        DELETE FROM upload_queue_evidence WHERE payloadType='QUARANTINE' AND rowId=OLD.id; END""")
    UploadQueueTable.entries.filter { it.uploaded }.forEach { type ->
        val table = type.tableName
        val key = if (type == UploadQueueTable.USAGE) "NEW.writeTimestamp || ':' || NEW.id" else "NEW.id"
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS capture_${table}_version AFTER INSERT ON `$table` BEGIN
            INSERT OR IGNORE INTO upload_queue_evidence (payloadType, rowId, settingsVersion, decisionSeq)
            VALUES ('${type.name}', $key, NULLIF(COALESCE((SELECT CAST(value AS INTEGER) FROM lifecycle_state WHERE `key` = '$QUEUE_CAPTURE_VERSION_KEY'),
                (SELECT MAX(appliedVersion) FROM collection_module_state)), ${CollectionUploadEvidence.UNKNOWN_SETTINGS_VERSION}),
                NULLIF((SELECT CAST(value AS INTEGER) FROM lifecycle_state WHERE `key` = '$DECISION_SEQ_KEY'),
                ${CollectionUploadEvidence.UNKNOWN_DECISION_SEQ})); END""")
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS erase_${table}_version AFTER DELETE ON `$table` BEGIN
            DELETE FROM upload_queue_evidence WHERE payloadType = '${type.name}' AND rowId = ${key.replace("NEW.", "OLD.")}; END""")
    }
}

/**
 * Version 2: rows carry their decision sequence instead of a server hold, and module state
 * drops the policy snapshot and disable disposition. Rows already queued keep their revision and upload without a
 * sequence. The capture triggers name the old column, so they go first; [UPLOAD_EVIDENCE_CALLBACK] reinstalls them.
 */
internal val DECISION_SEQ_MIGRATION = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        UploadQueueTable.entries.filter { it.uploaded }.forEach { type ->
            db.execSQL("DROP TRIGGER IF EXISTS capture_${type.tableName}_version")
            db.execSQL("DROP TRIGGER IF EXISTS erase_${type.tableName}_version")
        }
        rebuild(db, "upload_queue_evidence", "`payloadType` TEXT NOT NULL, `rowId` TEXT NOT NULL, `settingsVersion` INTEGER, " +
            "`decisionSeq` INTEGER, PRIMARY KEY(`payloadType`, `rowId`)", "payloadType, rowId, settingsVersion")
        rebuild(db, "collection_module_state", "`moduleId` TEXT NOT NULL, `serverEnabled` INTEGER NOT NULL, " +
            "`decision` TEXT NOT NULL, `decidedAtEpochMillis` INTEGER, `requiredApplied` INTEGER NOT NULL, " +
            "`appliedVersion` INTEGER NOT NULL, PRIMARY KEY(`moduleId`)",
            "moduleId, serverEnabled, decision, decidedAtEpochMillis, requiredApplied, appliedVersion")
    }

    private fun rebuild(db: SupportSQLiteDatabase, table: String, columns: String, kept: String) {
        db.execSQL("CREATE TABLE `${table}_new` ($columns)")
        db.execSQL("INSERT INTO `${table}_new` ($kept) SELECT $kept FROM `$table`")
        // Empty the source in bounded statements so DROP cannot journal the whole table in memory.
        db.compileStatement("DELETE FROM `$table` WHERE rowid IN (SELECT rowid FROM `$table` LIMIT 1000)").use { statement ->
            do {
                val deleted = statement.executeUpdateDelete()
            } while (deleted > 0)
        }
        db.execSQL("DROP TABLE `$table`")
        db.execSQL("ALTER TABLE `${table}_new` RENAME TO `$table`")
    }
}

/** Existing rows have no clock evidence. The captured timestamp and authorization stay as recorded. */
internal val QUEUED_TIME_MIGRATION = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE upload_queue_evidence ADD COLUMN queuedByServerMillis INTEGER")
    }
}

/** Measured live observations retain their evidence through nested writes, check-ins and upload retries. */
internal val QUEUE_CAPTURE_TIME_MIGRATION = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE upload_queue_evidence ADD COLUMN serverCaptureStartMillis INTEGER")
        db.execSQL("ALTER TABLE upload_queue_evidence ADD COLUMN serverCaptureEndMillis INTEGER")
        db.execSQL("ALTER TABLE upload_queue_evidence ADD COLUMN captureClockEpoch TEXT")
    }
}
