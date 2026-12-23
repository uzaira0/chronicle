package com.openlattice.chronicle.collection.identification

import android.app.usage.UsageEvents
import android.content.Context
import android.os.SystemClock
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.sink.SharedDeviceUseSampleSink
import com.openlattice.chronicle.collection.state.CollectionGate
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.ResearchWriteRequest
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LifecycleStateEntity
import com.openlattice.chronicle.storage.SharedDeviceUseSampleEntry
import com.openlattice.chronicle.time.ServerClock
import com.openlattice.chronicle.utils.UsageAccess
import com.openlattice.chronicle.utils.recoverLocalFailure
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.TimeZone
import java.util.UUID

/** The lifecycle_state key of the answer whose span has not ended yet; erased with Shared Device Use. */
internal const val OPEN_SHARED_DEVICE_SPAN_KEY = "shared_device_use_open_span"

/** A screen-off found in usage history belongs to exactly the answer we looked up. */
internal data class RecoveredScreenOff(val answerId: String, val at: Long)

/** An answer whose span is still open: who uses the phone from [answeredAt] until the screen turns off. */
internal data class OpenSharedDeviceSpan(
    val id: String,
    val promptedAt: Long,
    val answeredAt: Long,
    val answer: String,
    val timezone: String,
    val elapsedAtAnswer: Long?,
    val boot: Int?,
) {
    fun startedIn(currentBoot: Int): Long? = elapsedAtAnswer?.takeIf { currentBoot >= 0 && boot == currentBoot }
}

/**
 * Shared Device Use rows as labelled time spans (contract section 2, reading 4): an answer applies from the moment it
 * is saved until the screen turns off, the end of that screen session (the same session rule the usage labels
 * followed). The open answer is kept in the encrypted database ([OPEN_SHARED_DEVICE_SPAN_KEY]) and queued as a
 * [SharedDeviceUseSampleEntry] once its end is known:
 * - the screen turns off ([screenOff]): it ends then;
 * - a newer answer is saved first ([answered]): the older one ends at the newer answer;
 * - the screen-off broadcast was missed (the process was stopped): at the next unlock ([closeMissed]) it ends at the
 *   first Screen Non-interactive or Device Shutdown entry the usage log has after the answer, or, when the usage log
 *   has none, at that unlock, the latest moment the answer can still describe.
 * A span with no length is not queued. Rows are written only while Shared Device Use admits the answer's time.
 */
