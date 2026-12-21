package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.android.ChronicleSample
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.collection.appUsageServiceClass
import com.openlattice.chronicle.collection.state.asAppUsageRow
import com.openlattice.chronicle.models.ExtractedUsageEvent

/**
 * An App Usage row as the contract sends it: the queued event identity and framework time, the service class on types
 * 19 and 20 ([appUsageServiceClass]) and the standby bucket on type 11. No user label and no activity class: those
 * belong to Shared Device Use and In-App Sections. Under Original Chronicle the queued row already has neither a
 * service class nor a standby bucket ([asAppUsageRow]). The route carries the study and participant.
 */
internal fun mapUsageSamplesForUpload(data: List<ChronicleSample>): List<ChronicleSample> =
    data.mapNotNull { datum ->
        when (datum) {
            is ExtractedUsageEvent -> ChronicleUsageEvent(
                appPackageName = datum.appPackageName,
                interactionType = datum.interactionType,
                eventType = datum.eventType,
                timestamp = datum.timestamp,
                timezone = datum.timezone,
                applicationLabel = datum.applicationLabel,
                clientEventId = datum.clientEventId,
                usageIdentityVersion = datum.usageIdentityVersion,
                uncertainReread = datum.uncertainReread,
                timezoneProvenance = datum.timezoneProvenance,
                serviceClass = appUsageServiceClass(datum.eventType, datum.activityClass, originalChronicle = false),
                standbyBucket = datum.standbyBucket.takeIf { datum.eventType == STANDBY_BUCKET_CHANGED },
            )
            else -> null
        }
    }

/** `UsageEvents.Event.STANDBY_BUCKET_CHANGED`. */
private const val STANDBY_BUCKET_CHANGED = 11
