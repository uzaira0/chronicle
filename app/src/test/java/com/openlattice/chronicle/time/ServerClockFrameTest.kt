package com.openlattice.chronicle.time

import com.openlattice.chronicle.collection.directboot.InMemorySharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ServerClockFrameTest {
    private val initial = Instant.parse("2026-11-28T12:00:00Z").toEpochMilli()
    private var elapsed = 10_000L
    private var wall = initial
    private var boot = 1
    private val clock = ServerClock(InMemorySharedPreferences(), { wall }, { elapsed }, { boot })

    @Test fun aServerStepInTheSameBootRetainsTheOldFrameThroughEitherDirection() {
        measure()
        advance(10_000)
        val oldServer = wall
        measure(serverMillis = oldServer - 3_600_000)
        val old = clock.previousFrames().single()
        assertEquals(0L, old.offset)
        assertTrue(oldServer in old.possibleServerTimes)

        advance(10_000)
        measure(serverMillis = wall + 3_600_000)
        val corrected = clock.previousFrames().single { it.offset == -3_600_000L }
        assertTrue(wall - 3_600_000 in corrected.possibleServerTimes)
    }

    @Test fun aDifferenceExplainedByRequestLatencyIsNotAServerStep() {
        advance(3_000)
        measure(serverMillis = wall - 3_000, requestDuration = 3_000)
        advance(3_000)
        measure(requestDuration = 3_000)
        assertTrue(clock.previousFrames().isEmpty())
    }

    @Test fun sensorEvidenceEpochEndsAtAServerClockStepOrRebootButSurvivesAPhoneWallStep() {
        measure()
        val original = checkNotNull(clock.captureTimeEvidenceAt(elapsed))
        advance(10_000)
        val expectedServer = wall
        wall -= 3_600_000
        measure(serverMillis = expectedServer)
        assertEquals(original.clockEpoch, clock.captureClockEpochNow())

        advance(10_000)
        measure()
        val corrected = checkNotNull(clock.captureClockEpochNow())
        assertNotEquals(original.clockEpoch, corrected)

        boot++
        elapsed = 100
        assertEquals(null, clock.captureClockEpochNow())
        measure()
        assertNotEquals(corrected, clock.captureClockEpochNow())
    }

    private fun advance(millis: Long) {
        wall += millis
        elapsed += millis
    }

    private fun measure(serverMillis: Long = wall, requestDuration: Long = 0L) =
        clock.measure(Instant.ofEpochMilli(serverMillis), elapsed - requestDuration, elapsed)
}
