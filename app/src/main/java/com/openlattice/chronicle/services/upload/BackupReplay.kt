package com.openlattice.chronicle.services.upload

import android.database.Cursor
import com.openlattice.chronicle.collection.state.QueueCaptureWindows
import com.openlattice.chronicle.collection.state.WindowDecision
import com.openlattice.chronicle.collection.state.enrollmentIdentity
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.storage.*

// SensorCapture and android_sensor_bursts accept at most this many readings per burst.
// A burst is one protobuf item, irrespective of the number of SQL pages storing its readings.
private const val MAX_SENSOR_BURST_READINGS = 32_000

/** A replay is read directly from the hold. It must never replace a live queue row with a reused key. */
internal class BackupReplay(
    val item: String, val position: Int, val payload: ByteArray, val evidence: UploadQueueEvidence,
    val burst: Long?, val burstSize: Int, table: UploadQueueTable,
) {
    val row by lazy(LazyThreadSafetyMode.NONE) { decode(table) }

    private fun decode(table: UploadQueueTable): Any? {
        if (table == UploadQueueTable.USAGE) {
            val key = evidence.rowId.split(':')
            val sample = JsonSerializer.deserializeQueueEntry(payload).single() as ExtractedUsageEvent
            check(item == "USAGE:${sample.clientEventId}")
            if (DistributionUploadPolicy.holds(sample)) return null
            return UsageItem(QueueEntry(key[0].toLong(), key[1].toLong(), payload), position, sample)
        }
        val type = when (table) {
            UploadQueueTable.BATTERY -> BatterySampleEntry::class.java
            UploadQueueTable.SENSOR -> SensorSampleEntry::class.java
            UploadQueueTable.INTERACTION -> InteractionSampleEntry::class.java
            UploadQueueTable.AUDIO_ACTIVITY -> AudioActivitySampleEntry::class.java
            UploadQueueTable.AUDIO_CONTENT -> AudioContentSampleEntry::class.java
            UploadQueueTable.NOTIFICATION_ACTIVITY -> NotificationActivitySampleEntry::class.java
            UploadQueueTable.SLEEP -> SleepSampleEntry::class.java
            UploadQueueTable.ACTIVITY_RECOGNITION -> ActivityRecognitionSampleEntry::class.java
            UploadQueueTable.HEALTH_CONNECT -> HealthMetricSampleEntry::class.java
            UploadQueueTable.CONNECTIVITY_STATE -> ConnectivityStateSampleEntry::class.java
            UploadQueueTable.APP_NETWORK_USAGE -> AppNetworkUsageSampleEntry::class.java
            UploadQueueTable.DEVICE_SETTINGS -> DeviceSettingsSampleEntry::class.java
            else -> return null
        }
        val row = checkNotNull(deserializeMalformedRow(payload, type))
        if (row is SensorSampleEntry && row.sensorType in DistributionUploadPolicy.heldSensorTypes) return null
        return row
    }
}

private fun Cursor.longOrNull(column: Int) = if (isNull(column)) null else getLong(column)

