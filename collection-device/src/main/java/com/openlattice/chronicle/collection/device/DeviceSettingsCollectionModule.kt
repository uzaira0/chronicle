package com.openlattice.chronicle.collection.device

import com.openlattice.chronicle.collection.AndroidDeviceSettingsEvent
import com.openlattice.chronicle.collection.RingerMode
import com.openlattice.chronicle.collection.SettingsTrigger
import com.openlattice.chronicle.collection.ThermalStatus
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.core.PullAccounting
import com.openlattice.chronicle.collection.core.SnapshotCollectionModule
import com.openlattice.chronicle.collection.sink.DeviceSettingsSampleSink
import com.openlattice.chronicle.collection.state.CollectionPersistenceGuard
import com.openlattice.chronicle.storage.DeviceSettingsSampleEntry
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.TimeZone
import java.util.UUID

/**
 * The `android_device_settings` collection module — a **pull-style** module mirroring
 * `BatteryTelemetryCollectionModule`. Each [sample] reads a device-settings snapshot through the
 * injected [DeviceSettingsSource] and persists one row. DEVICE_STATE_METADATA-class (default OFF).
 */
public class DeviceSettingsCollectionModule(
    private val sink: DeviceSettingsSampleSink,
    private val source: DeviceSettingsSource,
    enrolled: () -> Boolean,
    accounting: PullAccounting = PullAccounting(),
    now: () -> Long = System::currentTimeMillis,
) : SnapshotCollectionModule<DeviceSettingsReading>("device settings", enrolled, accounting, now) {
    override fun captureAdmission(): CollectionPersistenceGuard = sink.captureAdmission()

    override fun read(): DeviceSettingsReading? = source.read()

    override fun persist(reading: DeviceSettingsReading, now: Long): ModuleResult =
        sink.write(listOf(reading.toSampleEntry(timestampMillis = now)))
}

/** One Settings History row from [this] reading, taken at [timestampMillis] for [trigger]. */
public fun DeviceSettingsReading.toSampleEntry(
    id: String = UUID.randomUUID().toString(),
    timestampMillis: Long,
    trigger: SettingsTrigger = SettingsTrigger.SNAPSHOT,
): DeviceSettingsSampleEntry =
    DeviceSettingsSampleEntry(
        id = id,
        timestamp = OffsetDateTime.ofInstant(Instant.ofEpochMilli(timestampMillis), ZoneOffset.UTC).toString(),
        timezone = TimeZone.getDefault().id,
        darkMode = darkMode,
        fontScale = fontScale,
        accessibilityEnabled = accessibilityEnabled,
        dndActive = dndActive,
        batterySaver = batterySaver,
        thermalStatus = thermalStatus?.name,
        autoRotate = autoRotate,
        locationServicesEnabled = locationServicesEnabled,
        storageFreeBytes = storageFreeBytes,
        storageTotalBytes = storageTotalBytes,
        screenBrightness = screenBrightness,
        screenBrightnessAuto = screenBrightnessAuto,
        mediaVolume = mediaVolume,
        mediaVolumeMax = mediaVolumeMax,
        ringVolume = ringVolume,
        ringVolumeMax = ringVolumeMax,
        notificationVolume = notificationVolume,
        notificationVolumeMax = notificationVolumeMax,
        alarmVolume = alarmVolume,
        alarmVolumeMax = alarmVolumeMax,
        ringerMode = ringerMode?.name,
        screenTimeoutMillis = screenTimeoutMillis,
        stayAwakeWhileCharging = stayAwakeWhileCharging,
        autoTime = autoTime,
        autoTimeZone = autoTimeZone,
        screenLockSet = screenLockSet,
        chronicleBatteryOptimized = chronicleBatteryOptimized,
        dataSaverEnabled = dataSaverEnabled,
        homeScreenApp = homeScreenApp,
        screenWidthPixels = screenWidthPixels,
        screenHeightPixels = screenHeightPixels,
        screenDensityDpi = screenDensityDpi,
        screenXdpi = screenXdpi,
        screenYdpi = screenYdpi,
        displayRotation = displayRotation,
        trigger = trigger.name,
    )

/**
 * Converts a stored [DeviceSettingsSampleEntry] row into the [AndroidDeviceSettingsEvent] wire
 * DTO. Throws if the row carries an unparseable timestamp or unknown thermal-status name; the
 * upload path catches this per row so one corrupt row never aborts a batch.
 */
public fun DeviceSettingsSampleEntry.toAndroidDeviceSettingsEvent(): AndroidDeviceSettingsEvent =
    AndroidDeviceSettingsEvent(
        id = id,
        timestamp = OffsetDateTime.parse(timestamp),
        timezone = timezone,
        darkMode = darkMode,
        fontScale = fontScale,
        accessibilityEnabled = accessibilityEnabled,
        dndActive = dndActive,
        batterySaver = batterySaver,
        thermalStatus = thermalStatus?.let { ThermalStatus.valueOf(it) },
        autoRotate = autoRotate,
        locationServicesEnabled = locationServicesEnabled,
        storageFreeBytes = storageFreeBytes,
        storageTotalBytes = storageTotalBytes,
        screenBrightness = screenBrightness,
        screenBrightnessAuto = screenBrightnessAuto,
        mediaVolume = mediaVolume,
        mediaVolumeMax = mediaVolumeMax,
        ringVolume = ringVolume,
        ringVolumeMax = ringVolumeMax,
        notificationVolume = notificationVolume,
        notificationVolumeMax = notificationVolumeMax,
        alarmVolume = alarmVolume,
        alarmVolumeMax = alarmVolumeMax,
        ringerMode = ringerMode?.let { RingerMode.valueOf(it) },
        trigger = SettingsTrigger.valueOf(trigger),
        configurationChanges = configurationChanges?.let { names -> names.split(',').filter { it.isNotEmpty() } },
        screenTimeoutMillis = screenTimeoutMillis,
        stayAwakeWhileCharging = stayAwakeWhileCharging,
        autoTime = autoTime,
        autoTimeZone = autoTimeZone,
        screenLockSet = screenLockSet,
        chronicleBatteryOptimized = chronicleBatteryOptimized,
        dataSaverEnabled = dataSaverEnabled,
        homeScreenApp = homeScreenApp,
        screenWidthPixels = screenWidthPixels,
        screenHeightPixels = screenHeightPixels,
        screenDensityDpi = screenDensityDpi,
        screenXdpi = screenXdpi,
        screenYdpi = screenYdpi,
        displayRotation = displayRotation,
    )
