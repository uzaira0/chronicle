package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.android.ChronicleSample
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.models.ExtractedUsageEvent
import java.util.UUID

/**
 * Gives each queued usage event its client event ID, once, before the row is first persisted or sent. The ID is derived
 * from the event's content and its rank among equal events in [samples], so a poll that replays history after a reboot
 * sends each event under the ID it was first queued with, and the server stores it once. An assigned ID never changes.
 */
internal fun withClientEventIds(samples: List<ChronicleSample>): List<ChronicleSample> {
    val seen = HashMap<String, Int>()
    return samples.map { sample ->
        if (sample !is ExtractedUsageEvent || sample.clientEventId != null) return@map sample
        val content = listOf(sample.appPackageName, sample.eventType.toString(),
            sample.timestamp.toInstant().toEpochMilli().toString(), sample.activityClass.orEmpty()).joinToString("\u001f")
        val occurrence = seen.getOrDefault(content, 0)
        seen[content] = occurrence + 1
        val identity = "$content\u001f$occurrence".toByteArray(Charsets.UTF_8)
        // nosemgrep: chronicle-uuid-from-string -- Content-derived upload ID; a replay after reboot must reuse it.
        sample.copy(clientEventId = UUID.nameUUIDFromBytes(identity))
    }
}

/**
 * Adds the study, participant and upload identity to each framework event. The phone's queue-write time is not
 * sent: the server records its own receipt time, and two clocks never meet in one row.
 */
internal fun mapUsageSamplesForUpload(
    data: List<ChronicleSample>,
    studyId: UUID,
    participantId: String,
): List<ChronicleSample> =
    data.mapNotNull { datum ->
        when (datum) {
            is ExtractedUsageEvent -> ChronicleUsageEvent(
                studyId = studyId,
                participantId = participantId,
                appPackageName = datum.appPackageName,
                interactionType = datum.interactionType,
                eventType = datum.eventType,
                timestamp = datum.timestamp,
                timezone = datum.timezone,
                user = datum.user,
                applicationLabel = datum.applicationLabel,
                activityClass = datum.activityClass,
                clientEventId = datum.clientEventId,
            )
            else -> null
        }
    }
