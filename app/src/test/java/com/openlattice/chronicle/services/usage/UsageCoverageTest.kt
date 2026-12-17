package com.openlattice.chronicle.services.usage

import com.openlattice.chronicle.collection.core.ObservationScope
import com.openlattice.chronicle.sensors.USAGE_EVENTS_POLL_INTERVAL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageCoverageTest {
    private val day = 86_400_000L
    private val now = 20 * day
    private val scope = ObservationScope("fixture", 1L)

    @Test fun oldestDailyBucketOrEarlierEventBoundsTheUncoveredPrefix() {
        assertEquals(listOf(9 * day to 10 * day), scope.uncoveredUsage(9 * day, now, 10 * day, 11 * day))
        assertEquals(listOf(9 * day to 10 * day), scope.uncoveredUsage(9 * day, now, 11 * day, 10 * day))
        assertTrue(scope.uncoveredUsage(10 * day + day / 2, now, 10 * day, null).isEmpty())
        assertTrue(scope.uncoveredUsage(9 * day, now, null, 9 * day).isEmpty())
    }

    @Test fun quietDayOrEmptyDelayedPollIsUncertainAndOnTimeSilenceIsNormal() {
        assertEquals(listOf(9 * day to 10 * day), scope.uncoveredUsage(9 * day, now, 10 * day, null))
        assertEquals(listOf(9 * day to now), scope.uncoveredUsage(9 * day, now, null, null))
        assertTrue(scope.uncoveredUsage(now - USAGE_EVENTS_POLL_INTERVAL, now, null, null).isEmpty())
        assertTrue(scope.uncoveredUsage(now + day, now, null, null).isEmpty())
    }

    @Test fun noCoverageClaimBeforeConsentOrAcrossAPause() {
        val limited = ObservationScope("fixture", 9 * day, listOf(10 * day until 11 * day))
        assertEquals(listOf(9 * day to 10 * day, 11 * day to 12 * day),
            limited.uncoveredUsage(8 * day, now, 12 * day, null))
    }
}
