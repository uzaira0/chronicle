package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.android.ChronicleUsageEventType
import com.openlattice.chronicle.android.usageInteractionType
import com.openlattice.chronicle.api.deviceModelHeaderValue
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.core.ObservationScope
import com.openlattice.chronicle.collection.BatteryChargingState
import com.openlattice.chronicle.collection.BatteryHealth
import com.openlattice.chronicle.collection.BatteryPlugType
import com.openlattice.chronicle.collection.NetworkTransport
import com.openlattice.chronicle.collection.battery.BatteryReading
import com.openlattice.chronicle.collection.device.ConnectivityStateReading
import com.openlattice.chronicle.constants.ANDROID_SYSTEM_PACKAGE
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.services.lifecycle.LifecycleReadings
import com.openlattice.chronicle.services.lifecycle.lifecycleRows
import com.openlattice.chronicle.services.upload.CollectedUploadBody
import com.openlattice.chronicle.services.upload.decodedUploadBody
import com.openlattice.chronicle.services.upload.toAndroidInAppSection
import com.openlattice.chronicle.services.upload.toAndroidNotificationEntry
import com.openlattice.chronicle.services.upload.toAndroidSharedDeviceUseAnswer
import com.openlattice.chronicle.services.upload.toAndroidSystemEvent
import com.openlattice.chronicle.storage.SharedDeviceUseSampleEntry
import com.openlattice.chronicle.study.SharedDeviceUseAnswer
import java.time.OffsetDateTime
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Contract 19 Dec, sections 2 and 3: each usage-log row and each change row goes to the one data type that owns it. */
class SeparatedTypeRoutingTest {
    private val at = OffsetDateTime.parse("2026-12-19T12:00:00Z")

    private fun row(type: Int, pkg: String = "app.example", activity: String? = null, id: UUID? = UUID.randomUUID(),
                    changes: List<String>? = null) = ExtractedUsageEvent(
        appPackageName = pkg, interactionType = usageInteractionType(type), eventType = type, timestamp = at,
        timezone = "UTC", user = "Study Participant", applicationLabel = pkg, activityClass = activity,
        clientEventId = id, standbyBucket = 10, configurationChanges = changes,
    )

    @Test fun eachUsageLogTypeGoesToItsOwnerOnly() {
        val all = { _: AndroidCollectionSource, _: Long -> true }
        val routed = routeUsageRows(listOf(
            row(1, activity = "app.example.Main"), row(7), row(15, ANDROID_SYSTEM_PACKAGE), row(26, ANDROID_SYSTEM_PACKAGE),
            row(5, ANDROID_SYSTEM_PACKAGE, changes = listOf("orientation", "screenSize")), row(10), row(12), row(999),
        ), admits = all)
        assertEquals(listOf(1, 7), routed.appUsage.map { it.eventType })
        assertEquals(listOf(15, 26), routed.systemEvents.map { it.eventType })
        assertEquals(listOf("orientation,screenSize"), routed.settings.map { it.configurationChanges })
        assertEquals(listOf("CONFIGURATION_CHANGE"), routed.settings.map { it.trigger })
        assertEquals(listOf(10, 12), routed.notifications.map { it.eventType })
        assertEquals(listOf("app.example.Main"), routed.inAppSections.map { it.activityClass })
        // The In-App Sections row joins its App Usage row by clientEventId.
        assertEquals(routed.appUsage.first().clientEventId.toString(), routed.inAppSections.single().id)
    }

    @Test fun appUsageRowsCarryNoAnswerNoActivityClassAndTheBucketOnlyOnType11() {
        val routed = routeUsageRows(listOf(row(1, activity = "app.example.Main"), row(11), row(19, activity = "app.example.Sync")),
            admits = { _, _ -> true })
        assertTrue(routed.appUsage.all { it.user == "" })
        assertEquals(listOf(null, null, "app.example.Sync"), routed.appUsage.map { it.activityClass })
        assertEquals(listOf(null, 10, null), routed.appUsage.map { it.standbyBucket })
    }

    @Test fun anOwnerThatDoesNotAdmitTheTimeGetsNoRowAndAppUsageIsKept() {
        val onlyAppUsage = { source: AndroidCollectionSource, _: Long -> source == AndroidCollectionSource.USAGE_EVENTS }
        val routed = routeUsageRows(listOf(row(1, activity = "app.example.Main"), row(15, ANDROID_SYSTEM_PACKAGE), row(10),
            row(5, ANDROID_SYSTEM_PACKAGE, changes = listOf("locales"))), admits = onlyAppUsage)
        assertEquals(listOf(1), routed.appUsage.map { it.eventType })
        assertTrue(routed.inAppSections.isEmpty() && routed.systemEvents.isEmpty() && routed.notifications.isEmpty() &&
            routed.settings.isEmpty())
    }

