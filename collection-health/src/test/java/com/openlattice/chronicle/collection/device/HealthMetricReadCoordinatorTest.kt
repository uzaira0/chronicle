package com.openlattice.chronicle.collection.device

import com.openlattice.chronicle.collection.core.ObservationScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthMetricReadCoordinatorTest {
    @Test fun backlogReadsStayBoundedAndAdvanceBeyondTheOverlap() {
        val checkpoint = FakeCheckpoint(0)
        val coordinator = HealthMetricReadCoordinator(checkpoint)
        var previousEnd = requireNotNull(checkpoint.value)
        repeat(3) {
            coordinator.read<String>(MAX_HEALTH_READ_WINDOW_MILLIS * 4) { start, end ->
                assertTrue(end - start <= MAX_HEALTH_READ_WINDOW_MILLIS)
                assertTrue(end > previousEnd)
                emptyList()
            }
            coordinator.acknowledge()
            previousEnd = requireNotNull(checkpoint.value)
        }
    }

    @Test
    fun consentFloorPreventsBackfillAndRetiredAcknowledgementCannotAdvanceCursor() {
        val checkpoint = FakeCheckpoint(2_000)
        var scope = ObservationScope("enrollment-A:1", 3_000L)
        val coordinator = HealthMetricReadCoordinator(checkpoint, consentScope = { scope })
        coordinator.read<String>(5_000) { start, _ ->
            assertEquals(3_000L, start)
            listOf("accepted-A")
        }
        scope = ObservationScope("enrollment-B:2", 7_000L)
        coordinator.acknowledge()
        assertEquals(2_000L, checkpoint.value)
        coordinator.read<String>(9_000) { start, _ ->
            assertEquals(7_000L, start)
            listOf("accepted-B")
        }
        coordinator.acknowledge()
        assertEquals(9_000L, checkpoint.value)
    }

    @Test
    fun successfulWindowAdvancesCheckpointAfterRead() {
        val checkpoint = FakeCheckpoint()
        val coordinator = HealthMetricReadCoordinator(checkpoint, defaultBackfillMillis = 1_000)

        val records = coordinator.read(nowMillis = 5_000) { start, end ->
            assertEquals(4_000L, start)
            assertEquals(5_000L, end)
            assertNull(checkpoint.value)
            listOf("record")
        }

        assertEquals(listOf("record"), records)
        assertNull(checkpoint.value)
        coordinator.acknowledge()
        assertEquals(5_000L, checkpoint.value)
    }

    @Test
    fun failedWindowDoesNotAdvanceCheckpoint() {
        val checkpoint = FakeCheckpoint(2_000)
        val coordinator = HealthMetricReadCoordinator(checkpoint)

        assertThrows(IllegalStateException::class.java) {
            coordinator.read<String>(nowMillis = 5_000) { _, _ -> error("read failed") }
        }

        assertEquals(2_000L, checkpoint.value)
    }

    @Test
    fun confirmedClockRewindReadsAvailableRecordsAndCommitsTheNewCursorOnlyAfterPersistence() {
        val checkpoint = FakeCheckpoint(80_000)
        val scope = ObservationScope("enrollment-A", 4_250)
        val coordinator = HealthMetricReadCoordinator(checkpoint, consentScope = { scope })

        fun read() = coordinator.read(nowMillis = 5_000, wallConfirmed = true) { start, end ->
            listOf(4_100L, 4_500L).filter { it in start until end }
        }

        assertEquals(listOf(4_500L), read())
        coordinator.reject()
        assertEquals(80_000L, checkpoint.value)
        assertEquals(listOf(4_500L), read())
        coordinator.acknowledge()
        assertEquals(5_000L, checkpoint.value)
    }

    @Test
    fun unconfirmedColdBootKeepsHealthCursorAndReadsCurrentRecordsOnceWallRecovers() {
        val day = 86_400_000L
        val lastGood = 300 * day
        val currentRecord = lastGood + 1_000
        val checkpoint = FakeCheckpoint(lastGood)
        val coordinator = HealthMetricReadCoordinator(checkpoint)
        val requested = mutableListOf<Pair<Long, Long>>()
        fun read(now: Long) = coordinator.read(now) { start, end ->
            requested += start to end
            listOf(currentRecord).filter { it in start until end }
        }

        assertTrue(read(day).isEmpty())
        coordinator.acknowledge()
        assertEquals(lastGood, checkpoint.value)
        assertEquals(0, checkpoint.writes)
        assertTrue(requested.isEmpty())

        val recovered = lastGood + 2_000
        assertEquals(listOf(currentRecord), read(recovered))
        coordinator.acknowledge()
        assertEquals(recovered, checkpoint.value)
        assertEquals(listOf(lastGood - day to recovered), requested)
    }

    @Test
    fun rejectedWindowCanBeRetriedWithoutAdvancingCheckpoint() {
        val checkpoint = FakeCheckpoint(2_000)
        val coordinator = HealthMetricReadCoordinator(checkpoint, overlapMillis = 1_000)

        coordinator.read<String>(5_000) { _, _ -> listOf("first") }
        coordinator.reject()
        val retried = coordinator.read(6_000) { start, end ->
            assertEquals(1_000L, start)
            assertEquals(6_000L, end)
            listOf("retry")
        }

        assertEquals(listOf("retry"), retried)
        assertEquals(2_000L, checkpoint.value)
    }

    @Test
    fun pagerReturnsAllPagesInOrder() = runBlocking {
        val requestedTokens = mutableListOf<String?>()

        val records = readAllHealthMetricPages { token ->
            requestedTokens += token
            when (token) {
                null -> HealthMetricPage(listOf(1, 2), "next")
                "next" -> HealthMetricPage(listOf(3), null)
                else -> error("unexpected token")
            }
        }

        assertEquals(listOf(null, "next"), requestedTokens)
        assertEquals(listOf(1, 2, 3), records)
    }

    @Test
    fun pagerRejectsRepeatedToken() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                readAllHealthMetricPages<Int> { HealthMetricPage(emptyList(), "same") }
            }
        }
    }

    @Test
    fun pagerTreatsEmptyTokenAsCompletion() = runBlocking {
        var pages = 0
        assertEquals(listOf(1), readAllHealthMetricPages {
            pages++
            HealthMetricPage(listOf(1), "")
        })
        assertEquals(1, pages)
    }

    private class FakeCheckpoint(initial: Long? = null) : HealthMetricCheckpoint {
        var value: Long? = initial
        var writes: Int = 0

        override fun read(): Long? = value

        override fun write(endMillis: Long) {
            value = endMillis
            writes += 1
        }
    }
}
