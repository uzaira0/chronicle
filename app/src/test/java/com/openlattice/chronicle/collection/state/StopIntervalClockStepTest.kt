package com.openlattice.chronicle.collection.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.time.UsageClockFrameTracker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A module's stopped interval is compared with UsageStats times, which Android moves by every later wall-clock step.
 * The interval moves with them, so it keeps excluding what was captured while the participant had the module off.
 */
@RunWith(RobolectricTestRunner::class)
class StopIntervalClockStepTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val minute = 60_000L
    private val hour = 60 * minute
    private var wall = 1_796_000_000_000L
    private var elapsed = 600_000L
    private val clockFrame = UsageClockFrameTracker(
        context.getSharedPreferences("stop-interval-clock-frame", Context.MODE_PRIVATE), { wall }, { elapsed }) { 4 }
    private val fence = ResearchErasureFence(context, clockFrame)
    private val module = CollectionStateMachine.ACK_GATED_MODULES.first()

    @After fun tearDown() { context.deleteSharedPreferences("stop-interval-clock-frame") }

    private fun pass(millis: Long) { wall += millis; elapsed += millis }

    private fun collecting(on: Boolean) =
        fence.reconcileModuleCollection(if (on) setOf(module) else emptySet(), wall, elapsed)

    @Test fun aClosedStopMovesWithALaterStep() {
        collecting(true)
        pass(minute); val stoppedAt = wall; collecting(false)
        pass(10 * minute); val resumedAt = wall; collecting(true)
        assertEquals(listOf(stoppedAt until resumedAt), fence.suspendedIntervals(module))

        pass(minute); wall += 2 * hour; clockFrame.observe()
        assertEquals(listOf(stoppedAt + 2 * hour until resumedAt + 2 * hour), fence.suspendedIntervals(module))
    }

    @Test fun anOpenStopMovesWithAStepWhileItIsOpen() {
        collecting(true)
        pass(minute); val stoppedAt = wall; collecting(false)
        pass(minute); wall -= hour; clockFrame.observe()
        assertEquals(listOf(stoppedAt - hour..Long.MAX_VALUE), fence.suspendedIntervals(module))
    }
}
