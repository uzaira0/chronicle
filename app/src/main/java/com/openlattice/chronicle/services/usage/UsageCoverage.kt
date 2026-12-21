package com.openlattice.chronicle.services.usage

import com.openlattice.chronicle.services.upload.diagnosticsAllowed

import android.app.usage.UsageStatsManager
import android.content.Context
import com.openlattice.chronicle.collection.core.ObservationScope
import com.openlattice.chronicle.collection.usage.UsagePollOutcome
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.sensors.USAGE_EVENTS_POLL_INTERVAL
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UploadDiagnosticEntity
import com.openlattice.chronicle.utils.UsageAccess
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/** Only the earliest bucket timestamp leaves this read. Null access is distinct from an empty reply. */
internal fun UsagePollOutcome.usageCoverage(context: Context): UsageCoverage? {
    if (queriedFrom >= currentPollTimestamp) return null
    val buckets = UsageAccess.queryUsageStats(context, UsageStatsManager.INTERVAL_DAILY, queriedFrom,
        currentPollTimestamp) ?: return null
    val earliest = events.minOfOrNull { (it as ExtractedUsageEvent).timestamp.toInstant().toEpochMilli() }
    return UsageCoverage(buckets.minOfOrNull { it.firstTimeStamp }, earliest)
}

internal data class UsageCoverage(val bucket: Long?, val event: Long?)

/** Neither silence nor a missing daily bucket proves any events were lost. */
internal fun ObservationScope.uncoveredUsage(
    start: Long, end: Long, bucket: Long?, event: Long?,
): List<Pair<Long, Long>> {
    val from = maxOf(start, floorMillis)
    if (from >= end) return emptyList()
    val bound = listOfNotNull(bucket, event).minOrNull()
        ?: if (end - from > USAGE_EVENTS_POLL_INTERVAL) end else return emptyList()
    return admittedWindows(from, minOf(bound, end))
}

/** Called under usage admission inside the checkpoint transaction. Never increment a loss counter. */
internal fun ChronicleDb.recordUsageCoverage(
    scope: ObservationScope, poll: UsagePollOutcome, coverage: UsageCoverage,
) {
    val intervals = scope.uncoveredUsage(poll.queriedFrom, poll.currentPollTimestamp, coverage.bucket, coverage.event)
    if (intervals.isEmpty() || !diagnosticsAllowed()) return
    val server = checkNotNull(uploadServerDao().getConfiguredServer())
    val day = Instant.ofEpochMilli(poll.currentPollTimestamp).atZone(ZoneId.systemDefault()).toLocalDate()
    for ((start, end) in intervals) {
        val row = UploadDiagnosticEntity(
            id = UUID.randomUUID().toString(), studyId = server.studyId, participantId = server.participantId,
            randomDeviceId = server.sourceRandomDeviceId, enrollmentEpoch = "${server.id}:${server.createdAt}",
            day = day.toString(), moduleFamily = LocalUploadModuleFamily.USAGE_LIFECYCLE.name,
            issueCode = LocalOperationalIssue.USAGE_HISTORY_EXPIRED.name, count = 1,
            firstOccurredAt = Instant.ofEpochMilli(start).toString(), lastOccurredAt = Instant.ofEpochMilli(end).toString(),
            httpStatus = null, errorType = null,
        )
        check(uploadDiagnosticDao().insertIfAbsent(row) != -1L)
    }
}
