package com.openlattice.chronicle.collection.device

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.location.LocationManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import com.openlattice.chronicle.collection.RingerMode
import com.openlattice.chronicle.collection.ThermalStatus
import java.io.File

/**
 * A point-in-time device-settings snapshot produced by a [DeviceSettingsSource]. Every field is
 * nullable so a value unavailable on a given OS/OEM still yields a partial snapshot. Carries no
 * id or timestamp — [DeviceSettingsCollectionModule] adds those. Content-free and identity-free.
 */
public data class DeviceSettingsReading(
    public val darkMode: Boolean?,
    public val fontScale: Float?,
    public val accessibilityEnabled: Boolean?,
    public val dndActive: Boolean?,
    public val batterySaver: Boolean?,
    public val thermalStatus: ThermalStatus?,
    public val autoRotate: Boolean?,
    public val locationServicesEnabled: Boolean?,
    public val storageFreeBytes: Long?,
    public val storageTotalBytes: Long?,
    public val screenBrightness: Int?,
    public val screenBrightnessAuto: Boolean?,
    public val mediaVolume: Int?,
    public val mediaVolumeMax: Int?,
    public val ringVolume: Int?,
    public val ringVolumeMax: Int?,
    public val notificationVolume: Int?,
    public val notificationVolumeMax: Int?,
    public val alarmVolume: Int?,
    public val alarmVolumeMax: Int?,
    public val ringerMode: RingerMode?,
    // Added 19 Dec (Settings History). Null when the platform or this OS version does not report the value.
    /** Auto-lock: `Settings.System.SCREEN_OFF_TIMEOUT`, the inactivity before the screen turns off. */
    public val screenTimeoutMillis: Long? = null,
    /** `Settings.Global.STAY_ON_WHILE_PLUGGED_IN` is non-zero: the screen stays on while charging. */
    public val stayAwakeWhileCharging: Boolean? = null,
    /** `Settings.Global.AUTO_TIME`: the date and time come from the network. */
    public val autoTime: Boolean? = null,
    /** `Settings.Global.AUTO_TIME_ZONE`: the time zone comes from the network. */
    public val autoTimeZone: Boolean? = null,
    /** `KeyguardManager.isDeviceSecure`: a PIN, pattern or password is set. */
    public val screenLockSet: Boolean? = null,
    /** Battery optimization applies to Chronicle (`PowerManager.isIgnoringBatteryOptimizations` is false). */
    public val chronicleBatteryOptimized: Boolean? = null,
    /** Data Saver is on (`ConnectivityManager.getRestrictBackgroundStatus` is not DISABLED). */
    public val dataSaverEnabled: Boolean? = null,
    /** Package of the default home-screen app; null when none is chosen or it cannot be resolved. */
    public val homeScreenApp: String? = null,
    public val screenWidthPixels: Int? = null,
    public val screenHeightPixels: Int? = null,
    public val screenDensityDpi: Int? = null,
    public val screenXdpi: Float? = null,
    public val screenYdpi: Float? = null,
    /** `Display.getRotation()` of the default display. */
    public val displayRotation: Int? = null,
)

/** Dependency-inversion seam for reading device settings. Production impl: [AndroidDeviceSettingsSource]. */
public fun interface DeviceSettingsSource {
    /** Reads a current device-settings snapshot, or `null` if nothing could be read. */
    public fun read(): DeviceSettingsReading?
}

/**
 * Production [DeviceSettingsSource] over framework getters and `Settings.*`. Each field is read
 * defensively (a failure yields `null` for that field, never an aborted snapshot). Holds only an
 * application-`Context`. Reads only how the device is configured — never what the participant does.
 */
public class AndroidDeviceSettingsSource(context: Context) : DeviceSettingsSource {

    private val appContext = context.applicationContext

