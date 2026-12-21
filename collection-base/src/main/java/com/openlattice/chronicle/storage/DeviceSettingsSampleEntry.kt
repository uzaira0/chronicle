package com.openlattice.chronicle.storage

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Buffered `android_device_settings` snapshot, one row per AndroidDeviceSettingsEvent before upload.
 * DEVICE_STATE_METADATA-class: a content-free/identity-free snapshot of device toggles. Every
 * descriptive column is nullable so a partial snapshot still persists.
 */
@Entity(tableName = "device_settings_samples")
data class DeviceSettingsSampleEntry(
    @PrimaryKey val id: String,
    val timestamp: String,
    val timezone: String,
    val darkMode: Boolean?,
    val fontScale: Float?,
    val accessibilityEnabled: Boolean?,
    val dndActive: Boolean?,
    val batterySaver: Boolean?,
    val thermalStatus: String?,
    val autoRotate: Boolean?,
    val locationServicesEnabled: Boolean?,
    val storageFreeBytes: Long?,
    val storageTotalBytes: Long?,
    val screenBrightness: Int? = null,
    val screenBrightnessAuto: Boolean? = null,
    val mediaVolume: Int? = null,
    val mediaVolumeMax: Int? = null,
    val ringVolume: Int? = null,
    val ringVolumeMax: Int? = null,
    val notificationVolume: Int? = null,
    val notificationVolumeMax: Int? = null,
    val alarmVolume: Int? = null,
    val alarmVolumeMax: Int? = null,
    val ringerMode: String? = null,
    // Settings History fields added 19 Dec (SEPARATED_TYPES_MIGRATION).
    val screenTimeoutMillis: Long? = null,
    val stayAwakeWhileCharging: Boolean? = null,
    val autoTime: Boolean? = null,
    val autoTimeZone: Boolean? = null,
    val screenLockSet: Boolean? = null,
    val chronicleBatteryOptimized: Boolean? = null,
    val dataSaverEnabled: Boolean? = null,
    val homeScreenApp: String? = null,
    val screenWidthPixels: Int? = null,
    val screenHeightPixels: Int? = null,
    val screenDensityDpi: Int? = null,
    val screenXdpi: Float? = null,
    val screenYdpi: Float? = null,
    val displayRotation: Int? = null,
    /** What produced the row (SettingsTrigger name). */
    @ColumnInfo(defaultValue = "SNAPSHOT") val trigger: String = "SNAPSHOT",
    /** CONFIGURATION_CHANGE only: the changed Configuration fields, comma-separated; the row id is the type 5 clientEventId. */
    val configurationChanges: String? = null,
)
