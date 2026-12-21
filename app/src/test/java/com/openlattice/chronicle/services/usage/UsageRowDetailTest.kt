package com.openlattice.chronicle.services.usage

import android.app.AppOpsManager
import android.app.Application
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.res.Configuration
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.sensors.UsageEventsChronicleSensor
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.upload.mapUsageSamplesForUpload
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowUsageStatsManager

/** The standby bucket on type 11 rows and the changed configuration fields on type 5 rows (19 Dec). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UsageRowDetailTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val minute = TimeUnit.MINUTES.toMillis(1)
    private val t0 = System.currentTimeMillis() - 60 * minute

    @Before fun setUp() {
        EnrollmentTestStores.prefs = app.getSharedPreferences("usage-row-detail-test", Context.MODE_PRIVATE)
        shadowOf(app.getSystemService(AppOpsManager::class.java)).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS,
            app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_ALLOWED)
        shadowOf(app.getSystemService(UserManager::class.java)).setUserUnlocked(true)
    }

    @After fun tearDown() { EnrollmentTestStores.prefs = null }

    private fun add(builder: ShadowUsageStatsManager.EventBuilder) =
        shadowOf(app.getSystemService(UsageStatsManager::class.java)).addEvent(builder.setPackage("example.app").build())

    private fun poll(): Map<Int, ExtractedUsageEvent> = UsageEventsChronicleSensor(app).poll(t0, t0 + 10 * minute, TreeMap())!!
        .filterIsInstance<ExtractedUsageEvent>().associateBy { it.eventType }

    @Test fun eachRowCarriesOnlyItsOwnTypesDetail() {
        add(ShadowUsageStatsManager.EventBuilder.buildEvent().setEventType(UsageEvents.Event.STANDBY_BUCKET_CHANGED)
            .setAppStandbyBucket(UsageStatsManager.STANDBY_BUCKET_RARE).setTimeStamp(t0 + minute))
        // Android stores a configuration change as the delta from the previous one: only the rotation moved here.
        add(ShadowUsageStatsManager.EventBuilder.buildEvent().setEventType(UsageEvents.Event.CONFIGURATION_CHANGE)
            .setConfiguration(Configuration().apply { orientation = Configuration.ORIENTATION_LANDSCAPE })
            .setTimeStamp(t0 + 2 * minute))
        add(ShadowUsageStatsManager.EventBuilder.buildEvent().setEventType(UsageEvents.Event.ACTIVITY_RESUMED)
            .setClass("Main").setTimeStamp(t0 + 3 * minute))

        val rows = poll()
        assertEquals(UsageStatsManager.STANDBY_BUCKET_RARE, rows.getValue(UsageEvents.Event.STANDBY_BUCKET_CHANGED).standbyBucket)
        assertNull(rows.getValue(UsageEvents.Event.STANDBY_BUCKET_CHANGED).configurationChanges)
        assertEquals(listOf("orientation"), rows.getValue(UsageEvents.Event.CONFIGURATION_CHANGE).configurationChanges)
        assertNull(rows.getValue(UsageEvents.Event.CONFIGURATION_CHANGE).standbyBucket)
        assertNull(rows.getValue(UsageEvents.Event.ACTIVITY_RESUMED).standbyBucket)
        assertNull(rows.getValue(UsageEvents.Event.ACTIVITY_RESUMED).configurationChanges)
    }

    /** The queue stores rows as JSON; the new fields survive it, and the upload stays the current wire event until the contract adds them. */
    @Test fun theFieldsSurviveTheQueueAndLeaveTheWireEventAsItIs() {
        add(ShadowUsageStatsManager.EventBuilder.buildEvent().setEventType(UsageEvents.Event.CONFIGURATION_CHANGE)
            .setConfiguration(Configuration().apply { densityDpi = 420; screenWidthDp = 400 })
            .setTimeStamp(t0 + minute))
        val row = poll().getValue(UsageEvents.Event.CONFIGURATION_CHANGE)
        assertEquals(listOf("screenSize", "densityDpi"), row.configurationChanges)
        val stored = JsonSerializer.deserializeQueueEntry(JsonSerializer.serializeQueueEntry(listOf(row))).single()
        assertEquals(row, stored)
        val wire = mapUsageSamplesForUpload(listOf(stored)).single() as ChronicleUsageEvent
        assertEquals(row.clientEventId, wire.clientEventId)
    }
}