    override fun read(): DeviceSettingsReading? {
        val audio = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val display = runCatching { DefaultDisplay.read(appContext) }.getOrNull()
        val reading = DeviceSettingsReading(
            darkMode = readDarkMode(),
            fontScale = runCatching { appContext.resources.configuration.fontScale }.getOrNull(),
            accessibilityEnabled = runCatching {
                (appContext.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager)?.isEnabled
            }.getOrNull(),
            dndActive = readDndActive(),
            batterySaver = runCatching {
                (appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode
            }.getOrNull(),
            thermalStatus = readThermalStatus(),
            autoRotate = readAutoRotate(),
            locationServicesEnabled = readLocationEnabled(),
            storageFreeBytes = runCatching { File(appContext.filesDir.absolutePath).freeSpace }.getOrNull(),
            storageTotalBytes = runCatching { File(appContext.filesDir.absolutePath).totalSpace }.getOrNull(),
            screenBrightness = readScreenBrightness(),
            screenBrightnessAuto = readScreenBrightnessAuto(),
            mediaVolume = streamVolume(audio, AudioManager.STREAM_MUSIC),
            mediaVolumeMax = streamMaxVolume(audio, AudioManager.STREAM_MUSIC),
            ringVolume = streamVolume(audio, AudioManager.STREAM_RING),
            ringVolumeMax = streamMaxVolume(audio, AudioManager.STREAM_RING),
            notificationVolume = streamVolume(audio, AudioManager.STREAM_NOTIFICATION),
            notificationVolumeMax = streamMaxVolume(audio, AudioManager.STREAM_NOTIFICATION),
            alarmVolume = streamVolume(audio, AudioManager.STREAM_ALARM),
            alarmVolumeMax = streamMaxVolume(audio, AudioManager.STREAM_ALARM),
            ringerMode = readRingerMode(audio),
            screenTimeoutMillis = runCatching {
                Settings.System.getLong(appContext.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT)
            }.getOrNull(),
            stayAwakeWhileCharging = runCatching {
                Settings.Global.getInt(appContext.contentResolver, Settings.Global.STAY_ON_WHILE_PLUGGED_IN) != 0
            }.getOrNull(),
            autoTime = runCatching { Settings.Global.getInt(appContext.contentResolver, Settings.Global.AUTO_TIME) == 1 }
                .getOrNull(),
            autoTimeZone = runCatching {
                Settings.Global.getInt(appContext.contentResolver, Settings.Global.AUTO_TIME_ZONE) == 1
            }.getOrNull(),
            screenLockSet = runCatching {
                (appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isDeviceSecure
            }.getOrNull(),
            chronicleBatteryOptimized = readBatteryOptimization(),
            dataSaverEnabled = readDataSaver(),
            homeScreenApp = readHomeScreenApp(),
            screenWidthPixels = display?.widthPixels,
            screenHeightPixels = display?.heightPixels,
            screenDensityDpi = display?.densityDpi,
            screenXdpi = display?.xdpi,
            screenYdpi = display?.ydpi,
            displayRotation = display?.rotation,
        )
        return reading.takeIf(::hasKnownSettings)
    }

    private fun readAutoRotate() = runCatching {
        Settings.System.getInt(appContext.contentResolver, Settings.System.ACCELEROMETER_ROTATION) == 1
    }.getOrNull()

    private fun readScreenBrightness() = runCatching {
        Settings.System.getInt(appContext.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
    }.getOrNull()

    private fun readScreenBrightnessAuto() = runCatching {
        Settings.System.getInt(appContext.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE) ==
            Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
    }.getOrNull()

    private fun readDataSaver() = runCatching {
        (appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.restrictBackgroundStatus
            ?.let { it != ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED }
    }.getOrNull()

    private fun readBatteryOptimization() = runCatching {
        (appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.isIgnoringBatteryOptimizations(appContext.packageName)?.not()
    }.getOrNull()

    private fun hasKnownSettings(reading: DeviceSettingsReading): Boolean =
        // If every field came back null the snapshot carries nothing useful — treat as unavailable.
        listOf<Any?>(
            reading.darkMode, reading.fontScale, reading.accessibilityEnabled, reading.dndActive,
            reading.batterySaver, reading.thermalStatus, reading.autoRotate, reading.locationServicesEnabled,
            reading.storageFreeBytes, reading.storageTotalBytes,
            reading.screenBrightness, reading.screenBrightnessAuto,
            reading.mediaVolume, reading.mediaVolumeMax, reading.ringVolume, reading.ringVolumeMax,
            reading.notificationVolume, reading.notificationVolumeMax, reading.alarmVolume, reading.alarmVolumeMax,
            reading.ringerMode, reading.screenTimeoutMillis, reading.stayAwakeWhileCharging, reading.autoTime,
            reading.autoTimeZone, reading.screenLockSet, reading.chronicleBatteryOptimized, reading.dataSaverEnabled,
            reading.homeScreenApp, reading.screenWidthPixels,
        ).any { it != null }

    /**
     * The default home app: the activity Android resolves for ACTION_MAIN + CATEGORY_HOME with MATCH_DEFAULT_ONLY. With no
     * default chosen Android resolves its chooser in package `android`, which is reported as null. Visible on Android 11+
     * through the HOME intent declared in the manifest's `<queries>`.
     */
    private fun readHomeScreenApp(): String? = runCatching {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        appContext.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
            ?.takeIf { it != "android" }
    }.getOrNull()

    private fun streamVolume(audio: AudioManager?, stream: Int): Int? =
        runCatching { audio?.getStreamVolume(stream) }.getOrNull()

    private fun streamMaxVolume(audio: AudioManager?, stream: Int): Int? =
        runCatching { audio?.getStreamMaxVolume(stream) }.getOrNull()

    private fun readRingerMode(audio: AudioManager?): RingerMode? = runCatching {
        when (audio?.ringerMode) {
            AudioManager.RINGER_MODE_NORMAL -> RingerMode.NORMAL
            AudioManager.RINGER_MODE_VIBRATE -> RingerMode.VIBRATE
            AudioManager.RINGER_MODE_SILENT -> RingerMode.SILENT
            null -> null
            else -> RingerMode.UNKNOWN
        }
    }.getOrNull()

    private fun readDarkMode(): Boolean? = runCatching {
        val mode = appContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        mode == Configuration.UI_MODE_NIGHT_YES
    }.getOrNull()

    private fun readDndActive(): Boolean? = runCatching {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.currentInterruptionFilter?.let { it != NotificationManager.INTERRUPTION_FILTER_ALL }
    }.getOrNull()

    private fun readThermalStatus(): ThermalStatus? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
            when (pm.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE -> ThermalStatus.NONE
                PowerManager.THERMAL_STATUS_LIGHT -> ThermalStatus.LIGHT
                PowerManager.THERMAL_STATUS_MODERATE -> ThermalStatus.MODERATE
                PowerManager.THERMAL_STATUS_SEVERE -> ThermalStatus.SEVERE
                PowerManager.THERMAL_STATUS_CRITICAL -> ThermalStatus.CRITICAL
                PowerManager.THERMAL_STATUS_EMERGENCY -> ThermalStatus.EMERGENCY
                PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalStatus.SHUTDOWN
                else -> ThermalStatus.UNKNOWN
            }
        }.getOrNull()
    }

    private fun readLocationEnabled(): Boolean? = runCatching {
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            @Suppress("DEPRECATION")
            Settings.Secure.getInt(
                appContext.contentResolver,
                Settings.Secure.LOCATION_MODE,
                Settings.Secure.LOCATION_MODE_OFF,
            ) != Settings.Secure.LOCATION_MODE_OFF
        }
    }.getOrNull()
}
