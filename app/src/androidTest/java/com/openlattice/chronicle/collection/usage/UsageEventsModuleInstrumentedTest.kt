package com.openlattice.chronicle.collection.usage


import com.openlattice.chronicle.android.fromInteractionType

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.openlattice.chronicle.IsolatedChronicleTestDb
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.collection.core.CollectionWindow
import com.openlattice.chronicle.collection.sink.UsageEventSink
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.usage.buildUsageQueueEntries
import com.openlattice.chronicle.storage.ChronicleDb
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.OffsetDateTime
import java.util.NavigableMap
import java.util.TreeMap

/**
 * Instrumented-test [UsageEventPoller] returning a fixed [ChronicleData]. The JVM
 * `FakeUsageEventPoller` lives in `src/test/` and is not visible to `androidTest`, so
 * this minimal stand-in is declared here.
 */
private class StubUsageEventPoller(private val result: ChronicleData) : UsageEventPoller {
    override fun poll(
        previousPollTimestamp: Long,
        currentPollTimestamp: Long,
        users: NavigableMap<Long, String>,
    ): ChronicleData = result
}

/**
 * Phase 4B instrumented coverage: drives [UsageEventsCollectionModule] +
 * [UsageEventSink] + [UsageModulePersistence] against the real SQLCipher-backed
 * [ChronicleDb] (refactor plan §7.2 step 18 — "Android instrumented test for real Room
 * write").
 *
 * Proves the module path lands both the `dataQueue` row and the `usage_poll_checkpoints`
 * row through the current fresh encrypted Room schema and the real `runInTransaction`. Requires
 * a connected device/emulator; when none is available the run is a BLOCKER and the JVM
 * `UsageEventsCollectionModuleTest` / `UsageModulePersistenceTest` are the strongest
 * local proof.
 */
@RunWith(AndroidJUnit4::class)
class UsageEventsModuleInstrumentedTest {

    private lateinit var db: ChronicleDb
    private lateinit var checkpoints: DaoUsagePollCheckpointStore
    private lateinit var isolatedDb: IsolatedChronicleTestDb

    @Before
    fun setUp() {
        isolatedDb = IsolatedChronicleTestDb.create("usage_events")
        db = isolatedDb.db
        checkpoints = DaoUsagePollCheckpointStore(db.usagePollCheckpointDao(), "instrumented-enrollment:1")
    }

    @After
    fun tearDown() {
        isolatedDb.close()
    }

    private fun event(activityClass: String?) = ExtractedUsageEvent(eventType = fromInteractionType("Activity Resumed"),
        appPackageName = "com.example.app",
        interactionType = "Activity Resumed",
        timestamp = OffsetDateTime.parse("2026-05-20T00:00:00Z"),
        timezone = "UTC",
        user = "",
        applicationLabel = "Example",
        activityClass = activityClass,
    )

    /** The device clock probe launches Settings across a real clock correction and supplies the prior cursor. */
    @Test fun deviceClockCorrectionReadsTheSettingsEventFromUsageStats() {
        val args = InstrumentationRegistry.getArguments()
        val prior = args.getString("priorWallMillis")?.toLong()
        org.junit.Assume.assumeTrue("dedicated emulator clock probe", prior != null)
        val floor = requireNotNull(args.getString("captureFloorMillis")).toLong()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val now = System.currentTimeMillis()
        assertTrue(requireNotNull(prior) > now)
        checkpoints.commitPollTimestamp(prior)
        // The host sets the guest's corrected clock before this controlled run.
        val confirmed = DaoUsagePollCheckpointStore(db.usagePollCheckpointDao(), "instrumented-enrollment:1",
            serverTimeBoundsAtPoll = now..now)
        val module = UsageEventsCollectionModule(SystemUsageEventPoller(context), confirmed, { floor })
        val outcome = requireNotNull(module.pollWindow(TreeMap(), CollectionWindow(floor, now)))
        val settings = outcome.events.filterIsInstance<ExtractedUsageEvent>().filter {
            it.appPackageName == "com.android.settings" && it.timestamp.toInstant().toEpochMilli() in floor until now
        }
        assertTrue("the corrected clock's Settings event is recovered", settings.isNotEmpty())
        db.runInTransaction { module.commitCheckpoint(outcome) }
        assertEquals(now, checkpoints.readPreviousPollTimestamp())
    }

    @Test
    fun moduleManagerPathWritesUsageRowAndCheckpointThroughRealRoom() {
        val current = System.currentTimeMillis()
        val poller = StubUsageEventPoller(ChronicleData(listOf(event("com.example.RealActivity"))))
        val module = UsageEventsCollectionModule(
            poller = poller,
            checkpointStore = checkpoints,
            previousPollTimestampFallback = { current - 900_000L },
        )
        val sink = UsageEventSink(db.queueEntryData())

        val outcome = requireNotNull(module.pollWindow(TreeMap(), CollectionWindow(0L, current)))
        val entries = buildUsageQueueEntries(outcome.events, System.currentTimeMillis()) { System.nanoTime() }
        UsageModulePersistence.persist(
            entries = entries,
            currentPollTimestamp = current,
            sink = sink,
            commitCheckpoint = module::commitCheckpoint,
            transaction = { body -> db.runInTransaction(body) },
        )

        // dataQueue row landed and activityClass survived the on-disk byte payload.
        val stored = db.queueEntryData().getNextEntries(10)
        assertEquals(1, stored.size)
        val restored = JsonSerializer.deserializeQueueEntry(stored.single().data)
        assertEquals("com.example.RealActivity", (restored.single() as ExtractedUsageEvent).activityClass)

        // usage_poll_checkpoints row advanced to the current poll timestamp.
        assertEquals(
            current,
            checkpoints.readPreviousPollTimestamp(),
        )
    }

    @Test
    fun emptyPollAdvancesCheckpointWithoutWritingRowsThroughRealRoom() {
        val current = System.currentTimeMillis()
        val module = UsageEventsCollectionModule(
            poller = StubUsageEventPoller(ChronicleData(emptyList())),
            checkpointStore = checkpoints,
            previousPollTimestampFallback = { current - 900_000L },
        )
        val sink = UsageEventSink(db.queueEntryData())

        val outcome = requireNotNull(module.pollWindow(TreeMap(), CollectionWindow(0L, current)))
        UsageModulePersistence.persist(
            entries = buildUsageQueueEntries(outcome.events, System.currentTimeMillis()) { System.nanoTime() },
            currentPollTimestamp = current,
            sink = sink,
            commitCheckpoint = module::commitCheckpoint,
            transaction = { body -> db.runInTransaction(body) },
        )

        assertTrue(db.queueEntryData().getNextEntries(10).isEmpty())
        assertEquals(
            current,
            checkpoints.readPreviousPollTimestamp(),
        )
    }
}