    @Test fun withAppUsageNotAdmittedTheOtherTypesStillGetTheirRows() {
        val notAppUsage = { source: AndroidCollectionSource, _: Long -> source != AndroidCollectionSource.USAGE_EVENTS }
        val routed = routeUsageRows(listOf(row(1, activity = "app.example.Main"), row(15, ANDROID_SYSTEM_PACKAGE), row(10)),
            admits = notAppUsage)
        assertTrue(routed.appUsage.isEmpty())
        assertEquals(listOf("app.example.Main"), routed.inAppSections.map { it.activityClass })
        assertEquals(listOf(15), routed.systemEvents.map { it.eventType })
        assertEquals(listOf(10), routed.notifications.map { it.eventType })
    }

    /** The poll's scope admits a time when any reader does: the earliest floor, suspended only where all refuse. */
    @Test fun theReaderScopeAdmitsWhatAnyReaderAdmits() {
        val appUsage = ObservationScope("k", 100, listOf(200L..299L))
        val systemEvents = ObservationScope("other", 150, listOf(250L..399L))
        val reader = checkNotNull(readerScope("k", listOf(appUsage, systemEvents)))
        assertEquals("k", reader.key)
        assertEquals(100, reader.floorMillis)
        assertEquals(listOf(true, false, true, true, false, true),
            listOf(120L, 99L, 220L, 320L, 260L, 400L).map(reader::admits))
        assertEquals(null, readerScope("k", emptyList()))
    }

    /**
     * Original Chronicle (contract section 3): every usage-log type 0-31 is an App Usage row, with no service class and
     * no standby bucket; no other type gets a row from the read, whatever it admits; an unknown type is still dropped.
     */
    @Test fun underOriginalChronicleEveryUsageLogTypeIsAnAppUsageRow() {
        val types = (0..31).toList()
        val routed = routeUsageRows(types.map { row(it, activity = "app.example.Main", changes = listOf("locales")) } + row(999),
            originalChronicle = true, admits = { _, _ -> true })
        assertEquals(types, routed.appUsage.map { it.eventType })
        assertTrue(routed.appUsage.all { it.activityClass == null && it.standbyBucket == null && it.user == "" })
        assertTrue(routed.appUsage.all { it.configurationChanges == null })
        assertTrue(routed.systemEvents.isEmpty() && routed.settings.isEmpty() && routed.notifications.isEmpty())
        // In-App Sections is a type new since previous Chronicle, off in the study's sources: it admits nothing.
        val noSections = routeUsageRows(types.map { row(it, activity = "app.example.Main") }, originalChronicle = true,
            admits = { source, _ -> source != AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS })
        assertTrue(noSections.inAppSections.isEmpty())
        assertEquals(types, noSections.appUsage.map { it.eventType })
        // The usage sink's admission follows the same switch.
        for (type in types) assertTrue("type $type", admitsUsageEvent(type, 0, emptyMap(), originalChronicle = true))
        assertEquals(false, admitsUsageEvent(999, 0, emptyMap(), originalChronicle = true))
        assertEquals(false, admitsUsageEvent(15, 0, emptyMap(), originalChronicle = false))
    }

    @Test fun aTypedRowWithoutThePollsIdentityIsNotStored() {
        val routed = routeUsageRows(listOf(row(15, ANDROID_SYSTEM_PACKAGE, id = null), row(1, activity = "a.Main", id = null)),
            admits = { _, _ -> true })
        assertTrue(routed.systemEvents.isEmpty())
        assertTrue(routed.inAppSections.isEmpty())
        assertEquals(1, routed.appUsage.size)
    }

    private val readings = LifecycleReadings(
        battery = { BatteryReading(41, BatteryChargingState.DISCHARGING, BatteryPlugType.UNPLUGGED, 300, 3900, BatteryHealth.GOOD) },
        connectivity = { ConnectivityStateReading(NetworkTransport.WIFI, connected = true, metered = false, validated = true,
            airplaneMode = false) },
        settings = { null },
    )

    private fun change(type: Int, activity: String? = null) = row(type, ANDROID_SYSTEM_PACKAGE, activity)

