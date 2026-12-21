package com.openlattice.chronicle.collection.sink

import com.openlattice.chronicle.storage.LocalDataQuarantineEntity
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.QueueRowOwner
import com.openlattice.chronicle.storage.SensorSampleDao
import com.openlattice.chronicle.storage.SensorSampleDeadLetterEntity
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.SensorSampleTypeCount
import com.openlattice.chronicle.storage.StorageQueue
import com.openlattice.chronicle.storage.UploadStatsDao
import com.openlattice.chronicle.storage.UploadStatsEntity

/**
 * In-memory fakes of the Room DAOs for JVM unit tests of the Phase 3 sinks.
 *
 * The DAOs are interfaces, so these fakes implement them directly — no mocking
 * framework is needed (and none is on the test classpath). Each fake reproduces the
 * behaviour the sink depends on, including the conflict semantics that differ between
 * tables (`dataQueue` composite PK throws on duplicates; `sensor_samples` ignores them).
 */

/** The write failure a fake raises when told to fail its next write; unchecked, like a database write failure. */
class SimulatedWriteFailure(message: String) : RuntimeException(message)

/**
 * Fake [StorageQueue]. Mirrors `dataQueue`'s composite primary key `(writeTimestamp, id)`
 * — `insertEntries`/`insertEntry` throw on a duplicate key, matching the real DAO which
 * declares no `OnConflictStrategy`. [failNextInsert] forces the next insert to throw, to
 * exercise the sink's failure path.
 */
class FakeStorageQueue : StorageQueue {
    override fun queueRowOwner(): QueueRowOwner? = null
    override fun insertOversizedQuarantine(row: LocalDataQuarantineEntity): Long = error("unexpected oversized test row")
    override fun insertBoundedEntries(entries: List<QueueEntry>) = insertEntries(entries)

    val rows = LinkedHashMap<Pair<Long, Long>, QueueEntry>()
    var failNextInsert = false

    override fun insertEntries(entries: List<QueueEntry>) {
        if (failNextInsert) {
            failNextInsert = false
            throw SimulatedWriteFailure("simulated dataQueue write failure")
        }
        for (entry in entries) {
            val key = entry.writeTimestamp to entry.id
            if (rows.containsKey(key)) {
                error("duplicate primary key (writeTimestamp, id)=$key")
            }
            rows[key] = entry
        }
    }

    override fun insertEntry(entry: QueueEntry) = insertEntries(listOf(entry))

    override fun getByKeys(keys: List<String>): List<QueueEntry> = rows.values.filter { "${it.writeTimestamp}:${it.id}" in keys }

    override fun getNextEntries(size: Int): List<QueueEntry> =
        rows.values.sortedBy { it.writeTimestamp }.take(size)

    override fun keysFrom(writeTimestamp: Long): List<String> =
        rows.values.filter { it.writeTimestamp >= writeTimestamp }.map { "${it.writeTimestamp}:${it.id}" }

    override fun getSize(): Int = rows.size

    override fun maxWriteTimestamp(): Long? = rows.values.maxOfOrNull { it.writeTimestamp }
    override fun insertAllocatedEntries(entries: List<QueueEntry>) = insertEntries(entries)

    override fun updateBoundedData(writeTimestamp: Long, id: Long, data: ByteArray) {
        rows[writeTimestamp to id]?.let { rows[writeTimestamp to id] = QueueEntry(writeTimestamp, id, data) }
    }

    override fun deleteEntry(entry: QueueEntry) {
        rows.remove(entry.writeTimestamp to entry.id)
    }

    override fun deleteEntries(entries: List<QueueEntry>) {
        entries.forEach { deleteEntry(it) }
    }

    override fun getUploadEntriesAfter(cursorTimestamp: Long, cursorId: Long, limit: Int) =
        getEntriesAfter(cursorTimestamp, cursorId, limit)

    override fun getEntriesAfter(cursorTimestamp: Long, cursorId: Long, limit: Int): List<QueueEntry> =
        rows.values
            .filter { it.writeTimestamp > cursorTimestamp || (it.writeTimestamp == cursorTimestamp && it.id > cursorId) }
            .sortedWith(compareBy({ it.writeTimestamp }, { it.id }))
            .take(limit)

    override fun deleteAll() {
        rows.clear()
    }
}

/**
 * Fake [SensorSampleDao]. Mirrors `sensor_samples` with `OnConflictStrategy.IGNORE` —
 * `insertAll` silently de-duplicates by `id` and never throws on a duplicate.
 * [failNextInsert] forces the next insert to throw, to exercise the sink's failure path.
 */
class FakeSensorSampleDao : SensorSampleDao {
    override fun queueRowOwner(): QueueRowOwner? = null
    override fun insertOversizedQuarantine(row: LocalDataQuarantineEntity): Long = error("unexpected oversized test row")
    override fun insertAllUnchecked(samples: List<SensorSampleEntry>) = insertAll(samples)

    val rows = LinkedHashMap<String, SensorSampleEntry>()
    val deadLetters = LinkedHashMap<String, SensorSampleDeadLetterEntity>()
    var failNextInsert = false

    override fun insertAll(samples: List<SensorSampleEntry>) {
        if (failNextInsert) {
            failNextInsert = false
            throw SimulatedWriteFailure("simulated sensor_samples write failure")
        }
        // OnConflictStrategy.IGNORE — keep the first row for a given id.
        for (sample in samples) {
            rows.putIfAbsent(sample.id, sample)
        }
    }

    override fun nextRowsWithSettings(limit: Int, excludedTypes: List<String>, sequenced: Boolean) =
        if (sequenced) rows.values.filter { it.sensorType !in excludedTypes }.take(limit) else emptyList()

