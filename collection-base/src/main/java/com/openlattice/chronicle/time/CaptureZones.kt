package com.openlattice.chronicle.time

import android.os.SystemClock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.TreeMap
import kotlin.math.abs

/** A consistent view for a whole UsageStats poll, even if another broadcast arrives mid-poll. */
class ZoneRead internal constructor(
    private val atRead: ZoneId,
    private val through: Long,
    private val changes: TreeMap<Long, ZoneId>,
) {
    fun at(epochMillis: Long): RecordedZone {
        val observed = if (epochMillis <= through) changes.floorEntry(epochMillis)?.value else null
        val zone = observed ?: atRead
        return RecordedZone(zone.id, if (observed != null) "observed_change_log" else "reported_at_read",
            OffsetDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), zone))
    }
}

data class RecordedZone(val name: String, val provenance: String, val timestamp: OffsetDateTime)

/**
 * Process-local by design. After a force stop, process death or reboot the new baseline cannot
 * claim coverage for earlier events. No zone history or participant identifiers are written to disk.
 */
class ZoneHistory {
    private val changes = TreeMap<Long, ZoneId>()
    private var reference = 0L
    private var lastElapsed = 0L
    private var lastWall = 0L

    @Synchronized
    fun reset(wall: Long, elapsed: Long, zone: ZoneId) {
        changes.clear()
        changes[wall] = zone
        reference = wall - elapsed
        lastElapsed = elapsed
        lastWall = wall
    }

    // Use the same two-second wall step threshold as UsageStats and UsageClockFrameTracker.
    private fun continuous(wall: Long, elapsed: Long): Boolean {
        val covered = changes.isNotEmpty() && elapsed >= lastElapsed && wall >= lastWall &&
            abs(wall - elapsed - reference) <= 2_000L
        lastElapsed = elapsed
        lastWall = wall
        return covered
    }

    @Synchronized
    fun changed(wall: Long, elapsed: Long, zone: ZoneId) {
        if (!continuous(wall, elapsed) || changes.containsKey(wall)) {
            reset(wall, elapsed, zone)
        } else if (changes.getValue(changes.lastKey()) != zone) {
            changes[wall] = zone
            if (changes.size > 64) changes.pollFirstEntry()
        }
    }

    @Synchronized
    fun read(wall: Long, elapsed: Long, zone: ZoneId): ZoneRead {
        val covered = validate(wall, elapsed, zone)
        return ZoneRead(zone, wall, if (covered) TreeMap(changes) else TreeMap())
    }

    /** Hardware FIFO callbacks can arrive after a change. Avoid copying the log for every sample. */
    @Synchronized
    fun sensorZone(atMillis: Long, wall: Long, elapsed: Long, zone: ZoneId): ZoneId {
        validate(wall, elapsed, zone)
        return changes.floorEntry(atMillis)?.value ?: zone
    }

    private fun validate(wall: Long, elapsed: Long, zone: ZoneId): Boolean {
        if (!continuous(wall, elapsed) || changes.getValue(changes.lastKey()) != zone) {
            // Missed or delayed broadcast, clock correction, or no baseline yet.
            reset(wall, elapsed, zone)
            return false
        }
        return true
    }
}

object CaptureZones {
    private val history = ZoneHistory()

    @Synchronized
    fun start() = history.reset(System.currentTimeMillis(), SystemClock.elapsedRealtime(), ZoneId.systemDefault())

    @Synchronized
    fun changed(reported: String?) {
        val zone = ZoneId.systemDefault()
        if (reported == null || reported != zone.id) start()
        else history.changed(System.currentTimeMillis(), SystemClock.elapsedRealtime(), zone)
    }

    @Synchronized
    fun read(): ZoneRead = history.read(System.currentTimeMillis(), SystemClock.elapsedRealtime(), ZoneId.systemDefault())

    @Synchronized
    fun sensorZone(atMillis: Long): ZoneId =
        history.sensorZone(atMillis, System.currentTimeMillis(), SystemClock.elapsedRealtime(), ZoneId.systemDefault())
}
