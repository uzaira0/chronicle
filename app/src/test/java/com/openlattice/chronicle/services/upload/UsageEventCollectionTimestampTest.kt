package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.android.ANDROID_USAGE_IDENTITY_VERSION
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.models.ExtractedUsageEvent
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.OffsetDateTime
import java.util.UUID

class UsageEventCollectionTimestampTest {

    @Test
    fun uploadCarriesOnlyTheFrameworkEventTime() {
        val eventTime = OffsetDateTime.parse("2026-07-15T08:00:00Z")
        val extracted = ExtractedUsageEvent(
            appPackageName = "com.example.app",
            interactionType = "Move to Foreground",
            eventType = 1,
            timestamp = eventTime,
            timezone = "America/Chicago",
            timezoneProvenance = "observed_change_log",
            user = "participant",
            applicationLabel = "Example",
            activityClass = "com.example.MainActivity",
            clientEventId = UUID.randomUUID(),
            usageIdentityVersion = ANDROID_USAGE_IDENTITY_VERSION,
            uncertainReread = true,
        )

        val uploaded = mapUsageSamplesForUpload(listOf(extracted)).single() as ChronicleUsageEvent

        assertEquals(eventTime, uploaded.timestamp)
        // One clock: no phone queue-write time travels beside the event time.
        assertEquals(setOf("appPackageName", "interactionType", "eventType", "timestamp",
            "timezone", "user", "applicationLabel", "activityClass", "clientEventId", "usageIdentityVersion",
            "uncertainReread", "timezoneProvenance"),
            ChronicleUsageEvent::class.java.declaredFields.map { it.name }.filterNot { it.startsWith("$") }.toSet())
        assertEquals(extracted.eventType, uploaded.eventType)
        assertEquals(extracted.activityClass, uploaded.activityClass)
        assertEquals(extracted.clientEventId, uploaded.clientEventId)
        assertEquals(extracted.usageIdentityVersion, uploaded.usageIdentityVersion)
        assertEquals(extracted.uncertainReread, uploaded.uncertainReread)
        assertEquals(extracted.timezoneProvenance, uploaded.timezoneProvenance)
    }
}
