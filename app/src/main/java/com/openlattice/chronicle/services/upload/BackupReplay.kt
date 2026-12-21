package com.openlattice.chronicle.services.upload

import android.database.Cursor
import com.openlattice.chronicle.collection.state.QueueCaptureWindows
import com.openlattice.chronicle.collection.state.WindowDecision
import com.openlattice.chronicle.collection.state.enrollmentIdentity
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.storage.APPLIED_DECISION_PREFIX
import com.openlattice.chronicle.storage.ActivityRecognitionSampleEntry
import com.openlattice.chronicle.storage.AppNetworkUsageSampleEntry
import com.openlattice.chronicle.storage.AudioActivitySampleEntry
import com.openlattice.chronicle.storage.AudioContentSampleEntry
import com.openlattice.chronicle.storage.BatterySampleEntry
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.ConnectivityStateSampleEntry
import com.openlattice.chronicle.storage.DELIVERED_DECISION_PREFIX
import com.openlattice.chronicle.storage.DeviceSettingsSampleEntry
import com.openlattice.chronicle.storage.HealthMetricSampleEntry
import com.openlattice.chronicle.storage.InAppSectionSampleEntry
import com.openlattice.chronicle.storage.InteractionSampleEntry
import com.openlattice.chronicle.storage.NotificationActivitySampleEntry
import com.openlattice.chronicle.storage.NotificationSampleEntry
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.RETIRED_BACKUP_PREFIX
import com.openlattice.chronicle.storage.SENSOR_CUTOFF_HOLD
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.SharedDeviceUseSampleEntry
import com.openlattice.chronicle.storage.SleepSampleEntry
import com.openlattice.chronicle.storage.SystemEventSampleEntry
import com.openlattice.chronicle.storage.UploadQueueEvidence
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.storage.captureClockEvidence
import com.openlattice.chronicle.storage.capturedMillis
import com.openlattice.chronicle.storage.deserializeMalformedRow

// SensorCapture and android_sensor_bursts accept at most this many readings per burst.
// A burst is one protobuf item, irrespective of the number of SQL pages storing its readings.
private const val MAX_SENSOR_BURST_READINGS = 32_000

/** Row classes of the queue tables a replay can decode. Tables missing here are not replayed. */
private val REPLAY_ROW_TYPES: Map<UploadQueueTable, Class<*>> = mapOf(
    UploadQueueTable.BATTERY to BatterySampleEntry::class.java,
    UploadQueueTable.SENSOR to SensorSampleEntry::class.java,
    UploadQueueTable.INTERACTION to InteractionSampleEntry::class.java,
    UploadQueueTable.AUDIO_ACTIVITY to AudioActivitySampleEntry::class.java,
    UploadQueueTable.AUDIO_CONTENT to AudioContentSampleEntry::class.java,
    UploadQueueTable.NOTIFICATION_ACTIVITY to NotificationActivitySampleEntry::class.java,
    UploadQueueTable.SLEEP to SleepSampleEntry::class.java,
    UploadQueueTable.ACTIVITY_RECOGNITION to ActivityRecognitionSampleEntry::class.java,
    UploadQueueTable.HEALTH_CONNECT to HealthMetricSampleEntry::class.java,
    UploadQueueTable.CONNECTIVITY_STATE to ConnectivityStateSampleEntry::class.java,
    UploadQueueTable.APP_NETWORK_USAGE to AppNetworkUsageSampleEntry::class.java,
    UploadQueueTable.DEVICE_SETTINGS to DeviceSettingsSampleEntry::class.java,
    UploadQueueTable.SYSTEM_EVENTS to SystemEventSampleEntry::class.java,
    UploadQueueTable.IN_APP_SECTIONS to InAppSectionSampleEntry::class.java,
    UploadQueueTable.NOTIFICATIONS to NotificationSampleEntry::class.java,
    UploadQueueTable.SHARED_DEVICE_USE to SharedDeviceUseSampleEntry::class.java,
)

/** A replay is read directly from the hold. It must never replace a live queue row with a reused key. */
internal class BackupReplay(
    val item: String, val position: Int, val payload: ByteArray, val evidence: UploadQueueEvidence,
    val burst: Long?, val burstSize: Int, table: UploadQueueTable,
) {
    val row by lazy(LazyThreadSafetyMode.NONE) { if (table == UploadQueueTable.USAGE) decodeUsage() else decodeRow(table) }

    private fun decodeUsage(): UsageItem? {
        val key = evidence.rowId.split(':')
        val sample = JsonSerializer.deserializeQueueEntry(payload).single() as ExtractedUsageEvent
        check(item == "USAGE:${sample.clientEventId}")
        if (DistributionUploadPolicy.holds(sample)) return null
        return UsageItem(QueueEntry(key[0].toLong(), key[1].toLong(), payload), position, sample)
    }

    private fun decodeRow(table: UploadQueueTable): Any? {
        val type = REPLAY_ROW_TYPES[table] ?: return null
        val row = checkNotNull(deserializeMalformedRow(payload, type))
        return row.takeUnless { it is SensorSampleEntry && it.sensorType in DistributionUploadPolicy.heldSensorTypes }
    }
}

private fun Cursor.longOrNull(column: Int) = if (isNull(column)) null else getLong(column)

