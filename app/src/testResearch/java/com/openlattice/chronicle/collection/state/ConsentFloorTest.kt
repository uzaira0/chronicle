package com.openlattice.chronicle.collection.state

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.provider.Settings
import android.os.SystemClock
import com.openlattice.chronicle.base.OK
import com.openlattice.chronicle.collection.ConsentTrigger
import com.openlattice.chronicle.collection.CollectionModuleId
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.usage.collectUsage
import com.openlattice.chronicle.storage.CollectionModuleStateEntity
import com.openlattice.chronicle.time.ServerClock
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowUsageStatsManager

/**
 * User ruling 2026-12-02: no data from before the participant's consent is collected, on the first enrollment as on
 * every later acceptance. A test tablet uploaded 149 usage events from the 6.5 minutes before its consent, because the
 * first usage read started 15 minutes before the first poll and the enrollment review left the floor at 0.
 */
@Config(sdk = [28])
class ConsentFloorTest : ResearchErasureTestFixture() {
    private val minute = TimeUnit.MINUTES.toMillis(1)

    @Before fun firstEnrollmentAwaitsItsDecisions() {
        shadowOf(context.getSystemService(AppOpsManager::class.java)).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS,
            context.applicationInfo.uid, context.packageName, AppOpsManager.MODE_ALLOWED)
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 3)
        stopOnPersistenceWorker {
            db.collectionModuleStateDao().upsertAll(CollectionStateMachine.ACK_GATED_MODULES.map {
                CollectionModuleStateEntity(it.id, true, ParticipantDecision.UNDECIDED.name, 0, false, 1)
            })
            assertTrue(fence.installEnrollment(owner))
        }
    }

    private fun acceptAtEnrollment(modules: Set<CollectionModuleId>) =
        withStudyApi { method -> check(method == "reportCollectionAck"); OK() }.use {
            onPersistenceWorker { coordinator.applyDecisions(modules, emptySet(), ConsentTrigger.ENROLLMENT) }
        }

    private fun foreground(at: Long, activityClass: String) =
        shadowOf(context.getSystemService(UsageStatsManager::class.java)).addEvent(ShadowUsageStatsManager.EventBuilder
            .buildEvent().setPackage("example.app").setClass(activityClass).setTimeStamp(at)
            .setEventType(UsageEvents.Event.ACTIVITY_RESUMED).build())

    private fun queuedActivityClasses() = db.queueEntryData().getNextEntries(100).flatMap {
        JsonSerializer.deserializeQueueEntry(it.data)
    }.map { (it as ExtractedUsageEvent).activityClass }

    @Test fun theFirstUsageReadAfterEnrollmentStartsAtTheAcceptance() {
        val acceptedAt = System.currentTimeMillis()
        foreground(acceptedAt - 6 * minute - 30_000, "BeforeConsent")
        acceptAtEnrollment(setOf(CollectionModuleId.USAGE_EVENTS, CollectionModuleId.IN_APP_ACTIVITY_CLASS))
        Thread.sleep(5)
        foreground(System.currentTimeMillis(), "AfterConsent")
        Thread.sleep(5)

        assertTrue(onPersistenceWorker { collectUsage(context) })

        assertEquals(listOf("AfterConsent"), queuedActivityClasses())
    }

    @Test fun everyConsentGatedModuleOpensAtItsEnrollmentAcceptance() {
        val modules = CollectionStateMachine.ACK_GATED_MODULES.filter { it.active }.toSet()
        val before = System.currentTimeMillis()
        acceptAtEnrollment(modules)
        val after = System.currentTimeMillis()
        modules.forEach { module ->
            val floor = checkNotNull(ResearchPersistenceGate.observationScope(context, module)) { "$module scope" }.floorMillis
            assertTrue("$module floor $floor is the acceptance", floor in before..after)
        }
    }

    /**
     * deni's clock rule: the synced clock decides the consent boundary. Placed on the server's clock, it stays at the
     * moment of consent when the phone's clock turns out to be an hour off afterwards.
     */
    @Test fun theBoundaryIsTheServersTimeAtConsentAndMovesWithAMeasuredClockChange() {
        val clock = ServerClock.of(context)
        val measuredAt = SystemClock.elapsedRealtime()
        clock.measure(Instant.ofEpochMilli(System.currentTimeMillis() + minute), measuredAt, measuredAt)
        val acceptedAt = System.currentTimeMillis()
        acceptAtEnrollment(setOf(CollectionModuleId.USAGE_EVENTS))
        assertNear(acceptedAt, fence.floor(CollectionModuleId.USAGE_EVENTS))

        // The next poll finds the phone an hour behind the server: the same server instant is an hour earlier here.
        val again = SystemClock.elapsedRealtime()
        clock.measure(Instant.ofEpochMilli(System.currentTimeMillis() + 61 * minute), again, again)
        assertNear(acceptedAt - 60 * minute, fence.floor(CollectionModuleId.USAGE_EVENTS))
    }

    @Test fun anAcceptanceBeforeTheFirstMeasurementIsPlacedOnTheServersClockByTheNextPoll() {
        val acceptedAt = System.currentTimeMillis()
        acceptAtEnrollment(setOf(CollectionModuleId.USAGE_EVENTS))
        assertNear(acceptedAt, fence.floor(CollectionModuleId.USAGE_EVENTS))

        // The first status poll of this boot: the server is ten minutes ahead of the phone.
        val polledAt = SystemClock.elapsedRealtime()
        ServerClock.of(context).measure(Instant.ofEpochMilli(System.currentTimeMillis() + 10 * minute), polledAt, polledAt)
        stopOnPersistenceWorker { fence.resolveConsentBoundaries() }
        assertNear(acceptedAt, fence.floor(CollectionModuleId.USAGE_EVENTS))

        // A later clock correction now moves the boundary with the phone.
        val corrected = SystemClock.elapsedRealtime()
        ServerClock.of(context).measure(Instant.ofEpochMilli(System.currentTimeMillis() + 70 * minute), corrected, corrected)
        assertNear(acceptedAt - 60 * minute, fence.floor(CollectionModuleId.USAGE_EVENTS))
    }

    /** Robolectric holds elapsed time still while the wall clock runs, so the two disagree by the test's own runtime. */
    private fun assertNear(expected: Long, actual: Long) =
        assertTrue("expected about $expected, was $actual", abs(expected - actual) < 5_000)
}
