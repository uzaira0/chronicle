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
import com.openlattice.chronicle.services.usage.UsageIdentityPoll
import com.openlattice.chronicle.services.usage.UsageOccurrenceIdentity
import com.openlattice.chronicle.services.usage.buildUsageQueueEntries
import com.openlattice.chronicle.storage.UsagePollCheckpointEntity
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
    private var readStart = 0L
    private val provider = object : UsageEventPoller {
        override fun poll(
            previousPollTimestamp: Long,
            currentPollTimestamp: Long,
            users: NavigableMap<Long, String>,
        ): ChronicleData {
            reads++
            readStart = previousPollTimestamp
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

    /**
     * Empty reads right after a forward step keep the cursor; Android moved its history by the step (UsageStatsDatabase
     * .onTimeChanged), so what it returns later lies past the moved cursor and is read once.
     */
    @Test fun emptyPollAfterForwardClockChangeKeepsTheCursorUntilTheMovedHistoryIsRead() {
        checkpoints(minute).commitPollTimestamp(cursor)
        val jumped = cursor + 2 * day
        event = event.copy(timestamp = Instant.ofEpochMilli(cursor + minute / 2 + 2 * day - minute).atOffset(ZoneOffset.UTC))

        poll(jumped, 2 * minute)
        val afterFirstEmptyPoll = checkpoints(2 * minute).readPreviousPollTimestamp()
        assertTrue(queued().isEmpty())
        db.close()
        db = openDatabase()
        poll(jumped + minute, 3 * minute)
        val afterSecondEmptyPoll = checkpoints(3 * minute).readPreviousPollTimestamp()
        assertTrue(queued().isEmpty())

        // The provider's event appears after both empty reads, past the cursor moved by the step.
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

    /**
     * Android moves stored history by a forward step: an event from before the cursor comes back past the old cursor and
     * is not read again; one from between the cursor and the step comes back moved and is read once.
     */
    @Test fun forwardStepReadsOnlyWhatFollowedTheCursorInTheMovedHistory() {
        checkpoints(minute).commitPollTimestamp(cursor)
        val jumped = cursor + 2 * day
        val step = 2 * day - minute
        event = event.copy(timestamp = Instant.ofEpochMilli(cursor - minute / 2 + step).atOffset(ZoneOffset.UTC))
        visible = true
        poll(jumped, 2 * minute)
        assertTrue("history from before the cursor is not read again", queued().isEmpty())
        db.close()
        db = openDatabase()
        db.usagePollCheckpointDao().upsert(UsagePollCheckpointEntity("usage_events:enrollment:1", cursor))
        db.usagePollCheckpointDao().upsert(UsagePollCheckpointEntity("usage_events:enrollment:1:elapsed", minute))
        event = event.copy(timestamp = Instant.ofEpochMilli(cursor + minute / 2 + step).atOffset(ZoneOffset.UTC))

        poll(jumped, 2 * minute)

        assertEquals(listOf(event.timestamp), queued().map { it.timestamp })
        assertEquals(1, queued().mapNotNull { it.clientEventId }.distinct().size)
        assertEquals(jumped, checkpoints(2 * minute).readPreviousPollTimestamp())
    }

    @Test fun equalLookingObservationsKeepBothIdsInRoomAndOnTheWire() {
        checkpoints(minute).commitPollTimestamp(cursor)
        visible = true
        occurrences = 2
        // Two days of ordinary time: the wall and elapsed clocks advanced together.
        poll(cursor + 2 * day, minute + 2 * day)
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

    @Test fun anUnconfirmedWallAfterRebootKeepsCollectingAndCanMatchAReplayInTheNewBoot() {
        event = event.copy(timestamp = Instant.ofEpochMilli(floor + minute).atOffset(ZoneOffset.UTC))
        visible = true
        poll(cursor, minute, bounds = (cursor - 5)..(cursor + 5))
        val first = queued().single()

        val wrongWall = cursor - day
        poll(wrongWall, 2 * minute, boot + 1)

        assertEquals(2, reads)
        val recovered = queued().last()
        assertTrue(recovered.clientEventId != first.clientEventId)
        assertEquals(true, recovered.uncertainReread)
        assertEquals("keep the previous boot's recovery evidence until a fresh measurement", cursor,
            checkpoints(2 * minute, boot + 1).readPreviousPollTimestamp())
        event = event.copy(user = "another device user", applicationLabel = "Renamed app", timezone = "America/Santiago")
        poll(wrongWall, 2 * minute, boot + 1)
        assertEquals(listOf(first.clientEventId, recovered.clientEventId, recovered.clientEventId),
            queued().map { it.clientEventId })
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

    @Test fun offlineRebootAfterAFastClockRecoversHistoryBeforeTheDisplacedCursor() {
        val realPrior = cursor - 60 * minute
        checkpoints(minute, bounds = realPrior..realPrior).commitPollTimestamp(cursor)
        event = event.copy(timestamp = Instant.ofEpochMilli(realPrior + 5 * minute).atOffset(ZoneOffset.UTC))
        visible = true

        // The corrected wall has now passed the old cursor, without a fresh server measurement.
        poll(cursor + minute, 2 * minute, boot + 1)

        assertEquals(listOf(event.timestamp), queued().map { it.timestamp })
        assertEquals(realPrior, readStart)
        val evidence = db.uploadQueueEvidenceDao().get("USAGE", db.queueEntryData().keysFrom(0)).single()
        assertEquals(null, evidence.captureClockEpoch)
        assertEquals("retain the displaced checkpoint until clock evidence permits recovery", cursor,
            checkpoints(2 * minute, boot + 1).readPreviousPollTimestamp())
    }

    @Test fun theFirstBuild94ReadNeverReplaysLegacyAcknowledgedHistory() {
        val dao = db.usagePollCheckpointDao()
        // Build <=92 already uploaded this event under a random id, then committed this cursor.
        dao.upsert(UsagePollCheckpointEntity("usage_events:enrollment:1", cursor))
        event = event.copy(timestamp = Instant.ofEpochMilli(cursor - minute).atOffset(ZoneOffset.UTC))
        visible = true
        poll(cursor + minute, minute)

        assertTrue("an upgrade cannot recreate acknowledged random-id events with new ids", queued().isEmpty())
        assertEquals(cursor, readStart)
    }

    @Test fun anOfflineRebootAfterAnUpgradeUsesTheCurrentCursorsTrustedBound() {
        checkpoints(-1, -1).commitPollTimestamp(cursor)
        val trusted = cursor + minute - 60 * minute
        poll(cursor + minute, minute, bounds = trusted..trusted)
        db.close()
        db = openDatabase()
        event = event.copy(timestamp = Instant.ofEpochMilli(cursor - 30 * minute).atOffset(ZoneOffset.UTC))
        visible = true

        poll(cursor + minute / 2, 2 * minute, boot + 1)

        assertEquals(listOf(event.timestamp), queued().map { it.timestamp })
        assertEquals(trusted, readStart)
    }

    @Test fun anUpgradeUnderAFastClockKeepsCollectingAfterTheCorrection() {
        // The legacy checkpoint has no usable boot or elapsed evidence.
        checkpoints(-1, -1).commitPollTimestamp(cursor)
        poll(cursor + minute, minute)

        val correctedCheckpoint = cursor + minute - 60 * minute
        event = event.copy(timestamp = Instant.ofEpochMilli(correctedCheckpoint + minute / 2).atOffset(ZoneOffset.UTC))
        visible = true
        val corrected = correctedCheckpoint + minute
        poll(corrected, 2 * minute)

        val first = event.timestamp
        assertEquals(listOf(first), queued().map { it.timestamp })
        assertEquals(correctedCheckpoint, readStart)
        assertEquals(corrected, checkpoints(2 * minute).readPreviousPollTimestamp())

        val next = corrected + 15 * minute
        event = event.copy(timestamp = Instant.ofEpochMilli(next - minute / 2).atOffset(ZoneOffset.UTC))
        poll(next, 17 * minute)

        assertEquals(listOf(first, event.timestamp), queued().map { it.timestamp })
        assertEquals(corrected, readStart)
        assertEquals(next, checkpoints(17 * minute).readPreviousPollTimestamp())
    }

    @Test fun aNoEvidenceRewindWithoutTrustedBoundsRecoversFromConsent() {
        checkpoints(-1, -1).commitPollTimestamp(cursor)
        val upgraded = checkpoints(minute)
        upgraded.readOrRememberStart { floor }
        upgraded.commitPollTimestamp(cursor + minute)

        assertEquals(floor, checkpoints(2 * minute, boot + 1)
            .pollStart(cursor + minute, cursor - minute / 2, floor, true))
    }

    @Test fun aDisplacedBuild93CursorWithoutTrustedBoundsRecoversFromConsent() {
        checkpoints(minute).commitPollTimestamp(cursor)

        poll(cursor - minute, 2 * minute, boot + 1)

        assertEquals(floor, readStart)
    }

    @Test fun aDisplacedBuild93CursorUsesTheNewestTrustedBound() {
        val prior = cursor - 60 * minute
        checkpoints(minute, bounds = prior..prior).commitPollTimestamp(cursor)

        poll(cursor - minute, 2 * minute)

        assertEquals(cursor - 2 * minute, readStart)
    }

    private fun openDatabase() = Room.databaseBuilder(context, ChronicleDb::class.java, databaseName)
        .allowMainThreadQueries().addCallback(UPLOAD_EVIDENCE_CALLBACK).build()

    private fun checkpoints(elapsed: Long, bootCount: Int = boot, bounds: LongRange? = null) =
        DaoUsagePollCheckpointStore(db.usagePollCheckpointDao(), "enrollment:1", floor, elapsed, bootCount, bounds)

    private fun poll(now: Long, elapsed: Long, bootCount: Int = boot, liveWall: Long = now, bounds: LongRange? = null) {
        val checkpoint = checkpoints(elapsed, bootCount, bounds)
        val initialStart = checkpoint.readOrRememberStart { floor }
        val module = UsageEventsCollectionModule(provider, checkpoint, { initialStart }, wallMillis = { liveWall })
        val outcome = module.pollWindow(TreeMap(), CollectionWindow(floor, now)) ?: return
        val identity = UsageOccurrenceIdentity(db.lifecycleStateDao(), "enrollment:1")
        val poll = UsageIdentityPoll(identity.read(), UsageClockFrame(1, 0), bootCount, outcome,
            checkpoint.corroboratesCursor(outcome.previousPollTimestamp, now))
        assertTrue(UsageModulePersistence.persist(
            entries = buildUsageQueueEntries(poll.assign(outcome.events), now) { 1L },
            currentPollTimestamp = now,
            sink = UsageEventSink(db.queueEntryData()),
            commitCheckpoint = {
                module.commitCheckpoint(outcome)
                poll.updatedState()?.let(identity::write)
            },
            transaction = { body -> db.runInTransaction(body) },
        ))
    }

    private fun queued() = db.queueEntryData().getNextEntries(10).flatMap { row ->
        JsonSerializer.deserializeQueueEntry(row.data).filterIsInstance<ExtractedUsageEvent>()
    }
}
