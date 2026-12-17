package com.openlattice.chronicle.time

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class ZoneHistoryTest {
    private val berlin = ZoneId.of("Europe/Berlin")
    private val tokyo = ZoneId.of("Asia/Tokyo")
    private val ten = Instant.parse("2026-01-15T10:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private val history = ZoneHistory()

    @Test fun loggedTransitionIncludesItsBoundaryAndDoesNotRewriteEarlierEvents() {
        history.reset(ten, 0, berlin)
        history.changed(ten + 10 * minute, 10 * minute, tokyo)
        val poll = history.read(ten + 20 * minute, 20 * minute, tokyo)
        history.changed(ten + 21 * minute, 21 * minute, berlin)
        for (i in listOf(0, 9, 10, 20)) {
            val stamp = ten + i * minute
            val row = poll.at(stamp)
            assertEquals(if (i < 10) berlin.id else tokyo.id, row.name)
            assertEquals("observed_change_log", row.provenance)
            assertEquals(if (i < 10) 3600 else 32400, row.timestamp.offset.totalSeconds)
            assertEquals(stamp, row.timestamp.toInstant().toEpochMilli())
        }
        assertEquals("reported_at_read", poll.at(ten - 1).provenance)
        assertEquals("reported_at_read", poll.at(ten + 21 * minute).provenance)
    }

    @Test fun delayedSensorReadingUsesItsCaptureTimeInsteadOfTheFifoDeliveryTime() {
        history.reset(ten, 0, tokyo)
        history.changed(ten + 10, 10, berlin)
        assertEquals(tokyo, history.sensorZone(ten + 9, ten + 20, 20, berlin))
        assertEquals(berlin, history.sensorZone(ten + 10, ten + 20, 20, berlin))
    }

    @Test fun restartMissedBroadcastAndClockDiscontinuityCannotClaimEarlierCoverage() {
        history.reset(ten, 0, berlin)
        val missed = history.read(ten + 1, 1, tokyo)
        val stepped = history.read(ten + 4000, 2, tokyo)
        val backwards = history.read(ten + 3, 3, tokyo)
        val rebooted = history.read(ten + 4, 1, tokyo)
        val restarted = ZoneHistory().read(ten + 10, 10, tokyo)
        for (poll in listOf(missed, stepped, backwards, rebooted, restarted)) {
            assertEquals("reported_at_read", poll.at(ten).provenance)
            assertEquals(tokyo.id, poll.at(ten).name)
        }
    }

    @Test fun evictionForgetsOnlyTheIntervalsWhoseBaselineWasEvicted() {
        history.reset(ten, 0, berlin)
        for (step in 1L..64L) history.changed(ten + step, step, if (step % 2 == 1L) tokyo else berlin)
        val poll = history.read(ten + 70, 70, berlin)
        assertEquals("reported_at_read", poll.at(ten).provenance)
        assertEquals("observed_change_log", poll.at(ten + 1).provenance)
        assertEquals(tokyo.id, poll.at(ten + 1).name)
    }

    @Test fun sameZoneOffsetChangesAreResolvedForTheEventInstant() {
        val before = Instant.parse("2026-10-25T00:59:59Z").toEpochMilli()
        history.reset(before, 0, berlin)
        val poll = history.read(before + 1000, 1000, berlin)
        assertEquals(7200, poll.at(before).timestamp.offset.totalSeconds)
        assertEquals(3600, poll.at(before + 1000).timestamp.offset.totalSeconds)
    }
}
