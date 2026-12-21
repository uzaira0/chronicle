package com.openlattice.chronicle.services.usage

import android.app.AppOpsManager
import android.app.Application
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.WorkManagerRule
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.state.CollectionGate
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.collection.state.usageLogReaders
import com.openlattice.chronicle.constants.ANDROID_SYSTEM_PACKAGE
import com.openlattice.chronicle.collection.state.ParticipantDecision
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.CollectionModuleStateEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowUsageStatsManager

/**
 * The usage poll reads Android's usage log while any data type it feeds is on (App Usage, System Events, In-App
 * Sections, Notifications, Settings History for type 5), not only App Usage; each row is kept only by its own type.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class UsageLogReadersTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @After fun tearDown() = onPersistenceWorker {
        ChronicleDb.getInstance(app).close()
        EnrollmentTestStores.db = null
        EnrollmentTestStores.prefs = null
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
    }

    private fun enroll(off: Set<AndroidCollectionSource>) {
        onPersistenceWorker {
            AuditStores.install(app, enrolled = true, off.associateWith { AndroidSourceSetting(enabled = false) })
            // The fixture accepts its eight modules locally; a type the study switched off is off on the phone too.
            val states = ChronicleDb.getInstance(app).collectionModuleStateDao()
            states.upsertAll(off.map { CollectionModuleStateEntity(it.id, serverEnabled = false,
                decision = ParticipantDecision.UNDECIDED.name, decidedAtEpochMillis = null, requiredApplied = false,
                appliedVersion = 7) })
            ResearchPersistenceGate.initialize(app)
        }
        shadowOf(app.getSystemService(AppOpsManager::class.java)).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS,
            app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_ALLOWED)
        shadowOf(app.getSystemService(UserManager::class.java)).setUserUnlocked(true)
    }

    /** An app opened and the screen turned on, after enrollment, then a poll through the production delegate. */
    private fun useAndPoll() {
        val log = shadowOf(app.getSystemService(UsageStatsManager::class.java))
        // The wall clock is the host's (advancing SystemClock does not move it): let real time pass so both rows fall
        // after the enrollment's start and before the poll's end, which is exclusive and read at the poll.
        Thread.sleep(5)
        val at = System.currentTimeMillis()
        log.addEvent(ShadowUsageStatsManager.EventBuilder.buildEvent().setPackage("example.app").setClass("example.app.Main")
            .setEventType(UsageEvents.Event.ACTIVITY_RESUMED).setTimeStamp(at).build())
        log.addEvent(ShadowUsageStatsManager.EventBuilder.buildEvent().setPackage(ANDROID_SYSTEM_PACKAGE)
            .setEventType(UsageEvents.Event.SCREEN_INTERACTIVE).setTimeStamp(at + 1).build())
        Thread.sleep(5)
        onPersistenceWorker { UsageModuleCollectionDelegate(app).execute() }
    }

    /** What the poll saw, for a failure message: each reader's gate and scope after the poll. */
    private fun state(): String = onPersistenceWorker {
        "collects=" + usageLogReaders.associateWith { CollectionGate.collects(app, it) } +
            " scopes=" + ResearchPersistenceGate.usageOwnerScopes(app) + " now=" + System.currentTimeMillis()
    }

    private fun count(table: String): Int = onPersistenceWorker {
        ChronicleDb.getInstance(app).openHelper.readableDatabase.query("SELECT COUNT(*) FROM $table")
            .use { it.moveToFirst(); it.getInt(0) }
    }

    @Test fun withAppUsageOffSystemEventsAndSectionsAreStillReadAndNoAppUsageRowIsKept() {
        enroll(off = setOf(AndroidCollectionSource.USAGE_EVENTS))
        useAndPoll()
        assertEquals(state(), 1, count("system_event_samples"))
        assertEquals(state(), 1, count("in_app_section_samples"))
        assertEquals(0, count("dataQueue"))
    }

    @Test fun withEveryUsageLogTypeOffNothingIsRead() {
        enroll(off = usageLogReaders.toSet())
        useAndPoll()
        assertEquals(0, count("system_event_samples"))
        assertEquals(0, count("in_app_section_samples"))
        assertEquals(0, count("dataQueue"))
    }

    @Test fun withEveryTypeOnEachRowGoesToItsOwnType() {
        enroll(off = emptySet())
        useAndPoll()
        assertEquals(state(), 1, count("system_event_samples"))
        assertEquals(state(), 1, count("in_app_section_samples"))
        assertEquals(state(), 1, count("dataQueue"))
    }
}
