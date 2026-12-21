package com.openlattice.chronicle.storage

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Version 11 (19 Dec, separated data types): one queue per type. Adds the System Events, In-App Sections,
 * Notifications and Shared Device Use queues, the Settings History fields and trigger on device_settings_samples,
 * airplane mode on connectivity_state_samples, the trigger on battery_samples and the Chronicle Diagnostics detail on
 * upload_diagnostics. Every added column is nullable or has a default, so rows written before read unchanged. The
 * capture and erase triggers of the new queues are installed by UPLOAD_EVIDENCE_CALLBACK on open.
 */
internal val SEPARATED_TYPES_MIGRATION = object : Migration(10, 11) {
    override fun migrate(db: SupportSQLiteDatabase) {
        val settings = listOf(
            "screenTimeoutMillis INTEGER", "stayAwakeWhileCharging INTEGER", "autoTime INTEGER", "autoTimeZone INTEGER",
            "screenLockSet INTEGER", "chronicleBatteryOptimized INTEGER", "dataSaverEnabled INTEGER", "homeScreenApp TEXT",
            "screenWidthPixels INTEGER", "screenHeightPixels INTEGER", "screenDensityDpi INTEGER", "screenXdpi REAL",
            "screenYdpi REAL", "displayRotation INTEGER", "`trigger` TEXT NOT NULL DEFAULT 'SNAPSHOT'",
            "configurationChanges TEXT",
        )
        settings.forEach { db.execSQL("ALTER TABLE device_settings_samples ADD COLUMN $it") }
        db.execSQL("ALTER TABLE connectivity_state_samples ADD COLUMN airplaneMode INTEGER")
        db.execSQL("ALTER TABLE battery_samples ADD COLUMN `trigger` TEXT NOT NULL DEFAULT 'SAMPLE'")
        DiagnosticDetail.COLUMNS.forEach { db.execSQL("ALTER TABLE upload_diagnostics ADD COLUMN $it") }
        db.execSQL("CREATE TABLE IF NOT EXISTS `system_event_samples` (`id` TEXT NOT NULL, `timestamp` TEXT NOT NULL, " +
            "`timezone` TEXT NOT NULL, `eventType` INTEGER NOT NULL, `interactionType` TEXT NOT NULL, " +
            "`appPackageName` TEXT NOT NULL, `timezoneProvenance` TEXT, `usageIdentityVersion` INTEGER, " +
            "`uncertainReread` INTEGER, `androidVersion` TEXT, `androidSdk` INTEGER, `androidBuild` TEXT, " +
            "`securityPatch` TEXT, `previousAndroidVersion` TEXT, `clockShiftMillis` INTEGER, `memoryTrimLevel` INTEGER, " +
            "PRIMARY KEY(`id`))")
        db.execSQL("CREATE TABLE IF NOT EXISTS `in_app_section_samples` (`id` TEXT NOT NULL, `appPackageName` TEXT NOT NULL, " +
            "`eventType` INTEGER NOT NULL, `timestamp` TEXT NOT NULL, `timezone` TEXT NOT NULL, " +
            "`activityClass` TEXT NOT NULL, PRIMARY KEY(`id`))")
        db.execSQL("CREATE TABLE IF NOT EXISTS `notification_samples` (`id` TEXT NOT NULL, `appPackageName` TEXT NOT NULL, " +
            "`applicationLabel` TEXT NOT NULL, `interactionType` TEXT NOT NULL, `eventType` INTEGER NOT NULL, " +
            "`timestamp` TEXT NOT NULL, `timezone` TEXT NOT NULL, `timezoneProvenance` TEXT, " +
            "`usageIdentityVersion` INTEGER NOT NULL, `uncertainReread` INTEGER NOT NULL, PRIMARY KEY(`id`))")
        db.execSQL("CREATE TABLE IF NOT EXISTS `shared_device_use_samples` (`id` TEXT NOT NULL, `promptedAt` TEXT NOT NULL, " +
            "`answeredAt` TEXT NOT NULL, `answer` TEXT NOT NULL, `appliesFrom` TEXT NOT NULL, " +
            "`appliesUntil` TEXT NOT NULL, `timezone` TEXT NOT NULL, PRIMARY KEY(`id`))")
    }
}
