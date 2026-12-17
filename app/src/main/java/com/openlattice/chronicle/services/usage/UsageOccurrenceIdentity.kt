package com.openlattice.chronicle.services.usage

import androidx.annotation.Keep
import com.openlattice.chronicle.android.ANDROID_USAGE_IDENTITY_VERSION
import com.openlattice.chronicle.android.ChronicleSample
import com.openlattice.chronicle.collection.core.ObservationScope
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.collection.usage.UsageClockFrame
import com.openlattice.chronicle.collection.usage.UsagePollOutcome
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.storage.LifecycleStateDao
import com.openlattice.chronicle.storage.LifecycleStateEntity
import com.openlattice.chronicle.storage.UploadServerEntity
import java.security.MessageDigest
import java.util.UUID
import java.time.ZoneOffset

/** A matched occurrence must carry the original zone even if a later poll has less evidence. */
@Keep
internal data class UsageReceiptZone(val zone: String, val provenance: String?, val offsetSeconds: Int)

/** The digest and ordered receipts attest to the observed multiplicity of a complete window. */
@Keep
internal data class UsageIdentityWindow(
    val start: Long, val end: Long, val epoch: Long, val shift: Long, val boot: Int,
    val digest: String, val receipts: List<String>, val uncertain: List<Int>,
    val includesActivityClass: Boolean,
    val zones: List<UsageReceiptZone> = emptyList(),
    val zoneIndexes: List<Int> = emptyList(),
)

@Keep
internal data class UsageIdentityState(
    val polledThrough: Long,
    val windows: List<UsageIdentityWindow>,
)

internal class UsageOccurrenceIdentity(dao: LifecycleStateDao, scope: String) {
    private val key = "$PREFIX$scope"
    private val store = dao

    fun read(): UsageIdentityState? = store.get(key)?.value?.let { JsonSerializer.fromJson<UsageIdentityState>(it) }

    fun write(state: UsageIdentityState) =
        store.upsert(LifecycleStateEntity(key, JsonSerializer.toJson(state), state.polledThrough))

    fun eraseWindows(matches: (UsageIdentityWindow) -> Boolean = { true }) {
        val state = read() ?: return
        val remaining = state.windows.filterNot(matches)
        if (remaining.size != state.windows.size) write(state.copy(windows = remaining))
    }

    companion object {
        const val PREFIX = "usage-occurrence:"

        fun forOwner(dao: LifecycleStateDao, owner: UploadServerEntity, generation: Long): UsageOccurrenceIdentity =
            UsageOccurrenceIdentity(dao, "${ResearchErasureFence.enrollmentKey(owner)}:$generation")
    }
}

