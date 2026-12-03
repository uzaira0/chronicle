package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.storage.CaptureClockEvidence
import com.openlattice.chronicle.time.HistoricalClockFrame
import org.junit.Assert.assertEquals
import org.junit.Test

class ClockCaptureWindowTest {
    @Test fun recordedSensorBoundsSeparateKnownCapturesFromBoundaryOverlaps() {
        val epoch = "current-clock"
        val windows = QueueCaptureWindows(listOf(20L..29L), 10L, 0L, listOf(HistoricalClockFrame(0L..29L, -30L)),
            captureClockEpoch = epoch)
        fun observed(bounds: LongRange) = windows.decide(45, 60, CaptureClockEvidence(bounds, epoch))
        assertEquals(WindowDecision.ERASE, observed(8L..9L))
        assertEquals(WindowDecision.HOLD, observed(9L..10L))
        assertEquals(WindowDecision.ERASE, observed(20L..29L))
        assertEquals(WindowDecision.HOLD, observed(29L..30L))
        assertEquals(WindowDecision.KEEP, observed(30L..31L))
        assertEquals(WindowDecision.HOLD, windows.decide(45, 60, CaptureClockEvidence(30L..31L, "older-clock")))
    }

    @Test fun theOldClockCannotEraseARecordThatTheOtherClockPlacesAfterTheStop() {
        val windows = QueueCaptureWindows(emptyList(), 10L, 0L, listOf(HistoricalClockFrame(0L..29L, -10L)))
        assertEquals(WindowDecision.HOLD, windows.decide(19, 30))
        assertEquals(WindowDecision.ERASE, windows.decide(19, 9))
        assertEquals(WindowDecision.KEEP, windows.decide(20, 30))
        // Owner ruling 2026-12-01: an unmeasured boot holds only what may lie in a window, and never erases.
        assertEquals(WindowDecision.KEEP, windows.decide(20, null, clockKnown = false))
        assertEquals(WindowDecision.HOLD, windows.decide(20, 9, clockKnown = false))
    }
}
