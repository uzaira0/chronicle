package com.openlattice.chronicle.sensors

import android.app.usage.UsageEvents
import org.junit.Assert.assertEquals
import org.junit.Test

class UsageEventsChronicleSensorTest {

    @Test
    fun interactionLabelsMatchTheOriginalUpstreamExport() {
        assertEquals("Screen Interactive", usageInteractionType(UsageEvents.Event.SCREEN_INTERACTIVE))
        assertEquals("Screen Non-interactive", usageInteractionType(UsageEvents.Event.SCREEN_NON_INTERACTIVE))
        assertEquals("Keyguard Shown", usageInteractionType(UsageEvents.Event.KEYGUARD_SHOWN))
        assertEquals("Keyguard Hidden", usageInteractionType(UsageEvents.Event.KEYGUARD_HIDDEN))
        assertEquals("Device Startup", usageInteractionType(UsageEvents.Event.DEVICE_STARTUP))
        assertEquals("Device Shutdown", usageInteractionType(UsageEvents.Event.DEVICE_SHUTDOWN))
    }

    @Test
    fun hiddenNotificationEventTypesAreNamedInsteadOfLeakingTheRawCode() {
        assertEquals("Notification Seen", usageInteractionType(USAGE_EVENT_NOTIFICATION_SEEN))
        assertEquals("Notification Interruption", usageInteractionType(USAGE_EVENT_NOTIFICATION_INTERRUPTION))
        assertEquals("Unknown importance: 99", usageInteractionType(99))
    }

    /**
     * Each hidden type through APP_COMPONENT_USED (31) uploads under the name the preprocessing app's normalizer gives
     * its old "Unknown importance: N" spelling, so the pipeline's output does not change.
     */
    @Test
    fun hiddenEventTypesUploadUnderThePreprocessingAppsNames() {
        val expected = mapOf(
            3 to "End of Day", 4 to "Continue Previous Day", 6 to "System Interaction", 9 to "Chooser Action",
            13 to "Slice Pinned Priv", 14 to "Slice Pinned App", 21 to "Continuing Foreground Service",
            22 to "Rollover Foreground Service", 24 to "Activity Destroyed", 25 to "Flush to Disk",
            28 to "User Unlocked", 29 to "User Stopped", 30 to "Locus ID Set", 31 to "App Component Used",
        )
        expected.forEach { (type, label) -> assertEquals("type $type", label, usageInteractionType(type)) }
        assertEquals("every type through 31 but None is named", emptyList<Int>(),
            (1..31).filter { usageInteractionType(it).startsWith("Unknown importance:") })
    }

    /** Every `ActivityInfo.CONFIG_*` bit has its platform name; a bit added later keeps its value instead of vanishing. */
    @Test
    fun configurationFieldsAreNamedAndAnUnknownBitIsKept() {
        assertEquals(listOf("orientation", "screenSize"), configurationFieldNames(0x0080 or 0x0400))
        assertEquals(listOf("locales", "layoutDirection", "fontScale"), configurationFieldNames(0x0004 or 0x2000 or 0x40000000))
        assertEquals(listOf("assetsPaths"), configurationFieldNames(0x80000000.toInt()))
        assertEquals(listOf("0x00010000"), configurationFieldNames(0x00010000))
        assertEquals(emptyList<String>(), configurationFieldNames(0))
    }
}
