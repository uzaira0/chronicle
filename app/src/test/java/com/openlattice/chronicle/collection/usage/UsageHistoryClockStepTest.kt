package com.openlattice.chronicle.collection.usage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.collection.core.CollectionWindow
import com.openlattice.chronicle.collection.sink.UsageEventSink
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.usage.buildUsageQueueEntries
import com.openlattice.chronicle.services.usage.UsageIdentityPoll
import com.openlattice.chronicle.services.usage.UsageOccurrenceIdentity
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UPLOAD_EVIDENCE_CALLBACK
import com.openlattice.chronicle.storage.nextQueueWriteTimestamp
import com.openlattice.chronicle.time.UsageClockFrameTracker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant
import java.time.ZoneOffset
import java.util.NavigableMap
import java.util.TreeMap
import kotlin.math.abs

/**
 * What Android's UsageStats does to its stored history when the wall clock is set, and what the participant's study
 * must then receive: every event captured after consent exactly once, nothing captured before it (user ruling
 * 2026-12-02), each with the time UsageStats reports.
 *
 * Android moves its whole stored history by a wall-clock step of more than two seconds: UsageStatsService's
 * checkAndGetTimeLocked compares wall time with elapsed time against its last reference, and UserUsageStatsService /
 * UsageStatsDatabase.onTimeChanged then rename every stored interval file by the step (the 4 Dec emulator run logged
 * "UsageStatsDatabase: Time changed by +3h59m52s845ms. files deleted: 0 files moved: 4"). A reboot takes a new
 * reference and moves nothing. On that run build 95 re-read the moved history after a backward then forward step and
 * uploaded 365 events from before consent and 16 again under new ids (qa/run-1/clock-change-evidence.txt).
 */