/** Only an earlier acceptance for this destination can be replayed. A missing v9 key is never reconstructed. */
internal fun ChronicleDb.replayPage(server: UploadServerEntity, table: UploadQueueTable,
                                    windows: QueueCaptureWindows, limit: Int,
                                    delayed: List<String> = emptyList(),
                                    eligible: (BackupReplay) -> Boolean = { true }): List<BackupReplay> {
    val current = uploadServerDao().getById(server.id) ?: return emptyList()
    if (!current.enabled || !current.enrollmentSetupComplete || current.backupDestination != server.backupDestination ||
        current.enrollmentIdentity() != server.enrollmentIdentity() || current.url != server.url ||
        current.enrollmentIssuedAtEpochMillis != server.enrollmentIssuedAtEpochMillis) return emptyList()
    val prefix = "${table.name}:"
    // Probe the indexed retired lineages. Normal uploads should not scan a day's worth of current holds.
    val retired = "$RETIRED_BACKUP_PREFIX${server.backupDestination}:"
    // A new timeline can make earlier copies replayable again. Keep the saved JSON request
    // together before LIMIT. Protobuf pages already return exactly one complete burst.
    val preferred = delayed.takeIf { it.size in 1..limit }?.map { prefix + it }.orEmpty()
    val identity = if (table == UploadQueueTable.USAGE) "c.queueKey || substr(c.item,${prefix.length})" else "c.item"
    val priority = if (preferred.isEmpty()) "" else
        "CASE WHEN o.burstSeq IS NULL AND ($identity) IN (${preferred.joinToString(",") { "?" }}) THEN 0 ELSE 1 END,"
    val query = """SELECT p.item,p.position,p.payload,p.captured,c.queueKey,c.settingsVersion,
        c.decisionSeq,c.queuedByServerMillis,c.serverCaptureStartMillis,c.serverCaptureEndMillis,c.captureClockEpoch,
        o.burstSeq,o.burstSize FROM backup_copy c JOIN backup_payload p USING(item)
        JOIN backup_status s USING(destination) LEFT JOIN capture_order o ON o.queueKey=c.queueKey
        WHERE c.destination=? AND c.accepted IS NOT NULL AND c.lineage<>s.lineage AND c.queueKey GLOB ?
        AND NOT EXISTS(SELECT 1 FROM lifecycle_state l WHERE l.key='$SENSOR_CUTOFF_HOLD' || c.destination || ':' || o.burstSeq
            AND l.value NOT GLOB 'ready:*')
        AND c.settingsVersion>0 AND c.decisionSeq>0 AND NOT $BACKUP_DECISION_HELD
        AND EXISTS(SELECT 1 FROM lifecycle_state l WHERE l.key='$DELIVERED_DECISION_PREFIX'
            || c.destination || ':' || COALESCE((SELECT value FROM lifecycle_state WHERE key='$APPLIED_DECISION_PREFIX'
                || c.destination || ':' || c.settingsVersion || ':' || c.decisionSeq), c.settingsVersion) || ':' || c.decisionSeq)
        AND c.lineage IN (SELECT substr(key,?) FROM lifecycle_state WHERE key GLOB ?)
        AND (o.burstSeq IS NULL OR (s.protobuf=1 AND o.burstSize BETWEEN 1 AND $MAX_SENSOR_BURST_READINGS))
        ORDER BY $priority o.burstSeq,p.seq,p.position,p.item LIMIT ? OFFSET ?"""
    require(limit > 0)
    var offset = 0L
    val page = mutableListOf<BackupReplay>()
    // SQL pages bound reads, not burst membership. Carry one candidate burst across pages.
    // A missing, held or mismatched member disqualifies only that burst.
    var jsonBytes = 0L
    while (true) {
        val args = arrayOf<Any?>(server.backupDestination, "$prefix*", retired.length + 1, "$retired*",
            *preferred.toTypedArray(), limit, offset)
        openHelper.readableDatabase.query(query, args).use { rows ->
            while (rows.moveToNext()) {
                val evidence = UploadQueueEvidence(table.name, rows.getString(4).removePrefix(prefix),
                    rows.longOrNull(5)?.toInt(), rows.longOrNull(6), rows.longOrNull(7), rows.longOrNull(8),
                    rows.longOrNull(9), rows.getString(10))
                val time = capturedMillis(rows.getString(3)) ?: continue
                if (!windows.empty && windows.decide(time, evidence.queuedByServerMillis,
                        evidence.captureClockEvidence) != WindowDecision.KEEP) continue
                val burst = rows.longOrNull(11)
                if (page.isNotEmpty() && burst != page.first().burst) {
                    if (page.first().burst == null) return page
                    page.clear()
                }
                val first = page.firstOrNull()
                if (first != null && (first.evidence.settingsVersion != evidence.settingsVersion ||
                        first.evidence.decisionSeq != evidence.decisionSeq || first.burstSize != rows.getInt(12))) continue
                val copy = BackupReplay(rows.getString(0), rows.getInt(1), rows.getBlob(2), evidence,
                    burst, rows.getInt(12), table)
                if (!eligible(copy)) continue
                // A protobuf burst's local JSON can be much larger than its wire form. Keep at
                // most one bounded group and let CollectedUploadBody.protobuf check its actual bytes.
                if (burst == null) {
                    jsonBytes += copy.payload.size
                    if (page.isNotEmpty() && jsonBytes > CollectedUploadBody.ROW_BATCH_BUDGET_BYTES) return page
                }
                page.add(copy)
                if (burst != null && page.size == copy.burstSize) return page
            }
            if (page.isNotEmpty() && page.first().burst == null) return page
            if (rows.count < limit) return emptyList()
            offset += rows.count
        }
    }
}
