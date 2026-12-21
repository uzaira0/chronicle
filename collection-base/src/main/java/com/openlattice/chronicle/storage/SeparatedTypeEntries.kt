package com.openlattice.chronicle.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction

/**
 * One queued System Events row (`android_device_lifecycle`, POST .../android/system-events). Usage-log rows (types
 * 15-18 and 26-29) keep their capture identity: [id] is the clientEventId, [usageIdentityVersion] and [uncertainReread]
 * are set. Chronicle's own rows (package `android`) carry only the detail fields of their code.
 */
@Entity(tableName = "system_event_samples")
data class SystemEventSampleEntry(
    @PrimaryKey val id: String,
    val timestamp: String,
    val timezone: String,
    val eventType: Int,
    val interactionType: String,
    val appPackageName: String,
    val timezoneProvenance: String? = null,
    val usageIdentityVersion: Int? = null,
    val uncertainReread: Boolean? = null,
    val androidVersion: String? = null,
    val androidSdk: Int? = null,
    val androidBuild: String? = null,
    val securityPatch: String? = null,
    val previousAndroidVersion: String? = null,
    val clockShiftMillis: Long? = null,
    val memoryTrimLevel: Int? = null,
)

/** One queued In-App Sections row: the activity class of the App Usage row [id] (its clientEventId), types 1, 2, 23. */
@Entity(tableName = "in_app_section_samples")
data class InAppSectionSampleEntry(
    @PrimaryKey val id: String,
    val appPackageName: String,
    val eventType: Int,
    val timestamp: String,
    val timezone: String,
    val activityClass: String,
)

/** One queued Notifications row: a usage-log entry of type 10 or 12, [id] is its clientEventId. */
@Entity(tableName = "notification_samples")
data class NotificationSampleEntry(
    @PrimaryKey val id: String,
    val appPackageName: String,
    val applicationLabel: String,
    val interactionType: String,
    val eventType: Int,
    val timestamp: String,
    val timezone: String,
    val timezoneProvenance: String? = null,
    val usageIdentityVersion: Int,
    val uncertainReread: Boolean,
)

/**
 * One queued Shared Device Use answer: who used the phone ([answer], the wire string) from [appliesFrom] until
 * [appliesUntil], the end of that screen session. Queued once the span is known.
 */
@Entity(tableName = "shared_device_use_samples")
data class SharedDeviceUseSampleEntry(
    @PrimaryKey val id: String,
    val promptedAt: String,
    val answeredAt: String,
    val answer: String,
    val appliesFrom: String,
    val appliesUntil: String,
    val timezone: String,
)

@Dao
interface SystemEventSampleDao : BoundedQueueWriter {
    @Query("SELECT * FROM system_event_samples WHERE id IN (:ids)")
    fun getByIds(ids: List<String>): List<SystemEventSampleEntry>

    @Query("""SELECT s.* FROM system_event_samples s WHERE EXISTS($SENDABLE_SAMPLE AND e.payloadType='SYSTEM_EVENTS')
        ORDER BY timestamp ASC LIMIT :limit""")
    fun getOldestForUpload(limit: Int): List<SystemEventSampleEntry>

    @Transaction
    fun insertAll(samples: List<SystemEventSampleEntry>) = insertAllUnchecked(
        boundedRows(UploadQueueTable.SYSTEM_EVENTS, samples, SystemEventSampleEntry::persistedPayloadBytes) { it.id },
    )

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertAllUnchecked(samples: List<SystemEventSampleEntry>)

    @Query("DELETE FROM system_event_samples WHERE id IN (:ids)")
    fun deleteByIds(ids: List<String>)

    @Query("SELECT COUNT(*) FROM system_event_samples")
    fun count(): Int

    @Query("DELETE FROM system_event_samples")
    fun deleteAll()
}

@Dao
interface InAppSectionSampleDao : BoundedQueueWriter {
    @Query("SELECT * FROM in_app_section_samples WHERE id IN (:ids)")
    fun getByIds(ids: List<String>): List<InAppSectionSampleEntry>

    @Query("""SELECT s.* FROM in_app_section_samples s WHERE EXISTS($SENDABLE_SAMPLE AND e.payloadType='IN_APP_SECTIONS')
        ORDER BY timestamp ASC LIMIT :limit""")
    fun getOldestForUpload(limit: Int): List<InAppSectionSampleEntry>

    @Transaction
    fun insertAll(samples: List<InAppSectionSampleEntry>) = insertAllUnchecked(
        boundedRows(UploadQueueTable.IN_APP_SECTIONS, samples, InAppSectionSampleEntry::persistedPayloadBytes) { it.id },
    )

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertAllUnchecked(samples: List<InAppSectionSampleEntry>)

    @Query("DELETE FROM in_app_section_samples WHERE id IN (:ids)")
    fun deleteByIds(ids: List<String>)

    @Query("SELECT COUNT(*) FROM in_app_section_samples")
    fun count(): Int

    @Query("DELETE FROM in_app_section_samples")
    fun deleteAll()
}

@Dao
interface NotificationSampleDao : BoundedQueueWriter {
    @Query("SELECT * FROM notification_samples WHERE id IN (:ids)")
    fun getByIds(ids: List<String>): List<NotificationSampleEntry>

    @Query("""SELECT s.* FROM notification_samples s WHERE EXISTS($SENDABLE_SAMPLE AND e.payloadType='NOTIFICATIONS')
        ORDER BY timestamp ASC LIMIT :limit""")
    fun getOldestForUpload(limit: Int): List<NotificationSampleEntry>

    @Transaction
    fun insertAll(samples: List<NotificationSampleEntry>) = insertAllUnchecked(
        boundedRows(UploadQueueTable.NOTIFICATIONS, samples, NotificationSampleEntry::persistedPayloadBytes) { it.id },
    )

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertAllUnchecked(samples: List<NotificationSampleEntry>)

    @Query("DELETE FROM notification_samples WHERE id IN (:ids)")
    fun deleteByIds(ids: List<String>)

    @Query("SELECT COUNT(*) FROM notification_samples")
    fun count(): Int

    @Query("DELETE FROM notification_samples")
    fun deleteAll()
}

@Dao
interface SharedDeviceUseSampleDao : BoundedQueueWriter {
    @Query("SELECT * FROM shared_device_use_samples WHERE id IN (:ids)")
    fun getByIds(ids: List<String>): List<SharedDeviceUseSampleEntry>

    @Query("""SELECT s.* FROM shared_device_use_samples s WHERE EXISTS($SENDABLE_SAMPLE AND e.payloadType='SHARED_DEVICE_USE')
        ORDER BY appliesFrom ASC LIMIT :limit""")
    fun getOldestForUpload(limit: Int): List<SharedDeviceUseSampleEntry>

    @Transaction
    fun insertAll(samples: List<SharedDeviceUseSampleEntry>) = insertAllUnchecked(
        boundedRows(UploadQueueTable.SHARED_DEVICE_USE, samples, SharedDeviceUseSampleEntry::persistedPayloadBytes) { it.id },
    )

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertAllUnchecked(samples: List<SharedDeviceUseSampleEntry>)

    @Query("DELETE FROM shared_device_use_samples WHERE id IN (:ids)")
    fun deleteByIds(ids: List<String>)

    @Query("SELECT COUNT(*) FROM shared_device_use_samples")
    fun count(): Int

    @Query("DELETE FROM shared_device_use_samples")
    fun deleteAll()
}
