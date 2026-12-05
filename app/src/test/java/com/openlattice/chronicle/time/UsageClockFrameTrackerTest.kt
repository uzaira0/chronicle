package com.openlattice.chronicle.time

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The tracker applies UsageStatsService.checkAndGetTimeLocked's rule: steps over two seconds within a boot. */
@RunWith(RobolectricTestRunner::class)
class UsageClockFrameTrackerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = context.getSharedPreferences("usage-clock-frame-tracker-test", Context.MODE_PRIVATE)
    private val hour = 3_600_000L
    private var wall = 1_796_000_000_000L
    private var elapsed = 600_000L
    private var boot = 4
    private fun tracker() = UsageClockFrameTracker(prefs, { wall }, { elapsed }) { boot }

    @After fun tearDown() { context.deleteSharedPreferences("usage-clock-frame-tracker-test") }

    private fun pass(millis: Long) { wall += millis; elapsed += millis }

    @Test fun stepsInOneBootAddUpInBothDirections() {
        val first = tracker().observe()
        assertEquals(0L, first.shift)
        pass(60_000); wall -= 2 * hour
        assertEquals(-2 * hour, tracker().observe().shift)
        pass(20_000); wall += 4 * hour
        val after = tracker().observe()
        assertEquals(2 * hour, after.shift)
        assertEquals(first.epoch, after.epoch)
    }

    @Test fun twoSecondsOrLessIsNotAStep() {
        tracker().observe()
        pass(60_000); wall += 2_000
        assertEquals(0L, tracker().observe().shift)
        pass(60_000); wall += 1_500
        // UsageStats compares with its last reference: 3.5 s of drift since then is one step.
        assertEquals(3_500L, tracker().observe().shift)
    }

    @Test fun aRebootTakesANewReferenceAndMovesNothing() {
        tracker().observe()
        pass(60_000); wall += hour
        assertEquals(hour, tracker().observe().shift)
        // Off for a day, and the clock set back an hour before the next boot: UsageStats moves nothing.
        wall += 24 * hour - hour; elapsed = 15_000; boot += 1
        assertEquals(hour, tracker().observe().shift)
        pass(60_000); wall -= 30 * 60_000
        assertEquals(hour - 30 * 60_000, tracker().observe().shift)
    }

    @Test fun elapsedTimeGoingBackIsANewBootWithoutABootCount() {
        boot = -1
        tracker().observe()
        pass(5 * 60_000)
        tracker().observe()
        wall += hour; elapsed = 1_000
        assertEquals(0L, tracker().observe().shift)
    }

    @Test fun aClearedRecordStartsANewEpochThatOldReadingsCannotBeComparedWith() {
        val old = tracker().observe()
        prefs.edit().clear().commit()
        assertNotEquals(old.epoch, tracker().observe().epoch)
    }
}