/** The hold may replay only for the same enabled, fully enrolled destination. */
private fun UploadServerEntity.replayableFor(server: UploadServerEntity): Boolean {
    if (!enabled || !enrollmentSetupComplete) return false
    val sameEnrollment = enrollmentIdentity() == server.enrollmentIdentity() &&
        enrollmentIssuedAtEpochMillis == server.enrollmentIssuedAtEpochMillis
    return sameEnrollment && backupDestination == server.backupDestination && url == server.url
}

private fun replayQuery(table: UploadQueueTable, prefix: String, preferred: List<String>): String {
    val identity = if (table == UploadQueueTable.USAGE) "c.queueKey || substr(c.item,${prefix.length})" else "c.item"
    val priority = if (preferred.isEmpty()) "" else
        "CASE WHEN o.burstSeq IS NULL AND ($identity) IN (${preferred.joinToString(",") { "?" }}) THEN 0 ELSE 1 END,"
    return """SELECT p.item,p.position,p.payload,p.captured,c.queueKey,c.settingsVersion,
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
}

/**
 * Collects one replay page across SQL pages. SQL pages bound reads, not burst membership: one candidate burst is
 * carried across pages, and a missing, held or mismatched member disqualifies only that burst.
 */
private class ReplayPageCollector(
    private val table: UploadQueueTable,
    private val prefix: String,
    private val windows: QueueCaptureWindows,
    private val eligible: (BackupReplay) -> Boolean,
) {
    private val page = mutableListOf<BackupReplay>()
    private var jsonBytes = 0L

    /** Reads one SQL page. Returns the finished replay page, or null when the next SQL page is needed. */
    fun read(rows: Cursor, limit: Int): List<BackupReplay>? {
        while (rows.moveToNext()) {
            offer(rows)?.let { return it }
        }
        if (page.isNotEmpty() && page.first().burst == null) return page
        return if (rows.count < limit) emptyList() else null
    }

    private fun offer(rows: Cursor): List<BackupReplay>? {
        val evidence = UploadQueueEvidence(table.name, rows.getString(4).removePrefix(prefix),
            rows.longOrNull(5)?.toInt(), rows.longOrNull(6), rows.longOrNull(7), rows.longOrNull(8),
            rows.longOrNull(9), rows.getString(10))
        if (!inWindow(rows, evidence)) return null
        val burst = rows.longOrNull(11)
        if (jsonGroupEnds(burst)) return page
        val copy = BackupReplay(rows.getString(0), rows.getInt(1), rows.getBlob(2), evidence,
            burst, rows.getInt(12), table)
        return if (matchesGroup(copy) && eligible(copy)) add(copy) else null
    }

    private fun inWindow(rows: Cursor, evidence: UploadQueueEvidence): Boolean {
        val time = capturedMillis(rows.getString(3)) ?: return false
        return windows.empty ||
            windows.decide(time, evidence.queuedByServerMillis, evidence.captureClockEvidence) == WindowDecision.KEEP
    }

    /** A row of another burst ends a JSON group, or discards the incomplete burst collected so far. */
    private fun jsonGroupEnds(burst: Long?): Boolean {
        val first = page.firstOrNull() ?: return false
        if (burst == first.burst) return false
        if (first.burst == null) return true
        page.clear()
        return false
    }

    private fun matchesGroup(copy: BackupReplay): Boolean {
        val first = page.firstOrNull() ?: return true
        return first.evidence.settingsVersion == copy.evidence.settingsVersion &&
            first.evidence.decisionSeq == copy.evidence.decisionSeq && first.burstSize == copy.burstSize
    }

    private fun add(copy: BackupReplay): List<BackupReplay>? {
        // A protobuf burst's local JSON can be much larger than its wire form. Keep at
        // most one bounded group and let CollectedUploadBody.protobuf check its actual bytes.
        if (copy.burst == null) {
            jsonBytes += copy.payload.size
            if (page.isNotEmpty() && jsonBytes > CollectedUploadBody.ROW_BATCH_BUDGET_BYTES) return page
        }
        page.add(copy)
        return page.takeIf { copy.burst != null && page.size == copy.burstSize }
    }
}

/** Only an earlier acceptance for this destination can be replayed. A missing v9 key is never reconstructed. */
internal fun ChronicleDb.replayPage(server: UploadServerEntity, table: UploadQueueTable,
                                    windows: QueueCaptureWindows, limit: Int,
                                    delayed: List<String> = emptyList(),
                                    eligible: (BackupReplay) -> Boolean = { true }): List<BackupReplay> {
    val current = uploadServerDao().getById(server.id)
    if (current == null || !current.replayableFor(server)) return emptyList()
    val prefix = "${table.name}:"
    // Probe the indexed retired lineages. Normal uploads should not scan a day's worth of current holds.
    val retired = "$RETIRED_BACKUP_PREFIX${server.backupDestination}:"
    // A new timeline can make earlier copies replayable again. Keep the saved JSON request
    // together before LIMIT. Protobuf pages already return exactly one complete burst.
    val preferred = delayed.takeIf { it.size in 1..limit }?.map { prefix + it }.orEmpty()
    val query = replayQuery(table, prefix, preferred)
    require(limit > 0)
    val collector = ReplayPageCollector(table, prefix, windows, eligible)
    var offset = 0L
    while (true) {
        val args = buildList<Any?> {
            add(server.backupDestination)
            add("$prefix*")
            add(retired.length + 1)
            add("$retired*")
            addAll(preferred)
            add(limit)
            add(offset)
        }.toTypedArray()
        val (page, count) = openHelper.readableDatabase.query(query, args).use { rows ->
            collector.read(rows, limit) to rows.count
        }
        if (page != null) return page
        offset += count
    }
}
