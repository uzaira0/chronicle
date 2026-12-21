package com.openlattice.chronicle.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

const val SENSOR_CUTOFF_HOLD = "sensor-cutoff-hold:"
private const val CUTOFF_HELD = """EXISTS(SELECT 1 FROM upload_servers u JOIN lifecycle_state l
    ON l.key='$SENSOR_CUTOFF_HOLD' || u.id || ':' || u.createdAt || ':' || c.burstSeq
    WHERE l.value NOT GLOB 'ready:*')"""

data class SensorSampleTypeCount(
    val sensorType: String,
    val count: Int,
)

interface SensorSampleQueries {
    @Query("SELECT * FROM sensor_samples WHERE id IN (:ids)")
    fun getByIds(ids: List<String>): List<SensorSampleEntry>

    @Query("SELECT * FROM sensor_samples ORDER BY timestamp ASC, id ASC LIMIT :limit")
    fun getOldest(limit: Int): List<SensorSampleEntry>

    // A sent burst must retry with its original identity even if a restored server stops advertising protobuf.
    @Query("""SELECT s.* FROM sensor_samples s WHERE s.sensorType NOT IN (:excludedTypes)
        AND EXISTS($SENDABLE_SAMPLE AND e.payloadType='SENSOR')
        AND NOT EXISTS(SELECT 1 FROM capture_order WHERE queueKey='SENSOR:' || s.id AND burstSeq IS NOT NULL)
        ORDER BY s.timestamp, s.id LIMIT :limit""")
    fun getOldestExcludingTypes(limit: Int, excludedTypes: List<String>): List<SensorSampleEntry>

    // A pause can erase a member after release. Exclude that burst before LIMIT so later rows still advance.
    // Walk capture order first. Reversing these joins scans every sensor key for each evidence row.
    @Query("""SELECT s.* FROM capture_order c CROSS JOIN sensor_samples s ON s.id=substr(c.queueKey,8)
        CROSS JOIN upload_queue_evidence e ON e.payloadType='SENSOR' AND e.rowId=s.id
        WHERE substr(c.queueKey,1,7)='SENSOR:' AND e.settingsVersion > 0 AND NOT $DECISION_HELD AND NOT $CUTOFF_HELD
        AND ((:sequenced AND e.decisionSeq > 0 AND $DECISION_DELIVERED) OR (NOT :sequenced AND e.decisionSeq IS NULL AND c.burstSeq IS NULL))
        AND (c.burstSeq IS NULL OR c.burstSeq IN (
            SELECT o.burstSeq FROM capture_order o JOIN upload_queue_evidence b
                ON b.payloadType='SENSOR' AND b.rowId=substr(o.queueKey,8)
            WHERE o.queueKey GLOB 'SENSOR:*' AND o.burstSeq IS NOT NULL
            GROUP BY o.burstSeq,b.settingsVersion,b.decisionSeq HAVING COUNT(*)=MAX(o.burstSize)))
        AND s.sensorType NOT IN (:excludedTypes) ORDER BY c.seq LIMIT :limit""")
    fun nextRowsWithSettings(limit: Int, excludedTypes: List<String>, sequenced: Boolean): List<SensorSampleEntry>

    @Query("SELECT COUNT(*) FROM sensor_samples")
    fun count(): Int

    @Query("SELECT sensorType, COUNT(*) AS count FROM sensor_samples GROUP BY sensorType ORDER BY count DESC, sensorType ASC")
    fun countBySensorType(): List<SensorSampleTypeCount>
}

@Dao
interface SensorSampleDao : BoundedQueueWriter, SensorSampleQueries {
    @Transaction
    fun insertAll(samples: List<SensorSampleEntry>) = insertAllUnchecked(
        boundedRows(
            UploadQueueTable.SENSOR, samples, SensorSampleEntry::persistedPayloadBytes,
        ) { it.id },
    )

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertAllUnchecked(samples: List<SensorSampleEntry>)