@RunWith(RobolectricTestRunner::class)
class UsageHistoryClockStepTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val databaseName = "usage-history-clock-step"
    private var db = openDatabase()
    private val second = 1_000L
    private val minute = 60_000L
    private val hour = 3_600_000L

    // The phone: real time runs on; its wall clock is real time plus what the participant set; elapsed time restarts at boot.
    private var real = Instant.parse("2026-12-04T05:43:00Z").toEpochMilli()
    private var userOffset = 0L
    private var boot = 7
    private var bootedAt = real - 10 * minute
    private var consentReal: Long? = null
    private val usageStats = UsageStats()
    private val clockFrame = UsageClockFrameTracker(context.getSharedPreferences("usage-clock-frame-test", Context.MODE_PRIVATE),
        ::wall, ::elapsed) { boot }
    /** Whether the app sees TIME_SET (StartOnBoot); a stopped app does not. */
    private var receivesTimeSet = true

    private fun wall() = real + userOffset
    private fun elapsed() = real - bootedAt

    /** UsageStats as AOSP implements it: stamps with the wall clock and moves stored history by each in-boot step. */
    private inner class UsageStats : UsageEventPoller {
        private val stored = mutableListOf<Pair<String, Long>>()
        private var reference = wall() - elapsed()
        var beforeNextQuery: () -> Unit = {}

        fun reboot() { reference = wall() - elapsed() }

        private fun checkTime() {
            val step = (wall() - elapsed()) - reference
            if (abs(step) > 2 * second) {
                stored.replaceAll { (name, stamp) -> name to stamp + step }
                reference = wall() - elapsed()
            }
        }

        fun report(name: String) {
            checkTime()
            stored += name to wall()
        }

        override fun poll(
            previousPollTimestamp: Long,
            currentPollTimestamp: Long,
            users: NavigableMap<Long, String>,
        ): ChronicleData {
            beforeNextQuery().also { beforeNextQuery = {} }
            checkTime()
            return ChronicleData(stored.filter { it.second in previousPollTimestamp until currentPollTimestamp }
                .map { (name, stamp) -> usageEvent(name, stamp) })
        }
    }

    @After fun tearDown() {
        db.close()
        context.deleteDatabase(databaseName)
        context.deleteSharedPreferences("usage-clock-frame-test")
    }

    /** The 4 Dec emulator run: back two hours, then two hours ahead of real time, then back to real time. */
    @Test fun aForwardStepNeitherReuploadsHistoryNorUncoversEventsFromBeforeConsent() {
        happen("pre1"); happen("pre2"); happen("pre3")
        pass(6 * minute); accept()
        happen("post1"); happen("post2")
        pass(4 * minute); poll()
        happen("post3"); pass(2 * minute)

        setWall(-2 * hour); pass(20 * second)
        setWall(2 * hour); pass(10 * second)
        poll()
        assertUploadedOnce("post1", "post2", "post3")

        setWall(0); pass(20 * second)
        happen("post4"); pass(minute)
        poll()
        assertUploadedOnce("post1", "post2", "post3", "post4")
    }

    @Test fun aBackwardStepReadsWhatFollowedTheCursorOnceAndNothingEarlier() {
        happen("pre1"); pass(minute); accept()
        happen("post1"); pass(minute); poll()
        happen("post2"); pass(minute)
        setWall(-2 * hour)
        happen("post3"); pass(minute)
        poll()
        assertUploadedOnce("post1", "post2", "post3")

        happen("post4"); pass(minute)
        poll()
        assertUploadedOnce("post1", "post2", "post3", "post4")
    }

    @Test fun modernQueueAndOccurrenceEvidenceCommitTogetherAfterAnInFlightStepAndReboot() {
        accept()
        happen("first"); pass(minute); poll()
        usageStats.report("twin"); usageStats.report("twin"); pass(minute); poll()

        happen("forward"); pass(minute)
        poll(beforeCommit = { setWall(2 * hour) })
        happen("backward"); pass(minute)
        poll(beforeCommit = { setWall(0) })
        db.close()
        db = openDatabase()
        reboot()
        happen("reboot"); pass(minute); poll()

        assertUploadedOnce("first", "twin", "twin", "forward", "backward", "reboot")
        val samples = db.queueEntryData().getNextEntries(100).flatMap { JsonSerializer.deserializeQueueEntry(it.data) }
            .filterIsInstance<ExtractedUsageEvent>()
        assertEquals(List(6) { 2 }, samples.map { it.usageIdentityVersion })
        assertEquals(listOf(true, false, false, true, true, true), samples.map { it.uncertainReread })
        assertEquals(6, samples.map { it.clientEventId }.toSet().size)
        val saved = checkNotNull(UsageOccurrenceIdentity(db.lifecycleStateDao(), "enrollment:1").read())
        assertEquals(6, saved.windows.sumOf { it.receipts.size })
    }

    /** A step between the first poll after consent and its successor, with the consent shortly before the cursor. */
    @Test fun aForwardStepJustAfterConsentKeepsTheConsentBoundary() {
        happen("pre1"); pass(30 * second); happen("pre2"); pass(30 * second)
        accept()
        happen("post1"); pass(30 * second); poll()
        setWall(3 * hour)
        happen("post2"); pass(minute)
        poll()
        assertUploadedOnce("post1", "post2")
    }

    /** Two polls overlap: the one that commits second re-reads from the cursor the first one left. */
    @Test fun overlappingPollsAcrossAStepQueueEachEventOnce() {
        accept()
        happen("post1"); pass(minute); poll()
        happen("post2"); pass(minute)
        setWall(2 * hour); pass(second)
        happen("post3"); pass(second)

        poll(beforeCommit = { happen("post4"); pass(second); poll() })
        assertUploadedOnce("post1", "post2", "post3", "post4")
    }

    /**
     * A step after the poll took its window and before UsageStats answered: UsageStats answers in the new frame for a
     * window computed in the old one, so that read is discarded and the window is read again.
     */
    @Test fun aStepBeforeUsageStatsAnswersDiscardsTheReadAndReadsAgain() {
        accept()
        happen("post1"); pass(minute); poll()
        happen("post2"); pass(minute)
        happen("post3"); pass(minute)

        usageStats.beforeNextQuery = { setWall(2 * hour); pass(second) }
        poll()
        happen("post4"); pass(minute)
        poll()
        assertUploadedOnce("post1", "post2", "post3", "post4")
    }

    /** A step after the poll read UsageStats and before its commit: the read belongs to the old frame. */
    @Test fun aStepDuringAPollIsReadAgainInTheNewFrame() {
        accept()
        happen("post1"); pass(minute); poll()
        happen("post2"); pass(minute)

        poll(beforeCommit = { setWall(2 * hour); pass(second) })
        happen("post3"); pass(minute)
        poll()
        assertUploadedOnce("post1", "post2", "post3")
    }

    /** A step on the first boot after its last poll, then a reboot: elapsed time can no longer place the cursor. */
    @Test fun aStepLateInOneBootStillMovesTheCursorAfterAReboot() {
        happen("pre1"); pass(minute); accept()
        happen("post1"); pass(minute); poll()
        happen("post2"); pass(minute)
        setWall(2 * hour)
        happen("post3"); pass(minute)
        reboot()
        happen("post4"); pass(minute)
        poll()
        assertUploadedOnce("post1", "post2", "post3", "post4")
    }

    /** A reboot, then a step before the first poll of the new boot. */
    @Test fun aStepAfterARebootMovesTheCursorFromTheBootBefore() {
        happen("pre1"); pass(30 * second); accept()
        happen("post1"); pass(minute); poll()
        happen("post2"); pass(minute)
        reboot()
        happen("post3"); pass(minute)
        setWall(-3 * hour)
        happen("post4"); pass(minute)
        poll()
        assertUploadedOnce("post1", "post2", "post3", "post4")
        setWall(2 * hour)
        happen("post5"); pass(minute)
        poll()
        assertUploadedOnce("post1", "post2", "post3", "post4", "post5")
    }

    /** A step the app never saw on TIME_SET (stopped), read at the next poll of the same boot. */
    @Test fun aStepTheAppMissedIsReadAtTheNextPoll() {
        accept()
        happen("post1"); pass(minute); poll()
        receivesTimeSet = false
        happen("post2"); setWall(5 * hour); happen("post3"); pass(minute)
        poll()
        assertUploadedOnce("post1", "post2", "post3")
    }

    /** An ordinary reboot moves nothing: history and cursor stay where they were. */
    @Test fun aRebootAloneReadsTheNewBootOnce() {
        accept()
        happen("post1"); pass(minute); poll()
        happen("post2"); pass(minute)
        reboot()
        happen("post3"); pass(minute)
        poll()
        assertUploadedOnce("post1", "post2", "post3")
    }

    private fun happen(name: String) {
        pass(second)
        usageStats.report(name)
    }

    private fun pass(millis: Long) { real += millis }

    /** The participant sets the clock; StartOnBoot records the step on TIME_SET. */
    private fun setWall(offsetFromReal: Long) {
        userOffset = offsetFromReal
        if (receivesTimeSet) clockFrame.observe()
    }

    /** Elapsed time restarts, UsageStats takes a new reference, StartOnBoot reads the frame on BOOT_COMPLETED. */
    private fun reboot() {
        pass(30 * second)
        boot += 1
        bootedAt = real
        usageStats.reboot()
        pass(20 * second)
        clockFrame.observe()
    }

    private fun accept() { consentReal = real }

    /** The consent boundary on the phone's current wall clock, as ResearchErasureFence.floor converts the server's time. */
    private fun floor(): Long = checkNotNull(consentReal) + userOffset

    /** UsageModuleCollectionDelegate.collectWindow, which re-polls when another poll moved the cursor. */
    private fun poll(beforeCommit: () -> Unit = {}) {
        var hook = beforeCommit
        while (true) {
            try {
                pollOnce(hook)
                return
            } catch (_: UsageCursorMovedException) {
                hook = {}
            }
        }
    }

    private fun pollOnce(beforeCommit: () -> Unit) {
        val frameAtPoll = clockFrame.observe()
        val elapsedAtPoll = elapsed()
        val now = wall()
        val floor = floor()
        if (now <= floor) return
        val checkpoints = DaoUsagePollCheckpointStore(db.usagePollCheckpointDao(), "enrollment:1", floor,
            elapsedAtPoll, boot, null, frameAtPoll, clockFrame::observe)
        val initialStart = checkpoints.readOrRememberStart { floor }
        val module = UsageEventsCollectionModule(usageStats, checkpoints, { initialStart }, wallMillis = ::wall)
        val catalog = UsageOccurrenceIdentity(db.lifecycleStateDao(), "enrollment:1")
        val outcome = module.pollWindow(TreeMap(), CollectionWindow(floor, now)) ?: return
        beforeCommit()
        lateinit var identity: UsageIdentityPoll
        UsageModulePersistence.persist(
            prepareEntries = {
                identity = UsageIdentityPoll(catalog.read(), frameAtPoll, boot, outcome,
                    checkpoints.corroboratesCursor(outcome.previousPollTimestamp, outcome.currentPollTimestamp))
                val events = identity.assign(outcome.events)
                if (events.isEmpty()) emptyList() else buildUsageQueueEntries(events, db.nextQueueWriteTimestamp(now)) { 1L }
            },
            currentPollTimestamp = outcome.currentPollTimestamp,
            sink = UsageEventSink(db.queueEntryData()),
            commitCheckpoint = {
                module.commitCheckpoint(outcome)
                identity.updatedState()?.let(catalog::write)
            },
            transaction = { body -> db.runInTransaction(body) },
        )
    }

    private fun assertUploadedOnce(vararg names: String) {
        val queued = db.queueEntryData().getNextEntries(1_000).flatMap { row ->
            JsonSerializer.deserializeQueueEntry(row.data).filterIsInstance<ExtractedUsageEvent>()
        }.map { it.appPackageName.removePrefix("app.") }
        assertEquals(names.sorted(), queued.sorted())
    }

    private fun usageEvent(name: String, stamp: Long) = ExtractedUsageEvent(
        appPackageName = "app.$name",
        interactionType = "Activity Resumed",
        eventType = 1,
        timestamp = Instant.ofEpochMilli(stamp).atOffset(ZoneOffset.UTC),
        timezone = "America/Santiago",
        user = "",
        applicationLabel = name,
        activityClass = "$name.Main",
    )

    private fun openDatabase() = Room.databaseBuilder(context, ChronicleDb::class.java, databaseName)
        .allowMainThreadQueries().addCallback(UPLOAD_EVIDENCE_CALLBACK).build()
}
