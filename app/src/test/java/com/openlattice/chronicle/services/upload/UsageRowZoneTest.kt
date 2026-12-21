package com.openlattice.chronicle.services.upload

import android.app.AppOpsManager
import android.app.Application
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.android.ChronicleSample
import com.openlattice.chronicle.collection.lifecycle.LifecycleEventMapper
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.sensors.UsageEventsChronicleSensor
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.usage.buildUsageQueueEntries
import com.openlattice.chronicle.time.CaptureZones
import java.time.ZoneId
import java.util.TimeZone
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowUsageStatsManager

/** The device zone every row in this file is expected to carry; it is not the zone of the machine running the test. */
internal const val USAGE_ROW_TEST_ZONE = "America/Santiago"

/**
 * One usage row of each kind, in this order, as the production code makes them with the device in
 * [USAGE_ROW_TEST_ZONE]: a row read from Android's usage log from before the app started watching zone changes, a row
 * read from the log after it, and a row the app records itself (a lifecycle event).
 */
internal fun usageRowsOfEachKind(app: Application): List<ExtractedUsageEvent> {
    shadowOf(app.getSystemService(AppOpsManager::class.java)).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS,
        app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_ALLOWED)
    shadowOf(app.getSystemService(UserManager::class.java)).setUserUnlocked(true)
    val log = shadowOf(app.getSystemService(UsageStatsManager::class.java))
    fun logged(at: Long, activity: String) = log.addEvent(ShadowUsageStatsManager.EventBuilder.buildEvent()
        .setPackage("cl.banco.app").setClass(activity).setEventType(UsageEvents.Event.ACTIVITY_RESUMED).setTimeStamp(at).build())
    val device = TimeZone.getDefault()
    try {
        TimeZone.setDefault(TimeZone.getTimeZone(USAGE_ROW_TEST_ZONE))
        val before = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1)
        logged(before, "cl.banco.app.BeforeTheAppWatched")
        CaptureZones.start()
        val after = System.currentTimeMillis()
        logged(after, "cl.banco.app.WhileTheAppWatched")
        val read = checkNotNull(UsageEventsChronicleSensor(app).poll(before - 1, after + 1, TreeMap()))
            .filterIsInstance<ExtractedUsageEvent>()
        check(read.map { it.activityClass } == listOf("cl.banco.app.BeforeTheAppWatched", "cl.banco.app.WhileTheAppWatched"))
        return read + LifecycleEventMapper.buildEvent("battery:high:charging", "Battery Charging", after)
    } finally {
        TimeZone.setDefault(device)
    }
}

/**
 * Every usage row leaves the phone with the device's time zone. Builds 88 to 92 sent an empty zone on every row read
 * from Android's usage log, and the preprocessing app reads an empty zone as UTC. The rows go through the same steps
 * as an upload: the sensor or the lifecycle mapper, the queue's stored form, the upload mapper and the encoder that
 * writes the request body.
 */
@RunWith(RobolectricTestRunner::class)
class UsageRowZoneTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Before fun setUp() {
        EnrollmentTestStores.prefs = app.getSharedPreferences("usage-row-zone-test", Context.MODE_PRIVATE)
    }

    @After fun tearDown() { EnrollmentTestStores.prefs = null }

    @Test fun everyUsageRowIsUploadedWithTheDeviceTimeZoneAndHowItWasLearned() {
        val queued = buildUsageQueueEntries(usageRowsOfEachKind(app), 1L) { 1L }
            .flatMap { JsonSerializer.deserializeQueueEntry(it.data) }
        val body = checkNotNull(CollectedUploadBody.encode(mapUsageSamplesForUpload(queued), ChronicleSample::class.java))
        val wire = (ChronicleJson.moshi.adapter(Any::class.java).fromJson(uploadedBodyBytes(body).decodeToString()) as List<*>)
            .map { it as Map<*, *> }

        assertEquals(listOf("cl.banco.app", "cl.banco.app"), wire.take(2).map { it["appPackageName"] })
        assertEquals("Battery Charging", wire[2]["interactionType"])
        // The section name is In-App Sections' own row (contract 19 Dec); the App Usage row carries none.
        assertTrue("$wire", wire.none { it["activityClass"] != null })
        wire.forEach { row ->
            val zone = row["timezone"] as String
            assertTrue("a usage row must name its time zone: $row", zone.isNotBlank())
            assertEquals(USAGE_ROW_TEST_ZONE, ZoneId.of(zone).id)
        }
        // A row read from the usage log says how its zone was learned. The log does not record zones, so a row from
        // before the app watched zone changes can only carry the zone the device reported when the log was read.
        val (before, after, recorded) = wire.map { it["timezoneProvenance"] }
        assertEquals("reported_at_read", before)
        assertTrue("$after", after == "observed_change_log" || after == "reported_at_read")
        // A row the app records itself is stamped with the device zone at that moment and carries no provenance; the
        // server files a zone without provenance as reported_at_read.
        assertEquals(null, recorded)
    }
}
