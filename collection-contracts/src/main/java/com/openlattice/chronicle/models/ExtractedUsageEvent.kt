package com.openlattice.chronicle.models

import com.fasterxml.jackson.annotation.JsonCreator
import com.openlattice.chronicle.android.ChronicleSample
import java.time.OffsetDateTime
import java.util.*

data class ExtractedUsageEvent @JsonCreator constructor(
    val appPackageName: String,
    val interactionType: String,
    /** Raw Android event type, or the reserved supplemental lifecycle type. */
    val eventType: Int,
    val timestamp: OffsetDateTime,
    val timezone: String,
    val user: String,
    val applicationLabel: String,
    val activityClass: String? = null,
    /** Assigned once when the event is queued; the server stores each ID once, so retries cannot duplicate it. */
    val clientEventId: UUID? = null,
    val usageIdentityVersion: Int? = null,
    val uncertainReread: Boolean? = null,
    val timezoneProvenance: String? = null,
    /** Type 11 (Standby Bucket Changed) only: the bucket number Android moved the app to (`getAppStandbyBucket`). */
    val standbyBucket: Int? = null,
    /** Type 5 (Configuration Change) only: the Configuration fields that changed (configurationFieldNames). */
    val configurationChanges: List<String>? = null,
) : ChronicleSample {
    init {
        require(usageIdentityVersion == null || clientEventId != null)
    }
}
