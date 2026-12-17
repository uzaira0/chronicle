package com.openlattice.chronicle.services.usage

import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.collection.core.ObservationScope
import com.openlattice.chronicle.collection.usage.UsageClockFrame
import com.openlattice.chronicle.collection.usage.UsagePollOutcome
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageOccurrenceIdentityTest {
    private val start = 10_000L
    private val end = 20_000L

    @Test fun initialPollAndUncorroboratedRecoveryStillAssignCurrentReceipts() {
        val events = listOf(event(start + 1), event(start + 1))
        val initial = poll(events, corroborated = false)
        val queued = initial.assign(events).filterIsInstance<ExtractedUsageEvent>()
        assertTrue(queued.all { it.usageIdentityVersion == 2 && it.uncertainReread == true })
        assertEquals(2, queued.map { checkNotNull(it.clientEventId) }.toSet().size)
        val saved = checkNotNull(initial.updatedState())
        assertEquals(queued, poll(events, saved, previous = end, from = start, end = end + 1,
            corroborated = false).assign(events))

        // A reboot has no reliable evidence that these are the same physical occurrences.
        val reboot = poll(events, saved, boot = 2, corroborated = false)
            .assign(events).filterIsInstance<ExtractedUsageEvent>()
        assertTrue(reboot.all { it.usageIdentityVersion == 2 && it.uncertainReread == true })
        assertTrue(reboot.map { it.clientEventId }.intersect(queued.map { it.clientEventId }.toSet()).isEmpty())
    }

    @Test fun completeRereadKeepsEveryReceiptAcrossQueueChunksAndPartialRereadStaysUncertain() {
        val first = List(1_001) { event(10_100L) }
        val fresh = poll(first)
        val assigned = fresh.assign(first)
        val entries = buildUsageQueueEntries(assigned, 1) { 2L }
        assertEquals(2, entries.size)
        val queued = entries.flatMap { JsonSerializer.deserializeQueueEntry(it.data) }.filterIsInstance<ExtractedUsageEvent>()
        assertEquals(1_001, queued.map { it.clientEventId }.toSet().size)
        assertTrue(queued.all { it.usageIdentityVersion == 2 && it.uncertainReread == false })

        val after = JsonSerializer.fromJson<UsageIdentityState>(JsonSerializer.toJson(fresh.updatedState()))!!
        val reread = poll(first, after, from = start, end = end + 1L)
        assertEquals(queued.map { it.clientEventId }, reread.assign(first).filterIsInstance<ExtractedUsageEvent>().map { it.clientEventId })

        val partial = first.take(1)
        val unresolved = poll(partial, after, from = start + 1L, end = end + 1L)
            .assign(partial).single() as ExtractedUsageEvent
        assertTrue(unresolved.uncertainReread == true)
        assertFalse(unresolved.clientEventId in queued.map { it.clientEventId })

        val lateAddition = first + first.first()
        val ambiguous = poll(lateAddition, after, from = start, end = end + 1L)
            .assign(lateAddition).filterIsInstance<ExtractedUsageEvent>()
        assertTrue(ambiguous.all { it.uncertainReread == true })
        assertEquals(lateAddition.size, ambiguous.map { it.clientEventId }.toSet().size)
    }

    @Test fun admissibleActivityClassDistinguishesTiesAndCannotBeSubstituted() {
        val events = listOf(event(11_000L).copy(activityClass = "Example.First"),
            event(11_000L).copy(activityClass = "Example.Second"))
        val admitted = ObservationScope("activity:test", start)
        val fresh = poll(events)
        val originals = fresh.assign(events, admitted).filterIsInstance<ExtractedUsageEvent>()
        val state = checkNotNull(fresh.updatedState())
        val reordered = events.reversed()
        val replay = poll(reordered, state, from = start, end = end + 1L)
        assertEquals(originals.reversed(), replay.assign(reordered, admitted))

        val substituted = listOf(events.first(), events.last().copy(activityClass = "Example.Third"))
        val substitutedPoll = poll(substituted, state, from = start, end = end + 1L)
        val unresolved = substitutedPoll.assign(substituted, admitted).filterIsInstance<ExtractedUsageEvent>()
        assertTrue(unresolved.all { it.uncertainReread == true })
        assertTrue(unresolved.none { row -> originals.any { it.clientEventId == row.clientEventId } })

        val withoutClassConsent = poll(events, state, from = start, end = end + 1L)
            .assign(events).filterIsInstance<ExtractedUsageEvent>()
        assertTrue(withoutClassConsent.all { it.uncertainReread == true })
        assertTrue(state.windows.single().includesActivityClass)
        val unconsented = poll(events)
        unconsented.assign(events)
        assertFalse(checkNotNull(unconsented.updatedState()).windows.single().includesActivityClass)
    }

    @Test fun rereadAfterProcessDeathKeepsOriginalOccurrenceZoneAndOffsetThroughTheQueue() {
        val initial = event(start + 1)
        val berlin = initial.copy(timezone = "Europe/Berlin", timezoneProvenance = "observed_change_log",
            timestamp = initial.timestamp.withOffsetSameInstant(ZoneOffset.ofHours(1)))
        val first = poll(listOf(berlin))
        val original = first.assign(listOf(berlin))
        val saved = checkNotNull(JsonSerializer.fromJson<UsageIdentityState>(JsonSerializer.toJson(first.updatedState())))
        val later = listOf(initial.copy(timezoneProvenance = "reported_at_read"))
        val reread = poll(later, saved, from = start, end = end + 1).assign(later)
        assertEquals(original, JsonSerializer.deserializeQueueEntry(JsonSerializer.serializeQueueEntry(reread)))
    }

    private fun poll(
        events: List<ExtractedUsageEvent>, state: UsageIdentityState? = null, previous: Long = state?.polledThrough ?: start,
        from: Long = previous, end: Long = this.end, boot: Int = 1, corroborated: Boolean = true,
    ) = UsageIdentityPoll(state, UsageClockFrame(5L, 0L), boot,
        UsagePollOutcome(ChronicleData(events), end, previous, queriedFrom = from), corroborated)

    private fun event(timestamp: Long) = ExtractedUsageEvent("org.example.app", "Activity Resumed", 1,
        Instant.ofEpochMilli(timestamp).atOffset(ZoneOffset.UTC), "UTC", "", "Example")
}