internal class UsageIdentityPoll(
    state: UsageIdentityState?,
    private val frame: UsageClockFrame,
    private val boot: Int,
    private val outcome: UsagePollOutcome,
    corroboratedCursor: Boolean,
    private val newReceipt: () -> UUID = UUID::randomUUID,
) {
    private val appending = corroboratedCursor && outcome.queriedFrom == outcome.previousPollTimestamp
    private val windows = state?.windows.orEmpty()
    private var recorded: UsageIdentityWindow? = null
    var uncertainCount: Int = 0
        private set

    fun assign(events: List<ChronicleSample>, activityScope: ObservationScope? = null): List<ChronicleSample> {
        val ordered = observations(events, activityScope)
        val received = events.toMutableList()
        val matched = matchWindows(ordered, received)
        val new = ordered.filterNot { it.index in matched }
        new.forEach { (index, event, capturedAt) ->
            val uncertain = !appending || capturedAt < outcome.previousPollTimestamp
            if (uncertain) uncertainCount++
            received[index] = event.withReceipt(newReceipt(), uncertain)
        }
        if (new.isNotEmpty()) rememberWindow(ordered, received)
        return received
    }

    private fun rememberWindow(complete: List<Observation>, received: List<ChronicleSample>) {
        // shortcut: retain bounded complete windows; older or oversized rereads remain uncertain without a retained match.
        if (complete.size > MAX_RECEIPTS) return
        val rows = complete.map { received[it.index] as ExtractedUsageEvent }
        val zones = linkedMapOf<UsageReceiptZone, Int>()
        val indexes = rows.map { row ->
            val zone = UsageReceiptZone(row.timezone, row.timezoneProvenance, row.timestamp.offset.totalSeconds)
            zones.getOrPut(zone) { zones.size }
        }
        recorded = UsageIdentityWindow(outcome.queriedFrom, outcome.currentPollTimestamp, frame.epoch, frame.shift, boot,
            fingerprint(complete), rows.map { checkNotNull(it.clientEventId).toString() },
            rows.indices.filter { rows[it].uncertainReread == true },
            complete.any { it.activityAdmitted }, zones.keys.toList(), indexes)
    }

    private fun matchWindows(ordered: List<Observation>, received: MutableList<ChronicleSample>): Set<Int> {
        val matched = HashSet<Int>()
        for (window in windows.filter(::wasFullyRead)) {
            val candidates = ordered.filter { it.capturedAt in window.start until window.end }
            if (candidates.size != window.receipts.size || candidates.any { it.index in matched } ||
                fingerprint(candidates) != window.digest) continue
            val uncertain = window.uncertain.toSet()
            candidates.forEachIndexed { position, candidate ->
                matched += candidate.index
                val receipt = UUID.fromString(window.receipts[position])
                val event = candidate.event.withReceipt(receipt, position in uncertain)
                val zone = window.zoneIndexes.getOrNull(position)?.let { window.zones[it] }
                received[candidate.index] = if (zone == null) event else event.copy(
                    timezone = zone.zone, timezoneProvenance = zone.provenance,
                    timestamp = event.timestamp.withOffsetSameInstant(ZoneOffset.ofTotalSeconds(zone.offsetSeconds)),
                )
            }
        }
        return matched
    }

    private fun wasFullyRead(window: UsageIdentityWindow): Boolean {
        val sameFrame = boot >= 0 && window.boot == boot && UsageClockFrame(window.epoch, window.shift) == frame
        return sameFrame && window.start >= outcome.queriedFrom && window.end <= outcome.currentPollTimestamp
    }

    fun updatedState(): UsageIdentityState? {
        val newWindow = recorded ?: return null
        var receipts = 0
        val retained = (listOf(newWindow) + windows).take(MAX_WINDOWS).takeWhile {
            receipts += it.receipts.size
            receipts <= MAX_RECEIPTS
        }
        return UsageIdentityState(outcome.currentPollTimestamp, retained)
    }

    companion object {
        private const val MAX_WINDOWS = 8
        private const val MAX_RECEIPTS = 10_000

        private fun ExtractedUsageEvent.withReceipt(id: UUID, uncertain: Boolean): ExtractedUsageEvent =
            copy(clientEventId = id, usageIdentityVersion = ANDROID_USAGE_IDENTITY_VERSION, uncertainReread = uncertain)

        private fun observations(events: List<ChronicleSample>, scope: ObservationScope?): List<Observation> =
            events.withIndex().mapNotNull { (index, sample) ->
                val event = sample as? ExtractedUsageEvent ?: return@mapNotNull null
                val capturedAt = event.timestamp.toInstant().toEpochMilli()
                Observation(index, event, capturedAt, scope?.admits(capturedAt) == true)
            }.sortedWith(compareBy({ it.capturedAt }, { it.event.appPackageName }, { it.event.eventType },
                { it.activityAdmitted }, { it.activityClass }))

        private fun fingerprint(events: List<Observation>): String =
            usageDigest(events.map { listOf(it.capturedAt, it.event.appPackageName, it.event.eventType,
                it.activityAdmitted, it.activityClass) })
    }

    private data class Observation(
        val index: Int, val event: ExtractedUsageEvent, val capturedAt: Long, val activityAdmitted: Boolean,
    ) {
        val activityClass: String? get() = event.activityClass.takeIf { activityAdmitted }
    }
}

internal fun usageDigest(content: Any): String =
    MessageDigest.getInstance("SHA-256").digest(JsonSerializer.toJson(content).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