    override fun getOldestExcludingTypes(limit: Int, excludedTypes: List<String>): List<SensorSampleEntry> =
        rows.values.filter { it.sensorType !in excludedTypes }.sortedWith(compareBy({ it.timestamp }, { it.id })).take(limit)

    override fun getByIds(ids: List<String>): List<SensorSampleEntry> = ids.mapNotNull(rows::get)

    override fun getOldest(limit: Int): List<SensorSampleEntry> =
        rows.values.sortedWith(compareBy({ it.timestamp }, { it.id })).take(limit)

    override fun deleteByIds(ids: List<String>) {
        ids.forEach { rows.remove(it) }
    }

    override fun count(): Int = rows.size

    override fun deleteAll(): Int = rows.size.also { deleteByIds(rows.keys.toList()) }

    override fun countBySensorType(): List<SensorSampleTypeCount> =
        rows.values
            .groupingBy { it.sensorType }
            .eachCount()
            .map { (sensorType, count) -> SensorSampleTypeCount(sensorType, count) }
            .sortedWith(compareByDescending<SensorSampleTypeCount> { it.count }.thenBy { it.sensorType })

    override fun insertDeadLetters(deadLetters: List<SensorSampleDeadLetterEntity>) {
        deadLetters.forEach { this.deadLetters[it.sampleId] = it }
    }

    override fun deleteSamplesBySensorType(sensorType: String): Int {
        val ids = rows.values.filter { it.sensorType == sensorType }.map { it.id }
        deleteByIds(ids)
        return ids.size
    }

    override fun deleteDeadLettersBySensorType(sensorType: String): Int {
        val ids = deadLetters.values.filter { it.sensorType == sensorType }.map { it.sampleId }
        ids.forEach(deadLetters::remove)
        return ids.size
    }
}

/**
 * Fake [UploadStatsDao]. Mirrors `upload_stats` with `OnConflictStrategy.IGNORE` on
 * `insertDay` (a no-op when the `(serverId, date)` row exists) and additive UPDATE
 * counters. [failNextWrite] forces the next write to throw.
 */
class FakeUploadStatsDao : UploadStatsDao {
    val rows = LinkedHashMap<Pair<Long, String>, UploadStatsEntity>()
    var failNextWrite = false

    private fun checkFailure() {
        if (failNextWrite) {
            failNextWrite = false
            throw SimulatedWriteFailure("simulated upload_stats write failure")
        }
    }

    override fun insertDay(stats: UploadStatsEntity) {
        checkFailure()
        rows.putIfAbsent(stats.serverId to stats.date, stats)
    }

    override fun incrementUsageCount(serverId: Long, date: String, count: Int) {
        checkFailure()
        val key = serverId to date
        rows[key]?.let { rows[key] = it.copy(usageEventsUploaded = it.usageEventsUploaded + count) }
    }

    override fun incrementSensorCount(serverId: Long, date: String, count: Int) {
        checkFailure()
        val key = serverId to date
        rows[key]?.let { rows[key] = it.copy(sensorSamplesUploaded = it.sensorSamplesUploaded + count) }
    }

    override fun incrementBatteryCount(serverId: Long, date: String, count: Int) {
        checkFailure()
        val key = serverId to date
        rows[key]?.let { rows[key] = it.copy(batterySamplesUploaded = it.batterySamplesUploaded + count) }
    }

    override fun incrementUsageFailureCount(serverId: Long, date: String, count: Int) {
        checkFailure()
        val key = serverId to date
        rows[key]?.let { rows[key] = it.copy(usageUploadFailures = it.usageUploadFailures + count) }
    }

    override fun incrementSensorFailureCount(serverId: Long, date: String, count: Int) {
        checkFailure()
        val key = serverId to date
        rows[key]?.let { rows[key] = it.copy(sensorUploadFailures = it.sensorUploadFailures + count) }
    }

    override fun incrementBatteryFailureCount(serverId: Long, date: String, count: Int) {
        checkFailure()
        val key = serverId to date
        rows[key]?.let { rows[key] = it.copy(batteryUploadFailures = it.batteryUploadFailures + count) }
    }

    override fun getRecentStats(serverId: Long, days: Int): List<UploadStatsEntity> =
        rows.values.filter { it.serverId == serverId }.sortedByDescending { it.date }.take(days)

    override fun getRecentStats(serverId: Long, epoch: String, days: Int): List<UploadStatsEntity> =
        rows.values.filter { it.serverId == serverId && it.enrollmentEpoch == epoch }
            .sortedByDescending { it.date }.take(days)

    override fun rowCount(): Int = rows.size

    override fun usageUploadedOn(date: String, serverId: Long, epoch: String): Int =
        scoped(date, serverId, epoch).sumOf { it.usageEventsUploaded }

    override fun sensorUploadedOn(date: String, serverId: Long, epoch: String): Int =
        scoped(date, serverId, epoch).sumOf { it.sensorSamplesUploaded }

    override fun batteryUploadedOn(date: String, serverId: Long, epoch: String): Int =
        scoped(date, serverId, epoch).sumOf { it.batterySamplesUploaded }

    override fun usageFailuresOn(date: String, serverId: Long, epoch: String): Int =
        scoped(date, serverId, epoch).sumOf { it.usageUploadFailures }

    override fun sensorFailuresOn(date: String, serverId: Long, epoch: String): Int =
        scoped(date, serverId, epoch).sumOf { it.sensorUploadFailures }

    override fun batteryFailuresOn(date: String, serverId: Long, epoch: String): Int =
        scoped(date, serverId, epoch).sumOf { it.batteryUploadFailures }

    private fun scoped(date: String, serverId: Long, epoch: String) =
        rows.values.filter { it.date == date && it.serverId == serverId && it.enrollmentEpoch == epoch }
}
