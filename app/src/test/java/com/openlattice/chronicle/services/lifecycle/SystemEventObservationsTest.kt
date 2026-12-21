package com.openlattice.chronicle.services.lifecycle

import android.content.Intent
import android.os.Build
import android.os.PowerManager
import com.openlattice.chronicle.android.ChronicleUsageEventType
import com.openlattice.chronicle.android.usageInteractionType
import com.openlattice.chronicle.constants.ANDROID_SYSTEM_PACKAGE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SystemEventObservationsTest {
    private val at = 1_766_150_000_000L

    @Test fun eachBroadcastGivesItsRow() {
        assertEquals(ChronicleUsageEventType.USER_BACKGROUND.value, systemEventFor(Intent.ACTION_USER_BACKGROUND, at)?.code)
        assertEquals(ChronicleUsageEventType.USER_FOREGROUND.value, systemEventFor(Intent.ACTION_USER_FOREGROUND, at)?.code)
        assertEquals(ChronicleUsageEventType.WORK_PROFILE_AVAILABLE.value,
            systemEventFor(Intent.ACTION_MANAGED_PROFILE_AVAILABLE, at)?.code)
        assertEquals(ChronicleUsageEventType.WORK_PROFILE_UNAVAILABLE.value,
            systemEventFor(Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE, at)?.code)
        assertEquals(ChronicleUsageEventType.DOZE_ENTERED.value,
            systemEventFor(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED, at, deviceIdle = true)?.code)
        assertEquals(ChronicleUsageEventType.DOZE_EXITED.value,
            systemEventFor(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED, at, deviceIdle = false)?.code)
        assertEquals(SystemEventObservation(ChronicleUsageEventType.CLOCK_SET_MANUALLY.value, at, clockShiftMillis = -3_600_000),
            systemEventFor(Intent.ACTION_TIME_CHANGED, at, clockShiftMillis = -3_600_000))
        assertEquals(setOf(Intent.ACTION_USER_BACKGROUND, Intent.ACTION_USER_FOREGROUND, Intent.ACTION_MANAGED_PROFILE_AVAILABLE,
            Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE, Intent.ACTION_TIME_CHANGED, PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED),
            systemEventActions().toSet())
    }

    @Test fun aBroadcastWithoutItsReadingGivesNoRow() {
        assertNull(systemEventFor(Intent.ACTION_TIME_CHANGED, at))
        assertNull(systemEventFor(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED, at))
        assertNull(systemEventFor(Intent.ACTION_SCREEN_ON, at))
    }

    /** Wall clock minus time since boot is constant until someone sets the clock; drift below 2 s is not a change. */
    @Test fun theClockShiftIsTheChangeInWallMinusBootTime() {
        val offset = at - 5_000_000
        assertNull(clockShift(null, at, 5_000_000))
        assertNull(clockShift(offset, at + 60_000, 5_060_000))
        assertNull(clockShift(offset, at + 61_500, 5_060_000))
        assertEquals(3_600_000L, clockShift(offset, at + 3_660_000, 5_060_000))
        assertEquals(-600_000L, clockShift(offset, at - 540_000, 5_060_000))
    }

    /** Contract section 3: an Android update is a System Events row with the version now and the release before. */
    @Test fun anAndroidUpdateNamesBothVersions() {
        val row = androidUpdatedEvent("14", at)
        assertEquals(ChronicleUsageEventType.ANDROID_UPDATED.value, row.code)
        assertEquals("14", row.previousAndroidVersion)
        assertEquals(Build.VERSION.RELEASE, row.androidVersion)
        assertEquals(Build.VERSION.SDK_INT, row.androidSdk)
        assertEquals(Build.VERSION.INCREMENTAL, row.androidBuild)
    }

    @Test fun aRowIsQueuedAsPackageAndroidWithItsInteractionName() {
        val entry = SystemEventObservation(ChronicleUsageEventType.CLOCK_SET_MANUALLY.value, at, clockShiftMillis = 60_000)
            .toSampleEntry("row-1")
        assertEquals("row-1", entry.id)
        assertEquals(ANDROID_SYSTEM_PACKAGE, entry.appPackageName)
        assertEquals(ChronicleUsageEventType.CLOCK_SET_MANUALLY.value, entry.eventType)
        assertEquals(usageInteractionType(ChronicleUsageEventType.CLOCK_SET_MANUALLY.value), entry.interactionType)
        assertEquals(60_000L, entry.clockShiftMillis)
        assertNull(entry.androidVersion)
    }
}
