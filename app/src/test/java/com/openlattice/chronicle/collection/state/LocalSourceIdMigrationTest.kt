package com.openlattice.chronicle.collection.state

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.activity.ACTIVITY_REGISTRATION_PREFS
import com.openlattice.chronicle.collection.device.ExpansionPullSchedule
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A phone updated from a build that stored the pre-source module ids keeps its consent floors, generations, pending
 * erasures, stopped intervals, pull schedule and capture status under the new source ids. A floor left under
 * `usage_events` would read as 0 under `android_usage_events` and admit usage events captured before consent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LocalSourceIdMigrationTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private fun prefs(name: String) = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    @Before fun freshProcess() = LocalSourceIdMigration.resetForTest()
    @After fun forget() = LocalSourceIdMigration.resetForTest()

    @Test fun consentFloorsAndGenerationsCarryOverToTheSourceIds() {
        prefs("research_erasure_fence").edit()
            .putLong("floor:usage_events", 1_700_000_000_000L)
            .putLong("generation:usage_events", 3L)
            .putLong("accepted_generation:usage_events", 3L)
            .putLong("consent_elapsed:battery_telemetry", 42L)
            .putInt("consent_boot:battery_telemetry", 7)
            .putLong("floor:battery_telemetry", 1_700_000_100_000L)
            .putLong("generation:sleep", 1L)
            .putLong("settings_generation", 9L)
            .commit()

        val fence = ResearchErasureFence(context)

        assertEquals(1_700_000_000_000L, fence.floor(AndroidCollectionSource.USAGE_EVENTS))
        assertEquals(3L, fence.generation(AndroidCollectionSource.USAGE_EVENTS))
        assertEquals(1_700_000_100_000L, fence.floor(AndroidCollectionSource.BATTERY))
        assertEquals(1L, fence.generation(AndroidCollectionSource.SLEEP_SEGMENTS))
        val stored = prefs("research_erasure_fence").all
        assertEquals(3L, stored["accepted_generation:android_usage_events"])
        assertEquals(42L, stored["consent_elapsed:android_battery"])
        assertEquals(7, stored["consent_boot:android_battery"])
        assertEquals(9L, stored["settings_generation"])
        assertTrue("no retired key is left: ${stored.keys}", stored.keys.none {
            it.endsWith(":usage_events") || it.endsWith(":battery_telemetry") || it.endsWith(":sleep")
        })
    }

    @Test fun pendingErasuresAndStoppedIntervalsCarryOver() {
        val savedState = JSONObject()
            .put("moduleId", "battery_telemetry").put("serverEnabled", true).put("decision", "DECLINED")
            .put("decidedAtEpochMillis", 5L).put("requiredApplied", false).put("appliedVersion", 4)
        prefs("research_erasure_fence").edit()
            .putStringSet("pending", setOf("battery_telemetry", "gaze_tracking"))
            .putString("pending_owner:battery_telemetry", "owner")
            .putString("pending_state:battery_telemetry", savedState.toString())
            .putStringSet("collecting", setOf("usage_events", "in_app_activity_class"))
            .putLong("stopped_at:upload_telemetry", 11L)
            .putLong("stopped_elapsed:upload_telemetry", 12L)
            // Android 96 records the clock frame an open stop began in (UsageClockFrameTracker) beside it.
            .putString("stopped_at:upload_telemetry:frame", "7:-3600000")
            .putString("stops:usage_events", "1-2")
            .putLong("floor:gaze_tracking", 99L)
            .commit()

        val fence = ResearchErasureFence(context)

        assertEquals(setOf(AndroidCollectionSource.BATTERY), fence.pending())
        assertEquals("owner", fence.pendingOwner(AndroidCollectionSource.BATTERY))
        assertEquals(AndroidCollectionSource.BATTERY, fence.pendingState(AndroidCollectionSource.BATTERY)?.moduleId)
        val stored = prefs("research_erasure_fence").all
        assertEquals(setOf("android_usage_events", "android_usage_events_activity_class"), stored["collecting"])
        assertEquals(11L, stored["stopped_at:android_upload_diagnostics"])
        assertEquals(12L, stored["stopped_elapsed:android_upload_diagnostics"])
        assertEquals("7:-3600000", stored["stopped_at:android_upload_diagnostics:frame"])
        assertFalse(stored.containsKey("stopped_at:upload_telemetry:frame"))
        assertEquals("1-2", stored["stops:android_usage_events"])
        assertFalse("a dropped id's state is removed", stored.containsKey("floor:gaze_tracking"))
    }

    @Test fun aValueAlreadyUnderTheSourceIdWins() {
        prefs("research_erasure_fence").edit()
            .putLong("floor:usage_events", 1L)
            .putLong("floor:android_usage_events", 2L)
            .commit()

        assertEquals(2L, ResearchErasureFence(context).floor(AndroidCollectionSource.USAGE_EVENTS))
        assertFalse(prefs("research_erasure_fence").contains("floor:usage_events"))
    }

    @Test fun pullScheduleCaptureStatusAndAppliedModulesCarryOver() {
        prefs("expansion_pull_schedule").edit()
            .putLong("interval_battery_telemetry", 1_800L)
            .putLong("lastrun_battery_telemetry", 1_700_000_000_000L)
            .putLong("interval_connectivity_state", 3_600L)
            .commit()
        prefs("capture_registration_status").edit().putString("sleep", "enrollment").commit()
        prefs("capture_registration_episode_activity_recognition").edit().putLong("episode", 5L).commit()
        prefs("applied_operational_modules").edit()
            .putStringSet("enrollment", setOf("upload_telemetry", "sensor_availability"))
            .commit()

        ExpansionPullSchedule(context)

        val schedule = prefs("expansion_pull_schedule").all
        assertEquals(mapOf("interval_android_battery" to 1_800L, "lastrun_android_battery" to 1_700_000_000_000L,
            "interval_android_connectivity" to 3_600L), schedule)
        assertEquals(mapOf("android_sleep_segments" to "enrollment"), prefs("capture_registration_status").all)
        assertEquals(mapOf("episode" to 5L), prefs("capture_registration_episode_android_activity_recognition").all)
        assertTrue(prefs("capture_registration_episode_activity_recognition").all.isEmpty())
        // Sensor Availability is no longer a data type, so its old id is dropped rather than renamed.
        assertEquals(setOf("android_upload_diagnostics"),
            prefs("applied_operational_modules").getStringSet("enrollment", null))
    }

    @Test fun aRegistrationStoredUnderTheOldIdIsForgottenSoItRegistersAgain() {
        prefs(ACTIVITY_REGISTRATION_PREFS).edit()
            .putString("sleep", "scope:1")
            .putString("activity_recognition", "scope:1")
            .putString("android_sleep_segments", "scope:2")
            .commit()

        LocalSourceIdMigration.ensure(context)

        assertEquals(mapOf("android_sleep_segments" to "scope:2"), prefs(ACTIVITY_REGISTRATION_PREFS).all)
    }

    @Test fun itRunsOncePerInstall() {
        prefs("research_erasure_fence").edit().putLong("floor:usage_events", 1L).commit()
        LocalSourceIdMigration.ensure(context)
        // Written after the migration ran (no build writes an old id any more): left alone, even in a new process.
        prefs("research_erasure_fence").edit().putLong("floor:battery_telemetry", 2L).commit()
        LocalSourceIdMigration.resetForTest()

        LocalSourceIdMigration.ensure(context)

        assertEquals(1L, prefs("research_erasure_fence").getLong("floor:android_usage_events", 0L))
        assertEquals(2L, prefs("research_erasure_fence").getLong("floor:battery_telemetry", 0L))
        assertNull(prefs("research_erasure_fence").all["floor:android_battery"])
    }
}