    @Query("DELETE FROM sensor_samples WHERE id IN (:ids)")
    fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM sensor_samples")
    fun deleteAll(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertDeadLetters(deadLetters: List<SensorSampleDeadLetterEntity>)

    /** Moves malformed rows out of the active queue without claiming network delivery. */
    @Transaction
    fun quarantineMalformed(
        deadLetters: List<SensorSampleDeadLetterEntity>,
        sampleIds: List<String>,
    ) {
        insertDeadLetters(deadLetters)
        deleteByIds(sampleIds)
    }

    @Query("DELETE FROM sensor_samples WHERE sensorType = :sensorType")
    fun deleteSamplesBySensorType(sensorType: String): Int

    @Query("DELETE FROM sensor_sample_dead_letters WHERE sensorType = :sensorType")
    fun deleteDeadLettersBySensorType(sensorType: String): Int
}

/** The SQL page bounds new captures. A restored burst keeps its original membership across page boundaries. */
fun ChronicleDb.sensorUploadPage(limit: Int, excludedTypes: List<String>): List<SensorSampleEntry> {
    val dao = sensorSampleDao()
    val page = dao.nextRowsWithSettings(limit, excludedTypes, sequenced = true)
    if (page.isEmpty()) return page
    val sql = openHelper.readableDatabase
    val keys = page.map { "SENSOR:${it.id}" }
    val (seq, size) = sql.query("""SELECT burstSeq,MAX(burstSize) FROM capture_order
        WHERE queueKey IN (${keys.joinToString(",") { "?" }}) AND burstSeq IS NOT NULL
        GROUP BY burstSeq HAVING count(*) <> MAX(burstSize) ORDER BY burstSeq LIMIT 1""", keys.toTypedArray()).use { rows ->
        if (!rows.moveToFirst()) return page
        rows.getLong(0) to rows.getInt(1)
    }
    val ids = mutableListOf<String>()
    sql.query("""SELECT e.rowId FROM capture_order c JOIN upload_queue_evidence e
        ON e.rowId=substr(c.queueKey,8) AND e.payloadType='SENSOR'
        WHERE c.queueKey GLOB 'SENSOR:*' AND c.burstSeq=? AND $SENDABLE_EVIDENCE ORDER BY c.seq""", arrayOf(seq)).use { rows ->
        while (rows.moveToNext()) ids.add(rows.getString(0))
    }
    val samples = ids.chunked(limit).flatMap(dao::getByIds).associateBy { it.id }
    if (samples.size != size || samples.values.any { it.sensorType in excludedTypes }) return emptyList()
    return ids.map(samples::getValue)
}

/** Restore the delayed body before a newly due row can push a burst over the normal page boundary. */
fun ChronicleDb.sensorRetryPage(ids: List<String>, excludedTypes: List<String>): List<SensorSampleEntry> {
    val sql = openHelper.readableDatabase
    val dao = sensorSampleDao()
    data class Burst(val seq: Long, val size: Int, val version: Int, val decision: Long)
    val eligible = mutableMapOf<String, Burst>()
    val samples = mutableMapOf<String, SensorSampleEntry>()
    // A single replayed burst may span several SQLite parameter pages.
    for (chunk in ids.chunked(500)) {
        sql.query("""SELECT e.rowId,c.burstSeq,c.burstSize,e.settingsVersion,e.decisionSeq FROM upload_queue_evidence e
            JOIN capture_order c ON c.queueKey='SENSOR:' || e.rowId
            WHERE e.payloadType='SENSOR' AND e.rowId IN (${chunk.joinToString(",") { "?" }})
            AND c.burstSeq IS NOT NULL AND NOT $CUTOFF_HELD AND $SENDABLE_EVIDENCE""", chunk.toTypedArray()).use { rows ->
            while (rows.moveToNext()) {
                eligible[rows.getString(0)] = Burst(rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getLong(4))
            }
        }
        dao.getByIds(chunk.filter(eligible::containsKey)).filter { it.sensorType !in excludedTypes }
            .associateByTo(samples) { it.id }
    }
    val counts = samples.keys.groupingBy(eligible::getValue).eachCount()
    return ids.mapNotNull { id ->
        val burst = eligible[id] ?: return@mapNotNull null
        samples[id]?.takeIf { counts[burst] == burst.size }
    }
}
