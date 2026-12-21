package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.android.fromInteractionType
import com.openlattice.chronicle.services.lifecycle.admittedSnapshot
import com.openlattice.chronicle.collection.core.ObservationScope

import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.constants.ANDROID_SYSTEM_PACKAGE
import com.openlattice.chronicle.constants.INTERACTION_BATTERY_LOW
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.services.lifecycle.INTERACTION_NETWORK_CONNECTED
import java.time.OffsetDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

class SharedUsagePolicyEraserTest {
    private fun event(pkg: String, interaction: String, activity: String? = null) = ExtractedUsageEvent(eventType = fromInteractionType(interaction),
        appPackageName = pkg, interactionType = interaction,
        timestamp = OffsetDateTime.parse("2026-01-01T00:00:00Z"), timezone = "UTC",
        user = "", applicationLabel = pkg, activityClass = activity,
    )

    @Test fun optionalUsageRowsRequireTheSameScopeAtCaptureAndErasure() {
        val scope = ObservationScope("owner:1", 10, listOf(20L..30L))
        val groups = mapOf(
            AndroidCollectionSource.DEVICE_LIFECYCLE to listOf(15, 16, 17, 18, 26, 27, 28, 29),
            AndroidCollectionSource.DEVICE_SETTINGS to listOf(5),
            AndroidCollectionSource.NOTIFICATIONS to listOf(10, 12),
        )
        for ((module, types) in groups) for (type in types) {
            val scopes = mapOf(module to scope)
            assertEquals(false, admitsUsageEvent(type, 9, scopes))
            assertEquals(true, admitsUsageEvent(type, 10, scopes))
            assertEquals(false, admitsUsageEvent(type, 20, scopes))
            assertEquals(false, admitsUsageEvent(type, 10, (groups.keys - module).associateWith { scope }))
            // A queued usage-log row is App Usage's (under Original Chronicle these types are App Usage rows): erasing
            // the type that owns it outside Original Chronicle keeps it, erasing App Usage removes it.
            val row = event("example.app", "Unknown importance: $type")
            assertEquals(row, eraseSharedUsageEvent(module, row))
            assertEquals(null, eraseSharedUsageEvent(AndroidCollectionSource.USAGE_EVENTS, row))
        }
    }

    /** App Usage owns its types whatever else the study collects; an unknown type is never stored (contract 19 Dec). */
    @Test fun appUsageTypesAreAlwaysAdmittedAndUnknownTypesNever() {
        val none = emptyMap<AndroidCollectionSource, com.openlattice.chronicle.collection.core.ObservationScope?>()
        for (type in listOf(0, 1, 2, 3, 4, 6, 7, 8, 9, 11, 13, 14, 19, 20, 21, 22, 23, 24, 25, 30, 31)) {
            assertEquals("type $type", true, admitsUsageEvent(type, 10, none))
            assertEquals(null, eraseSharedUsageEvent(AndroidCollectionSource.USAGE_EVENTS, event("example.app", "Unknown importance: $type")))
        }
        for (type in listOf(32, 999)) assertEquals("type $type", false, admitsUsageEvent(type, 10, none))
    }

    @Test fun snapshotsFollowOnlyTheirOwnerAtCaptureAndErasure() {
        val state = AndroidCollectionSource.DEVICE_LIFECYCLE
        val groups = mapOf(
            AndroidCollectionSource.BATTERY to listOf(0x10001, 0x10002, 0x10003, 0x10004),
            AndroidCollectionSource.CONNECTIVITY to listOf(0x10020, 0x10021),
            AndroidCollectionSource.DEVICE_SETTINGS to listOf(0x10010, 0x10011),
            state to listOf(0x10030),
        )
        for ((source, types) in groups) for (type in types) {
            val row = event(ANDROID_SYSTEM_PACKAGE, "Unknown importance: $type", "sample")
            val at = row.timestamp.toInstant().toEpochMilli()
            val scope = ObservationScope("owner:1", at)
            assertEquals(true, row.admittedSnapshot(source, scope))
            assertEquals(false, row.admittedSnapshot(source, null))
            assertEquals(false, row.admittedSnapshot(source, scope.copy(floorMillis = at + 1)))
            assertEquals(false, row.admittedSnapshot(source, scope.copy(suspended = listOf(at..at))))
            assertEquals(null, eraseSharedUsageEvent(source, row))
            for (other in groups.keys - source) {
                assertEquals(false, row.admittedSnapshot(other, scope))
                assertEquals(row, eraseSharedUsageEvent(other, row))
            }
        }
    }

    @Test fun disablingUsagePreservesSupplementalLifecycle() {
        assertEquals(SharedUsageDisposition.KEEP,
            sharedUsageDisposition(AndroidCollectionSource.USAGE_EVENTS,
                event(ANDROID_SYSTEM_PACKAGE, INTERACTION_BATTERY_LOW)))
        assertEquals(SharedUsageDisposition.KEEP,
            sharedUsageDisposition(AndroidCollectionSource.USAGE_EVENTS,
                event(ANDROID_SYSTEM_PACKAGE, INTERACTION_NETWORK_CONNECTED)))
        assertEquals(SharedUsageDisposition.ERASE,
            sharedUsageDisposition(AndroidCollectionSource.USAGE_EVENTS,
                event("app.example", "Activity Resumed")))
    }

    @Test fun eachDecisionErasesOnlyTheRowsItsTypeOwns() {
        val usage = event("app.example", "Activity Resumed", "MainActivity")
        assertEquals(SharedUsageDisposition.KEEP,
            sharedUsageDisposition(AndroidCollectionSource.DEVICE_LIFECYCLE, usage))
        // In-App Sections rows are stored in their own queue; the App Usage row carries no section name to redact.
        assertEquals(SharedUsageDisposition.KEEP,
            sharedUsageDisposition(AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS, usage))
    }
}