internal class SharedDeviceUseSpans(
    private val context: Context,
    private val firstScreenOffAfter: (Long, Long) -> Long? = { from, until -> firstScreenOff(context, from, until) },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val db get() = ChronicleDb.getInstance(context)

    // Stored as a native map, so release shrinking cannot rename a reflected model's fields.
    fun open(): OpenSharedDeviceSpan? = db.lifecycleStateDao().get(OPEN_SHARED_DEVICE_SPAN_KEY)?.value?.let { json ->
        runCatching {
            val map = checkNotNull(JsonSerializer.fromJson<Map<String, Any?>>(json))
            OpenSharedDeviceSpan(map.getValue("id") as String, (map.getValue("promptedAt") as Number).toLong(),
                (map.getValue("answeredAt") as Number).toLong(), map.getValue("answer") as String,
                map.getValue("timezone") as String, (map["elapsedAtAnswer"] as? Number)?.toLong(),
                (map["boot"] as? Number)?.toInt())
        }.getOrNull()
    }

    /** Read UsageStats before the router takes Room's writer. Replacement verifies the ID under that writer. */
    fun previousOff(at: Long = now()): RecoveredScreenOff? {
        val previous = open() ?: return null
        val end = previous.endAt(at, SystemClock.elapsedRealtime(), ServerClock.of(context).bootCount())
        return recordedOff(previous, at, end)?.let { RecoveredScreenOff(previous.id, it) }
    }

    /** [user] was saved at [answeredAt]; [promptedAt] is when the prompt answered was shown (the answer time if none). */
    fun answered(user: DeviceUser, promptedAt: Long?, answeredAt: Long = now(),
                 off: RecoveredScreenOff? = previousOff(answeredAt)) {
        // The router already holds the enrollment lease and Room writer. Direct callers use the same ordering.
        if (db.inTransaction()) replace(user, promptedAt, answeredAt, off)
        else check(ResearchPersistenceGate.guard(context, AndroidCollectionSource.USER_IDENTIFICATION).persist {
            replace(user, promptedAt, answeredAt, off)
        })
    }

    private fun replace(user: DeviceUser, promptedAt: Long?, answeredAt: Long, off: RecoveredScreenOff?) {
        val elapsed = SystemClock.elapsedRealtime()
        val boot = ServerClock.of(context).bootCount()
        open()?.let { prior ->
            val end = prior.endAt(answeredAt, elapsed, boot)
            finish(prior, if (off?.answerId == prior.id) minOf(end, off.at) else end)
        }
        val answer = user.answer ?: return clear()
        val span = OpenSharedDeviceSpan(UUID.randomUUID().toString(), minOf(promptedAt ?: answeredAt, answeredAt),
            answeredAt, answer.wireValue, TimeZone.getDefault().id, elapsed, boot)
        db.lifecycleStateDao().upsert(LifecycleStateEntity(OPEN_SHARED_DEVICE_SPAN_KEY, JsonSerializer.toJson(mapOf(
            "id" to span.id, "promptedAt" to span.promptedAt, "answeredAt" to span.answeredAt, "answer" to span.answer,
            "timezone" to span.timezone, "elapsedAtAnswer" to elapsed, "boot" to boot)), answeredAt))
    }

    /** The screen turned off at [at]: the open answer's span ends there. */
    fun screenOff(at: Long = now(), elapsed: Long = SystemClock.elapsedRealtime()) {
        val span = open() ?: return
        val boot = ServerClock.of(context).bootCount()
        // A delayed broadcast from a previous session cannot close a newer answer.
        if (elapsed < (span.startedIn(boot) ?: 0L)) return
        val end = span.endAt(at, elapsed, boot)
        close(span, recordedOff(span, at, end) ?: end)
    }

    /** A clock change during a session must neither erase it nor make it last for days. */
    private fun OpenSharedDeviceSpan.endAt(at: Long, elapsed: Long, currentBoot: Int): Long {
        val since = startedIn(currentBoot)?.takeIf { it <= elapsed } ?: return at
        val end = answeredAt + (elapsed - since)
        return if (at <= answeredAt || kotlin.math.abs(end - at) >= 1_000L) end else at
    }

    /** At an unlock with an answer still open: the screen-off broadcast was missed. */
    fun closeMissed(unlockedAt: Long = now(), expected: OpenSharedDeviceSpan? = open()) {
        val span = expected ?: return
        val end = span.endAt(unlockedAt, SystemClock.elapsedRealtime(), ServerClock.of(context).bootCount())
        val resolve = { close(span, recordedOff(span, unlockedAt, end) ?: end) }
        // Turning identification off in Settings nests the reset inside the preference change.
        if (db.inTransaction()) ResearchPersistenceGate.executeAsync(resolve) else resolve()
    }

    private fun recordedOff(span: OpenSharedDeviceSpan, at: Long, end: Long): Long? {
        if (end <= span.answeredAt || ResearchPersistenceGate.captureOwner(context) == null ||
            !CollectionGate.collects(context, AndroidCollectionSource.USER_IDENTIFICATION)) return null
        // UsageStats moves its history with the wall clock. Look in the current frame, then report
        // the duration in the original frame. An off exactly at the observed end already matches it.
        val shift = at - end
        return recoverLocalFailure({
            firstScreenOffAfter(span.answeredAt + shift, at)?.minus(shift)
        }) { null }
    }

    private fun close(span: OpenSharedDeviceSpan, until: Long) {
        // UsageStats and receiver callbacks run independently. Only finish the answer we observed,
        // under the same Room writer as replacement, queue evidence and deletion.
        val request = ResearchWriteRequest(AndroidCollectionSource.USER_IDENTIFICATION,
            expectedOwner = ResearchPersistenceGate.captureOwner(context))
        ResearchPersistenceGate.persistIfCollecting(context, request) {
            if (open()?.id == span.id) finish(span, until)
        }
    }

    private fun finish(span: OpenSharedDeviceSpan, until: Long) {
        admittedEnd(span, until)?.let { end ->
            val result = SharedDeviceUseSampleSink(db.sharedDeviceUseSampleDao(),
                ResearchPersistenceGate.guard(context, AndroidCollectionSource.USER_IDENTIFICATION))
                .write(listOf(span.toEntry(end)))
            // Ok(0) is an intentional capture-window exclusion. Any other refusal must leave the
            // open answer available for retry and prevent a replacement from overwriting it.
            if (result is ModuleResult.Failed) throw result.error
            check(result is ModuleResult.Ok) { "Shared Device Use span was not persisted" }
        }
        clear()
    }

    /** A later unlock can recover a missed screen-off, but never extend the answer through a pause. */
    private fun admittedEnd(span: OpenSharedDeviceSpan, until: Long): Long? {
        if (until <= span.answeredAt) return null
        val scope = checkNotNull(ResearchPersistenceGate.observationScope(context, AndroidCollectionSource.USER_IDENTIFICATION))
        // Consent and pause boundaries move with the current phone clock. Keep the reported answer unchanged.
        val elapsed = SystemClock.elapsedRealtime()
        val at = span.startedIn(ServerClock.of(context).bootCount())?.takeIf { it <= elapsed }
            ?.let { now() - (elapsed - it) } ?: span.answeredAt
        if (!scope.admits(at)) return null
        val duration = until - span.answeredAt
        val admitted = scope.admittedWindows(at, at + duration).firstOrNull() ?: return null
        return span.answeredAt + (admitted.second - at)
    }

    private fun clear() = db.lifecycleStateDao().delete(OPEN_SHARED_DEVICE_SPAN_KEY)

    companion object {
        fun of(context: Context) = SharedDeviceUseSpans(context.applicationContext)

        /** The first Screen Non-interactive (16) or Device Shutdown (26) entry in [from, until), or null. */
        internal fun firstScreenOff(context: Context, from: Long, until: Long): Long? {
            val events = UsageAccess.queryEvents(context, from, until) ?: return null
            val event = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.timeStamp > from &&
                    (event.eventType == SCREEN_NON_INTERACTIVE || event.eventType == DEVICE_SHUTDOWN)) return event.timeStamp
            }
            return null
        }

        private const val SCREEN_NON_INTERACTIVE = 16
        private const val DEVICE_SHUTDOWN = 26
    }
}

internal fun OpenSharedDeviceSpan.toEntry(until: Long): SharedDeviceUseSampleEntry = SharedDeviceUseSampleEntry(
    id = id,
    promptedAt = isoUtc(promptedAt),
    answeredAt = isoUtc(answeredAt),
    answer = answer,
    appliesFrom = isoUtc(answeredAt),
    appliesUntil = isoUtc(until),
    timezone = timezone,
)

private fun isoUtc(millis: Long): String = OffsetDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneOffset.UTC).toString()