    /** Contract section 3: each change row is its own type's row, with a reading taken at the change. */
    @Test fun changeRowsBecomeTheirTypesRows() {
        val rows = lifecycleRows(listOf(
            change(ChronicleUsageEventType.BATTERY_LOW.value), change(ChronicleUsageEventType.BATTERY_CHARGING.value),
            change(ChronicleUsageEventType.NETWORK_DISCONNECTED.value), change(ChronicleUsageEventType.AIRPLANE_MODE_ON.value),
            change(ChronicleUsageEventType.POWER_SAVE_MODE_ON.value),
            change(ChronicleUsageEventType.LOW_MEMORY.value, "memory:trim-level:15"),
        ), readings)
        assertEquals(listOf("BATTERY_LOW", "POWER_CONNECTED"), rows.battery.map { it.trigger })
        assertTrue(rows.battery.all { it.levelPercent == 41 })
        assertEquals(listOf("LOST", "AIRPLANE_MODE_CHANGED"), rows.connectivity.map { it.eventType })
        assertEquals(listOf(false, true), rows.connectivity.map { it.airplaneMode })
        assertEquals(listOf("BATTERY_SAVER_ON"), rows.settings.map { it.trigger })
        assertEquals(listOf(true), rows.settings.map { it.batterySaver })
        assertEquals(listOf(15), rows.systemEvents.map { it.memoryTrimLevel })
        assertEquals(listOf(ChronicleUsageEventType.LOW_MEMORY.value), rows.systemEvents.map { it.eventType })
    }

    @Test fun separatedRowsMapToTheirWireModels() {
        val id = UUID.randomUUID()
        val routed = routeUsageRows(listOf(row(1, activity = "app.example.Main", id = id), row(12, id = UUID.randomUUID()),
            row(18, ANDROID_SYSTEM_PACKAGE)), admits = { _, _ -> true })
        val section = routed.inAppSections.single().toAndroidInAppSection()
        fun <T : Any> upload(item: T) =
            decodedUploadBody<List<Map<String, Any?>>>(CollectedUploadBody.encode(listOf(item), item.javaClass)).single()
        assertEquals(id, section.clientEventId)
        assertEquals(id.toString(), upload(section)["clientEventId"])
        assertEquals("app.example.Main", section.activityClass)
        assertEquals(at.toInstant(), section.timestamp.toInstant())
        val notification = routed.notifications.single().toAndroidNotificationEntry()
        assertEquals(12, notification.eventType)
        assertEquals(notification.clientEventId.toString(), upload(notification)["clientEventId"])
        val system = routed.systemEvents.single().toAndroidSystemEvent()
        assertEquals(18, system.eventType)
        assertEquals(system.id.toString(), upload(system)["id"])
        assertEquals(ANDROID_SYSTEM_PACKAGE, system.appPackageName)

        val span = SharedDeviceUseSampleEntry(UUID.randomUUID().toString(), "2026-12-19T11:59:00Z", "2026-12-19T12:00:00Z",
            "Someone Else", "2026-12-19T12:00:00Z", "2026-12-19T12:10:00Z", "America/Chicago")
        val answer = span.toAndroidSharedDeviceUseAnswer()
        assertEquals(SharedDeviceUseAnswer.SOMEONE_ELSE, answer.answer)
        assertEquals(answer.id.toString(), upload(answer)["id"])
        assertEquals(listOf("Study Participant", "Someone Else"), SharedDeviceUseAnswer.entries.map { it.wireValue })
        for (choice in SharedDeviceUseAnswer.entries) {
            assertEquals(choice.wireValue, upload(answer.copy(answer = choice))["answer"])
        }
        assertEquals(OffsetDateTime.parse("2026-12-19T12:10:00Z"), answer.appliesUntil)
        assertThrows(IllegalArgumentException::class.java) { span.copy(answer = "Participant").toAndroidSharedDeviceUseAnswer() }
    }

    @Test fun theDeviceModelHeaderIsPrintableAsciiAndBounded() {
        assertEquals("SM-X210", deviceModelHeaderValue("SM-X210"))
        assertEquals("Pixel ?", deviceModelHeaderValue("Pixel é"))
        assertEquals("a?b", deviceModelHeaderValue("a\nb"))
        assertEquals(255, deviceModelHeaderValue("x".repeat(400)).length)
        assertEquals("unknown", deviceModelHeaderValue(null))
        assertEquals("unknown", deviceModelHeaderValue("   "))
    }
}
