package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.android.ChronicleSample
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.models.ExtractedUsageEvent

/** Keep the queued event identity and framework time. The route carries the study and participant. */
internal fun mapUsageSamplesForUpload(data: List<ChronicleSample>): List<ChronicleSample> =
    data.mapNotNull { datum ->
        when (datum) {
            is ExtractedUsageEvent -> ChronicleUsageEvent(
                appPackageName = datum.appPackageName,
                interactionType = datum.interactionType,
                eventType = datum.eventType,
                timestamp = datum.timestamp,
                timezone = datum.timezone,
                user = datum.user,
                applicationLabel = datum.applicationLabel,
                activityClass = datum.activityClass,
                clientEventId = datum.clientEventId,
                usageIdentityVersion = datum.usageIdentityVersion,
                uncertainReread = datum.uncertainReread,
                timezoneProvenance = datum.timezoneProvenance,
            )
            else -> null
        }
    }
