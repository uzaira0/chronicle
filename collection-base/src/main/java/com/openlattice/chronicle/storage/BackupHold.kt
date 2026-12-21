package com.openlattice.chronicle.storage

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** The order is allocated at capture, before a clock correction or an out-of-order retry. */
@Entity(tableName = "capture_order", indices = [Index(value = ["queueKey"], unique = true)])
data class CaptureOrder(@PrimaryKey(autoGenerate = true) val seq: Long, val queueKey: String,
    val burstSeq: Long?, val burstSize: Int?, val producer: ByteArray?)

@Entity(tableName = "backup_payload")
data class BackupPayload(
    @PrimaryKey val item: String, val sources: String, val rank: Int, val seq: Long, val position: Int,
    val captured: String, val settingsVersion: Int?, val decisionSeq: Long?, val payload: ByteArray,
)

/** Null acceptance means this destination still needs delivery. Covered and terminal copies leave this table. */
@Entity(tableName = "backup_copy", primaryKeys = ["item", "destination"],
    indices = [Index(value = ["destination", "lineage", "accepted"])])
data class BackupCopy(
    val item: String, val destination: String, val required: Boolean, val lineage: String?, val accepted: String?,
    val queueKey: String?, val settingsVersion: Int?, val decisionSeq: Long?, val queuedByServerMillis: Long?,
    val serverCaptureStartMillis: Long?, val serverCaptureEndMillis: Long?, val captureClockEpoch: String?,
)

@Entity(tableName = "backup_status")
data class BackupStatus(@PrimaryKey val destination: String, val lineage: String?, val boundary: String?, val release: Boolean, val protobuf: Boolean)

const val RETIRED_BACKUP_PREFIX = "retired-backup:"

@Entity(tableName = "release_span")
data class ReleaseSpan(
    @PrimaryKey val id: String, val destination: String, val source: String, val firstCapture: String,
    val lastCapture: String, val count: Long, val lineage: String, val accepted: String, val boundary: String?,
)

@Entity(tableName = "release_count", primaryKeys = ["destination", "source", "day"])
data class ReleaseCount(val destination: String, val source: String, val day: String, val releasedUnconfirmed: Long)

@Entity(tableName = "capture_policy", primaryKeys = ["moduleId", "revision"])
data class CapturePolicy(val moduleId: String, val revision: Int, val required: Boolean)

internal val BACKUP_MIGRATION = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE capture_order (seq INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
            "queueKey TEXT NOT NULL, burstSeq INTEGER, burstSize INTEGER, producer BLOB)")
        db.execSQL("CREATE UNIQUE INDEX index_capture_order_queueKey ON capture_order(queueKey)")
        db.execSQL("""CREATE TABLE backup_payload (item TEXT NOT NULL PRIMARY KEY, sources TEXT NOT NULL, rank INTEGER NOT NULL,
            seq INTEGER NOT NULL, position INTEGER NOT NULL, captured TEXT NOT NULL, settingsVersion INTEGER, decisionSeq INTEGER,
            payload BLOB NOT NULL)""")
        db.execSQL("""CREATE TABLE backup_copy (item TEXT NOT NULL, destination TEXT NOT NULL, required INTEGER NOT NULL,
            lineage TEXT, accepted TEXT, PRIMARY KEY(item,destination))""")
        db.execSQL("CREATE INDEX index_backup_copy_destination_lineage_accepted ON backup_copy(destination,lineage,accepted)")
        db.execSQL("""CREATE TABLE backup_status (destination TEXT NOT NULL PRIMARY KEY, lineage TEXT, boundary TEXT,
            release INTEGER NOT NULL, protobuf INTEGER NOT NULL)""")
        db.execSQL("""CREATE TABLE release_span (id TEXT NOT NULL PRIMARY KEY, destination TEXT NOT NULL, source TEXT NOT NULL,
            firstCapture TEXT NOT NULL, lastCapture TEXT NOT NULL, count INTEGER NOT NULL, lineage TEXT NOT NULL,
            accepted TEXT NOT NULL, boundary TEXT)""")
        db.execSQL("""CREATE TABLE release_count (destination TEXT NOT NULL, source TEXT NOT NULL, day TEXT NOT NULL,
            releasedUnconfirmed INTEGER NOT NULL, PRIMARY KEY(destination,source,day))""")
        db.execSQL("""CREATE TABLE capture_policy (moduleId TEXT NOT NULL, revision INTEGER NOT NULL, required INTEGER NOT NULL,
            PRIMARY KEY(moduleId,revision))""")
        db.execSQL("INSERT INTO capture_order(queueKey) SELECT payloadType || ':' || rowId FROM upload_queue_evidence ORDER BY rowid")
        db.execSQL("INSERT INTO capture_order(queueKey) SELECT 'DIAGNOSTICS:' || id " +
            "FROM upload_diagnostics WHERE deliveryState='PENDING' ORDER BY rowid")
        db.execSQL("INSERT INTO capture_order(queueKey) SELECT 'ACK:' || stableKey FROM pending_collection_acks ORDER BY sequence")
        db.execSQL("INSERT INTO capture_policy SELECT moduleId, appliedVersion, requiredApplied OR NOT serverEnabled FROM collection_module_state")
    }
}

