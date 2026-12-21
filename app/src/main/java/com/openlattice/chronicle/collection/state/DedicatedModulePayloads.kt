package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.storage.UploadQueueTable

internal val dedicatedModuleTables = mapOf(
    AndroidCollectionSource.ACCESSIBILITY_INTERACTION to UploadQueueTable.INTERACTION,
    AndroidCollectionSource.AUDIO_ACTIVITY to UploadQueueTable.AUDIO_ACTIVITY,
    AndroidCollectionSource.AUDIO_CONTENT to UploadQueueTable.AUDIO_CONTENT,
    AndroidCollectionSource.NOTIFICATION_ACTIVITY to UploadQueueTable.NOTIFICATION_ACTIVITY,
    AndroidCollectionSource.BATTERY to UploadQueueTable.BATTERY,
    AndroidCollectionSource.SLEEP_SEGMENTS to UploadQueueTable.SLEEP,
    AndroidCollectionSource.ACTIVITY_RECOGNITION to UploadQueueTable.ACTIVITY_RECOGNITION,
    AndroidCollectionSource.HEALTH_CONNECT to UploadQueueTable.HEALTH_CONNECT,
    AndroidCollectionSource.CONNECTIVITY to UploadQueueTable.CONNECTIVITY_STATE,
    AndroidCollectionSource.APP_NETWORK_USAGE to UploadQueueTable.APP_NETWORK_USAGE,
    AndroidCollectionSource.DEVICE_SETTINGS to UploadQueueTable.DEVICE_SETTINGS,
    AndroidCollectionSource.DEVICE_LIFECYCLE to UploadQueueTable.SYSTEM_EVENTS,
    AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS to UploadQueueTable.IN_APP_SECTIONS,
    AndroidCollectionSource.NOTIFICATIONS to UploadQueueTable.NOTIFICATIONS,
    AndroidCollectionSource.USER_IDENTIFICATION to UploadQueueTable.SHARED_DEVICE_USE,
)

/**
 * The data type whose rows [this] queue holds. `dataQueue` holds App Usage only since the 19 Dec separation; the
 * sensor table is shared by the hardware sensors and is resolved per row by its sensor type instead.
 */
internal fun UploadQueueTable.queueSource(): AndroidCollectionSource = when (this) {
    UploadQueueTable.USAGE -> AndroidCollectionSource.USAGE_EVENTS
    UploadQueueTable.DIAGNOSTICS -> AndroidCollectionSource.UPLOAD_DIAGNOSTICS
    UploadQueueTable.SENSOR, UploadQueueTable.QUARANTINE -> error("$this holds rows of several data types")
    else -> dedicatedModuleTables.entries.single { it.value == this }.key
}
