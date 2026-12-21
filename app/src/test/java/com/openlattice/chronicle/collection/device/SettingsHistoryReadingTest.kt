package com.openlattice.chronicle.collection.device

import android.app.Application
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.PowerManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The Settings History fields added on 19 Dec and airplane mode on Connection Status, read from the platform. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsHistoryReadingTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test fun theNewSettingsAreReadAsTheyAreSet() {
        val resolver = app.contentResolver
        Settings.System.putInt(resolver, Settings.System.SCREEN_OFF_TIMEOUT, 30_000)
        Settings.Global.putInt(resolver, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, 3)
        Settings.Global.putInt(resolver, Settings.Global.AUTO_TIME, 1)
        Settings.Global.putInt(resolver, Settings.Global.AUTO_TIME_ZONE, 0)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        shadowOf(app.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(app.packageName, false)
        shadowOf(app.getSystemService(ConnectivityManager::class.java))
            .setRestrictBackgroundStatus(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED)
        val launcher = ComponentName("com.example.launcher", "com.example.launcher.Home")
        shadowOf(app.packageManager).addActivityIfNotPresent(launcher)
        shadowOf(app.packageManager).addIntentFilterForActivity(launcher, IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addCategory(Intent.CATEGORY_DEFAULT)
        })

        val reading = checkNotNull(AndroidDeviceSettingsSource(app).read())
        assertEquals(30_000L, reading.screenTimeoutMillis)
        assertEquals(true, reading.stayAwakeWhileCharging)
        assertEquals(true, reading.autoTime)
        assertEquals(false, reading.autoTimeZone)
        assertEquals(true, reading.screenLockSet)
        assertEquals(true, reading.chronicleBatteryOptimized)
        assertEquals(true, reading.dataSaverEnabled)
        assertEquals("com.example.launcher", reading.homeScreenApp)
        // The screen fields that used to be Sensor Availability.
        assertNotNull(reading.screenWidthPixels)
        assertTrue(checkNotNull(reading.screenDensityDpi) > 0)
        assertNotNull(reading.displayRotation)
    }

    @Test fun batteryOptimizationOffAndDataSaverOffReadAsFalse() {
        shadowOf(app.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(app.packageName, true)
        shadowOf(app.getSystemService(ConnectivityManager::class.java))
            .setRestrictBackgroundStatus(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED)
        val reading = checkNotNull(AndroidDeviceSettingsSource(app).read())
        assertFalse(checkNotNull(reading.chronicleBatteryOptimized))
        assertFalse(checkNotNull(reading.dataSaverEnabled))
        assertNull("no home app is resolved", reading.homeScreenApp)
    }

    @Test fun airplaneModeIsReadWithTheConnection() {
        Settings.Global.putInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 1)
        assertEquals(true, AndroidConnectivityStateSource(app).read()?.airplaneMode)
        Settings.Global.putInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0)
        assertEquals(false, AndroidConnectivityStateSource(app).read()?.airplaneMode)
    }
}