/** A v9 hold has no original queue key or clock provenance. Keep it held without guessing either. */
internal val REPLAY_MIGRATION = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        for (column in listOf("queueKey TEXT", "settingsVersion INTEGER", "decisionSeq INTEGER",
                "queuedByServerMillis INTEGER", "serverCaptureStartMillis INTEGER", "serverCaptureEndMillis INTEGER",
                "captureClockEpoch TEXT")) {
            db.execSQL("ALTER TABLE backup_copy ADD COLUMN $column")
        }
    }
}

internal fun installBackupTriggers(db: SupportSQLiteDatabase) {
    for ((table, prefix, id) in listOf(Triple("upload_diagnostics", "DIAGNOSTICS", "id"),
            Triple("pending_collection_acks", "ACK", "stableKey"))) {
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS order_$table AFTER INSERT ON $table BEGIN
            INSERT INTO capture_order(queueKey) SELECT '$prefix:' || NEW.$id
            WHERE NOT EXISTS(SELECT 1 FROM capture_order WHERE queueKey='$prefix:' || NEW.$id); END""")
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS clear_order_$table AFTER DELETE ON $table BEGIN
            DELETE FROM capture_order WHERE queueKey='$prefix:' || OLD.$id; END""")
    }
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS clear_order_delivered AFTER UPDATE OF deliveryState ON upload_diagnostics
        WHEN NEW.deliveryState!='PENDING' BEGIN DELETE FROM capture_order WHERE queueKey='DIAGNOSTICS:' || NEW.id; END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS stamp_capture_order AFTER INSERT ON upload_queue_evidence BEGIN
        INSERT INTO capture_order(queueKey) SELECT NEW.payloadType || ':' || NEW.rowId
        WHERE NOT EXISTS(SELECT 1 FROM capture_order WHERE queueKey=NEW.payloadType || ':' || NEW.rowId); END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS clear_capture_order AFTER DELETE ON upload_queue_evidence BEGIN
        DELETE FROM capture_order WHERE queueKey=OLD.payloadType || ':' || OLD.rowId
            AND (burstSeq IS NULL OR NOT EXISTS(SELECT 1 FROM backup_payload WHERE item=queueKey)); END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS remember_capture_policy AFTER INSERT ON collection_module_state BEGIN
        INSERT OR REPLACE INTO capture_policy VALUES(NEW.moduleId,NEW.appliedVersion,
            NEW.requiredApplied OR NOT NEW.serverEnabled OR EXISTS(SELECT 1 FROM capture_policy
            WHERE moduleId=NEW.moduleId AND revision=NEW.appliedVersion AND required=1));
        UPDATE backup_copy SET required=1 WHERE (NEW.requiredApplied OR NOT NEW.serverEnabled) AND item IN
            (SELECT item FROM backup_payload WHERE instr(sources, ',' || NEW.moduleId || ',')>0); END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS clear_covered_payload AFTER DELETE ON backup_copy BEGIN
        DELETE FROM backup_payload WHERE item=OLD.item AND NOT EXISTS(SELECT 1 FROM backup_copy WHERE item=OLD.item); END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS clear_released_order AFTER DELETE ON backup_payload BEGIN
        DELETE FROM capture_order WHERE queueKey=OLD.item AND NOT EXISTS(
            SELECT 1 FROM sensor_samples WHERE id=substr(OLD.item,8) AND OLD.item GLOB 'SENSOR:*'); END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS clear_span_receipt AFTER DELETE ON release_span BEGIN
        DELETE FROM lifecycle_state WHERE key='release-span:' || OLD.id; END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS clear_counter_receipt AFTER DELETE ON release_count BEGIN
        DELETE FROM lifecycle_state WHERE key='release-count:' || OLD.destination || ':' || OLD.source || ':' || OLD.day; END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS clear_deleted_counts AFTER DELETE ON upload_servers BEGIN
        DELETE FROM lifecycle_state WHERE key GLOB 'deleted:' || OLD.id || ':' || OLD.createdAt || ':*'
            OR key GLOB 'confirmed:deleted:' || OLD.id || ':' || OLD.createdAt || ':*'; END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS clear_dropped_counts AFTER DELETE ON upload_servers BEGIN
        DELETE FROM lifecycle_state WHERE key GLOB 'dropped:' || OLD.id || ':' || OLD.createdAt || ':*'
            OR key GLOB 'confirmed:dropped:' || OLD.id || ':' || OLD.createdAt || ':*'; END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS clear_retired_backups AFTER DELETE ON backup_status BEGIN
        DELETE FROM lifecycle_state WHERE instr(key, '$RETIRED_BACKUP_PREFIX' || OLD.destination || ':')=1; END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS clear_backup_destination AFTER DELETE ON upload_servers BEGIN
        DELETE FROM backup_copy WHERE destination=OLD.id || ':' || OLD.createdAt;
        DELETE FROM backup_status WHERE destination=OLD.id || ':' || OLD.createdAt;
        DELETE FROM release_span WHERE destination=OLD.id || ':' || OLD.createdAt;
        DELETE FROM release_count WHERE destination=OLD.id || ':' || OLD.createdAt;
        DELETE FROM capture_policy; END""")
}
