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
)
