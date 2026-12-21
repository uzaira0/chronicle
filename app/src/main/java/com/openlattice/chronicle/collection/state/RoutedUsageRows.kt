package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.android.ANDROID_USAGE_IDENTITY_VERSION
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.SettingsTrigger
import com.openlattice.chronicle.collection.inAppSection
import com.openlattice.chronicle.collection.usageLogSource
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.DeviceSettingsSampleEntry
import com.openlattice.chronicle.storage.InAppSectionSampleEntry
import com.openlattice.chronicle.storage.NotificationSampleEntry
import com.openlattice.chronicle.storage.SystemEventSampleEntry
import com.openlattice.chronicle.storage.UploadQueueTable

/** The rows one usage-log read gives each data type, after the contract's section 2 table. */
internal data class RoutedUsageRows(
    val appUsage: List<ExtractedUsageEvent> = emptyList(),
    val inAppSections: List<InAppSectionSampleEntry> = emptyList(),
    val systemEvents: List<SystemEventSampleEntry> = emptyList(),
    val settings: List<DeviceSettingsSampleEntry> = emptyList(),
    val notifications: List<NotificationSampleEntry> = emptyList(),
)

/**
 * Splits usage-log rows by owner ([usageLogSource] under the study's [originalChronicle] switch):
 * - App Usage rows stay usage rows, with the service class on 19/20 only ([asAppUsageRow]); under Original Chronicle
 *   every type 0-31 is an App Usage row, with no service class and no standby bucket;
 * - an App Usage row of type 1, 2 or 23 also gives an In-App Sections row with its activity class, joined by its
 *   clientEventId, where [admits] lets In-App Sections have that time;
 * - types 15-18 and 26-29 become System Events rows, 5 a Settings History CONFIGURATION_CHANGE row, 10 and 12
 *   Notifications rows, each only where [admits] lets its owner have that time;
 * - unknown types, and rows without the identity the poll assigns, are not stored.
 */
internal fun routeUsageRows(
    events: List<ExtractedUsageEvent>,
    originalChronicle: Boolean = false,
    admits: (AndroidCollectionSource, Long) -> Boolean,
): RoutedUsageRows {
    val appUsage = mutableListOf<ExtractedUsageEvent>()
    val sections = mutableListOf<InAppSectionSampleEntry>()
    val system = mutableListOf<SystemEventSampleEntry>()
    val settings = mutableListOf<DeviceSettingsSampleEntry>()
    val notifications = mutableListOf<NotificationSampleEntry>()
    events.forEach { event ->
        val owner = usageLogSource(event.eventType, originalChronicle) ?: return@forEach
        val at = event.timestamp.toInstant().toEpochMilli()
        if (owner == AndroidCollectionSource.USAGE_EVENTS) {
            // The poll also runs for the other readers: an App Usage row is kept only where App Usage admits its time.
            if (admits(AndroidCollectionSource.USAGE_EVENTS, at)) appUsage += event.asAppUsageRow(originalChronicle)
            val id = event.clientEventId ?: return@forEach
            val section = inAppSection(event.eventType, event.activityClass,
                admits(AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS, at)) ?: return@forEach
            sections += InAppSectionSampleEntry(id.toString(), event.appPackageName, event.eventType,
                event.timestamp.toString(), event.timezone, section.take(MAX_ACTIVITY_CLASS_LENGTH))
            return@forEach
        }
        val id = event.clientEventId?.toString() ?: return@forEach
        if (!admits(owner, at)) return@forEach
        when (owner) {
            AndroidCollectionSource.DEVICE_LIFECYCLE -> system += SystemEventSampleEntry(
                id = id, timestamp = event.timestamp.toString(), timezone = event.timezone,
                eventType = event.eventType, interactionType = event.interactionType,
                appPackageName = event.appPackageName, timezoneProvenance = event.timezoneProvenance,
                usageIdentityVersion = event.usageIdentityVersion ?: ANDROID_USAGE_IDENTITY_VERSION,
                uncertainReread = event.uncertainReread ?: false,
            )
            AndroidCollectionSource.DEVICE_SETTINGS -> settings += configurationChangeRow(id, event)
            AndroidCollectionSource.NOTIFICATIONS -> notifications += NotificationSampleEntry(
                id = id, appPackageName = event.appPackageName, applicationLabel = event.applicationLabel,
                interactionType = event.interactionType, eventType = event.eventType,
                timestamp = event.timestamp.toString(), timezone = event.timezone,
                timezoneProvenance = event.timezoneProvenance,
                usageIdentityVersion = event.usageIdentityVersion ?: ANDROID_USAGE_IDENTITY_VERSION,
                uncertainReread = event.uncertainReread ?: false,
            )
            else -> Unit
        }
    }
    return RoutedUsageRows(appUsage, sections, system, settings, notifications)
}

/** A type 5 entry as a Settings History row: only the changed fields, the setting columns left empty. */
private fun configurationChangeRow(id: String, event: ExtractedUsageEvent) = DeviceSettingsSampleEntry(
    id = id, timestamp = event.timestamp.toString(), timezone = event.timezone,
    darkMode = null, fontScale = null, accessibilityEnabled = null, dndActive = null, batterySaver = null,
    thermalStatus = null, autoRotate = null, locationServicesEnabled = null, storageFreeBytes = null,
    storageTotalBytes = null, trigger = SettingsTrigger.CONFIGURATION_CHANGE.name,
    configurationChanges = event.configurationChanges.orEmpty().joinToString(","),
)

/** AndroidInAppSection.activityClass is at most 1024 characters. */
private const val MAX_ACTIVITY_CLASS_LENGTH = 1024

/**
 * Inserts the typed rows of [rows] in the caller's transaction and stamps each with the settings revision it was
 * captured under, as the App Usage rows are. The insert triggers wrote the current revision; [settingsVersion] and
 * [decisionSeq] replace it.
 */
internal fun writeRoutedUsageRows(db: ChronicleDb, rows: RoutedUsageRows, settingsVersion: Int?, decisionSeq: Long?) {
    val inserted = mutableListOf<Pair<UploadQueueTable, List<String>>>()
    if (rows.inAppSections.isNotEmpty()) {
        db.inAppSectionSampleDao().insertAll(rows.inAppSections)
        inserted += UploadQueueTable.IN_APP_SECTIONS to rows.inAppSections.map { it.id }
    }
    if (rows.systemEvents.isNotEmpty()) {
        db.systemEventSampleDao().insertAll(rows.systemEvents)
        inserted += UploadQueueTable.SYSTEM_EVENTS to rows.systemEvents.map { it.id }
    }
    if (rows.settings.isNotEmpty()) {
        db.deviceSettingsSampleDao().insertAll(rows.settings)
        inserted += UploadQueueTable.DEVICE_SETTINGS to rows.settings.map { it.id }
    }
    if (rows.notifications.isNotEmpty()) {
        db.notificationSampleDao().insertAll(rows.notifications)
        inserted += UploadQueueTable.NOTIFICATIONS to rows.notifications.map { it.id }
    }
    val evidence = db.uploadQueueEvidenceDao()
    inserted.forEach { (table, ids) ->
        ids.chunked(SQL_ID_CHUNK).forEach { chunk ->
            evidence.put(evidence.get(table.name, chunk).map {
                it.copy(settingsVersion = settingsVersion, decisionSeq = decisionSeq)
            })
        }
    }
}

private const val SQL_ID_CHUNK = 500
