package com.openlattice.chronicle.collection.usage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.collection.core.CollectionWindow
import com.openlattice.chronicle.collection.sink.UsageEventSink
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.upload.mapUsageSamplesForUpload
import com.openlattice.chronicle.services.usage.buildUsageQueueEntries
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UPLOAD_EVIDENCE_CALLBACK
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant
import java.time.ZoneOffset
import java.util.NavigableMap
import java.util.TreeMap
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class UsageClockCheckpointTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val databaseName = "usage-clock-checkpoint"
    private var db = openDatabase()
    private val cursor = Instant.parse("2026-11-27T12:00:00Z").toEpochMilli()
    private val day = 86_400_000L
    private val minute = 60_000L
    private val floor = cursor - 3 * day
    private val boot = 3
    private var event = (FakeUsageEventPoller.oneEvent("LateHistory").single() as ExtractedUsageEvent)
        .copy(timestamp = Instant.ofEpochMilli(cursor + day).atOffset(ZoneOffset.UTC))
    private var visible = false
    private var occurrences = 1
    private var reads = 0
    private val provider = object : UsageEventPoller {
        override fun poll(
            previousPollTimestamp: Long,
            currentPollTimestamp: Long,
            users: NavigableMap<Long, String>,
        ): ChronicleData {
            reads++
            val timestamp = event.timestamp.toInstant().toEpochMilli()
            val records = if (visible && timestamp in previousPollTimestamp until currentPollTimestamp) {
                List(occurrences) { event }
            } else emptyList()
            return ChronicleData(records)
        }
    }

    @After fun tearDown() {
        db.close()
        context.deleteDatabase(databaseName)
    }

    @Test fun emptyPollAfterForwardClockChangeRecoversLateHistoryAndResumes() {
        checkpoints(minute).commitPollTimestamp(cursor)
        val jumped = cursor + 2 * day

        poll(jumped, 2 * minute)
        val afterFirstEmptyPoll = checkpoints(2 * minute).readPreviousPollTimestamp()
        assertTrue(queued().isEmpty())
        db.close()
        db = openDatabase()
        poll(jumped + minute, 3 * minute)
        val afterSecondEmptyPoll = checkpoints(3 * minute).readPreviousPollTimestamp()
        assertTrue(queued().isEmpty())

        // The provider's event appears after both empty reads, inside the already queried interval.
        visible = true
        val recoveredAt = jumped + 2 * minute
        poll(recoveredAt, 4 * minute)
        assertEquals(listOf(event.timestamp), queued().map { it.timestamp })
        assertEquals(cursor, afterFirstEmptyPoll)
        assertEquals(cursor, afterSecondEmptyPoll)
        assertEquals(recoveredAt, checkpoints(4 * minute).readPreviousPollTimestamp())

        poll(recoveredAt + minute, 5 * minute)
        assertEquals(1, queued().size)
        assertEquals(recoveredAt + minute, checkpoints(5 * minute).readPreviousPollTimestamp())
    }

    @Test fun emptyPollAfterOrdinaryDelayAdvancesTheCursor() {
        checkpoints(minute).commitPollTimestamp(cursor)
        val now = cursor + 2 * day - 1 // Wall and elapsed time are sampled separately.

        poll(now, minute + 2 * day)

        assertEquals(now, checkpoints(minute + 2 * day).readPreviousPollTimestamp())
        assertTrue(queued().isEmpty())
    }

    @Test fun oneMillisecondOfSamplingJitterDoesNotReplayPreviouslyConsumedHistory() {
        checkpoints(minute).commitPollTimestamp(cursor)
        event = event.copy(timestamp = Instant.ofEpochMilli(cursor - 1).atOffset(ZoneOffset.UTC))
        visible = true

        poll(cursor + minute - 1, 2 * minute)

        assertTrue(queued().isEmpty())
    }

    @Test fun forwardStepWithStillQueryableUnshiftedHistoryDoesNotSkipTheOriginalWindow() {
        checkpoints(minute).commitPollTimestamp(cursor)
        event = event.copy(timestamp = Instant.ofEpochMilli(cursor + minute / 2).atOffset(ZoneOffset.UTC))
        visible = true
        val jumped = cursor + 2 * day

        poll(jumped, 2 * minute)

        assertEquals(listOf(event.timestamp), queued().map { it.timestamp })
        assertEquals(1, queued().mapNotNull { it.clientEventId }.distinct().size)
        assertEquals(jumped, checkpoints(2 * minute).readPreviousPollTimestamp())
    }

    @Test fun equalLookingObservationsKeepBothIdsInRoomAndOnTheWire() {
        checkpoints(minute).commitPollTimestamp(cursor)
        visible = true
        occurrences = 2
        poll(cursor + 2 * day, 2 * minute)
        val ids = queued().map { requireNotNull(it.clientEventId) }
        assertEquals(2, ids.size)
        assertEquals(2, ids.toSet().size)

        db.close()
        db = openDatabase()
        val wire = mapUsageSamplesForUpload(queued(), UUID(0, 1), "synthetic")
            .filterIsInstance<ChronicleUsageEvent>()
        assertEquals(ids, wire.map { it.clientEventId })
        assertEquals(listOf(event.timestamp, event.timestamp), wire.map { it.timestamp })
    }

    @Test fun emptyPollAfterRewindStillRecoversLateHistory() {
        checkpoints(minute).commitPollTimestamp(cursor)
        val rewound = cursor - 2 * day
        event = event.copy(timestamp = Instant.ofEpochMilli(rewound - minute / 2).atOffset(ZoneOffset.UTC))
        poll(rewound, 2 * minute)
        assertEquals(cursor, checkpoints(2 * minute).readPreviousPollTimestamp())
        assertTrue(queued().isEmpty())

        visible = true
        poll(rewound + minute, 3 * minute)
        assertEquals(listOf(event.timestamp), queued().map { it.timestamp })
        assertEquals(rewound + minute, checkpoints(3 * minute).readPreviousPollTimestamp())
    }

    @Test fun emptyPollFromBeforeAMidPollRewindDoesNotConsumeTheCorrectedInterval() {
        checkpoints(minute).commitPollTimestamp(cursor)
        val sampledEnd = cursor + 2 * minute
        val rewound = sampledEnd - 2 * day
        event = event.copy(timestamp = Instant.ofEpochMilli(rewound - minute / 2).atOffset(ZoneOffset.UTC))
        visible = true

        // Android has already shifted the event before the acquisition uses the old wall interval.
        poll(sampledEnd, 3 * minute, liveWall = rewound)
        val afterEmptyPoll = checkpoints(3 * minute).readPreviousPollTimestamp()
        assertTrue(queued().isEmpty())

        poll(rewound + minute, 4 * minute)
        assertEquals(listOf(event.timestamp), queued().map { it.timestamp })
        assertEquals(cursor, afterEmptyPoll)
        assertEquals(rewound + minute, checkpoints(4 * minute).readPreviousPollTimestamp())
    }

    @Test fun anOrdinaryOfflineRebootKeepsCollectingWithoutComparingElapsedAcrossBoots() {
        checkpoints(minute, bounds = (cursor - 5)..(cursor + 5)).commitPollTimestamp(cursor)
        val now = cursor + 2 * day

        visible = true
        poll(now, 2 * minute, boot + 1)

        assertEquals(listOf(event.timestamp), queued().map { it.timestamp })
        assertEquals(now, checkpoints(2 * minute, boot + 1).readPreviousPollTimestamp())
    }

    @Test fun unconfirmedWallAfterRebootDoesNotConsumeTheOldCursorOrQueueWrongDatedHistory() {
        checkpoints(minute, bounds = (cursor - 5)..(cursor + 5)).commitPollTimestamp(cursor)
        val wrongWall = cursor - 2 * day
        event = event.copy(timestamp = Instant.ofEpochMilli(wrongWall - minute / 2).atOffset(ZoneOffset.UTC))
        visible = true

        poll(wrongWall, 2 * minute, boot + 1)
        assertEquals(0, reads)
        assertTrue(queued().isEmpty())
        assertEquals(cursor, checkpoints(2 * minute, boot + 1).readPreviousPollTimestamp())

        // The provider now reports a usable observation after the old cursor.
        event = event.copy(timestamp = Instant.ofEpochMilli(cursor + minute / 2).atOffset(ZoneOffset.UTC))
        val corrected = cursor + minute
        poll(corrected, 3 * minute, boot + 1, bounds = (corrected - 5)..(corrected + 5))
        assertEquals(listOf(event.timestamp), queued().map { it.timestamp })
        assertEquals(corrected, checkpoints(3 * minute, boot + 1).readPreviousPollTimestamp())
    }

    @Test fun aConfirmedRebootRecoversStillQueryableHistoryBeforeAKnownFastCursor() {
        val realPrior = cursor - 2 * day
        checkpoints(minute, bounds = (realPrior - 5)..(realPrior + 5)).commitPollTimestamp(cursor)
        db.close()
        db = openDatabase()
        event = event.copy(timestamp = Instant.ofEpochMilli(realPrior + minute).atOffset(ZoneOffset.UTC))
        visible = true
        val now = cursor + minute

        poll(now, 2 * minute, boot + 1, bounds = (now - 5)..(now + 5))

        assertEquals(listOf(event.timestamp), queued().map { it.timestamp })
        assertEquals(now, checkpoints(2 * minute, boot + 1).readPreviousPollTimestamp())
    }

    private fun openDatabase() = Room.databaseBuilder(context, ChronicleDb::class.java, databaseName)
        .allowMainThreadQueries().addCallback(UPLOAD_EVIDENCE_CALLBACK).build()

    private fun checkpoints(elapsed: Long, bootCount: Int = boot, bounds: LongRange? = null) =
        DaoUsagePollCheckpointStore(db.usagePollCheckpointDao(), "enrollment:1", floor, elapsed, bootCount, bounds)

    private fun poll(now: Long, elapsed: Long, bootCount: Int = boot, liveWall: Long = now, bounds: LongRange? = null) {
        val module = UsageEventsCollectionModule(provider, checkpoints(elapsed, bootCount, bounds), { floor }, wallMillis = { liveWall })
        val outcome = module.pollWindow(TreeMap(), CollectionWindow(floor, now)) ?: return
        assertTrue(UsageModulePersistence.persist(
            entries = buildUsageQueueEntries(outcome.events, now) { 1L },
            currentPollTimestamp = now,
            sink = UsageEventSink(db.queueEntryData()),
            commitCheckpoint = { module.commitCheckpoint(outcome) },
            transaction = { body -> db.runInTransaction(body) },
        ))
    }

    private fun queued() = db.queueEntryData().getNextEntries(10).flatMap { row ->
        JsonSerializer.deserializeQueueEntry(row.data).filterIsInstance<ExtractedUsageEvent>()
    }
}
