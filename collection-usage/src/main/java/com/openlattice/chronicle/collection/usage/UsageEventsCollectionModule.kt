package com.openlattice.chronicle.collection.usage

import android.util.Log
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.collection.core.CollectionWindow
import java.util.NavigableMap

private const val TAG = "UsageEventsCollectionModule"

/**
 * Outcome of one usage-events poll pass.
 *
 * [events] is the polled [ChronicleData] (usage rows only — no device-state rows; the
 * device-state sampler stays outside this module). [currentPollTimestamp] is
 * the timestamp the checkpoint must advance to *after* the rows are durably persisted —
 * the orchestrator passes it back into [UsageEventsCollectionModule.commitCheckpoint]
 * inside the same Room transaction as the queue write.
 */
public data class UsagePollOutcome(
    val events: ChronicleData,
    val currentPollTimestamp: Long,
    val previousPollTimestamp: Long,
    val clockRewound: Boolean = false,
    val queriedFrom: Long = previousPollTimestamp,
)

/**
 * The usage events data collection module (design §1A.2 `android_usage_events`, refactor plan §7.1).
 *
 * The wrapper around the usage-events
 * polling. It owns the *poll step* and the *checkpoint cursor* without changing any
 * collected value:
 *
 *  - **Two-timestamp poll preserved.** [pollWindow] resolves the previous poll timestamp
 *    from [UsagePollCheckpointStore] (falling back to [previousPollTimestampFallback]
 *    when no checkpoint row exists yet — exactly the legacy
 *    `UsagePollCheckpointDao.getLastPollTimestamp(...) ?: sensor.previousPollTimestamp()`
 *    order) and queries the half-open `[previous, current)` window through
 *    [UsageEventPoller].
 *  - **Activity-class / event-type / timezone / app-label / user mapping preserved.**
 *    All of that lives in [UsageEventsChronicleSensor] behind [UsageEventPoller]; this
 *    module never re-maps a field.
 *  - **Empty-result behaviour.** An ordinary empty poll advances the checkpoint without
 *    writing rows. An empty poll across a clock change leaves its window available for retry.
 *  - **Checkpoint atomicity preserved.** [commitCheckpoint] is *not* called by this
 *    module; the orchestrator (the worker's module-manager path) calls it inside the
 *    same Room transaction as the [com.openlattice.chronicle.collection.sink.UsageEventSink]
 *    write, so a crash between the write and the commit cannot advance the cursor past
 *    un-persisted rows (refactor plan §7.2 step 17).
 *
 * The worker drives [pollWindow] + [commitCheckpoint] so it keeps transactional control over persistence.
 *
 * This is a plain class holding only its seams (poller, checkpoint store) — no Android `Context`.
 *
 */
public class UsageEventsCollectionModule(
    private val poller: UsageEventPoller,
    private val checkpointStore: UsagePollCheckpointStore,
    /**
     * Fallback previous-poll timestamp used only when [UsagePollCheckpointStore] has no
     * checkpoint row yet. Production supplies `UsageEventsChronicleSensor.previousPollTimestamp()`
     * (the encrypted-prefs `LAST_USAGE_QUERY_TIMESTAMP`, defaulting to `now - 15min`).
     */
    private val previousPollTimestampFallback: () -> Long,
    private val wallMillis: () -> Long = System::currentTimeMillis,
) {

    /**
     * Runs one poll pass over [window] and returns the polled usage events plus the
     * timestamps the orchestrator needs to commit the checkpoint.
     *
     * The previous poll timestamp is resolved from the checkpoint store — **[window]'s
     * `startEpochMs` is the earliest admitted recovery time after a confirmed wall-clock rewind**: the usage module owns its own cursor
     * (the `usage_poll_checkpoints` row), so the window's start cannot override it.
     * [CollectionWindow.endEpochMs] is the current poll timestamp
     * (the begin time of the next poll). An unavailable read leaves the checkpoint unchanged.
     *
     * @throws Exception propagated verbatim from [UsageEventPoller.poll] — a
     *   `UsageStatsManager` failure is surfaced, never
     *   silently swallowed. The orchestrator decides retry vs. failure.
     */
    public fun pollWindow(
        users: NavigableMap<Long, String>,
        window: CollectionWindow,
    ): UsagePollOutcome? {
        val previous = previousPollTimestamp()
        val current = window.endEpochMs
        return try {
            // A concurrent flush can pass this poll's end, but cannot put its cursor ahead of the live clock.
            val future = previous > current && previous > wallMillis()
            val start = checkpointStore.pollStart(previous, current, window.startEpochMs, future)
            val events = poller.poll(start, current, users) ?: return null
            Log.i(TAG, "usage events poll collected ${events.size} event(s)")
            UsagePollOutcome(events, currentPollTimestamp = current, previousPollTimestamp = previous,
                clockRewound = start < previous, queriedFrom = start)
        } catch (e: Exception) {
            Log.e(TAG, "usage events poll failed", e)
            throw e
        }
    }

    /**
     * Records that the usage-events checkpoint advanced to [currentPollTimestamp].
     *
     * The orchestrator MUST call this inside the same Room transaction as the
     * `UsageEventSink` write so the cursor never advances past un-persisted rows.
     */
    public fun commitCheckpoint(currentPollTimestamp: Long) {
        checkpointStore.commitPollTimestamp(currentPollTimestamp)
    }

    /**
     * [commitCheckpoint] for [outcome], only while the cursor still stands where its poll read it. Another poll that
     * moved it first, so this throws [UsageCursorMovedException] and the caller's transaction rolls back instead of
     * queuing overlapping events. The orchestrator re-polls from that cursor: the losing poll may have read a longer window.
     * A stale poll never rewinds the cursor. Only a confirmed wall-clock rewind can establish a new frame.
     */
    public fun commitCheckpoint(outcome: UsagePollOutcome) {
        // UsageStats may have answered after a step moved its history: the window belongs to the old frame.
        if (checkpointStore.clockSteppedDuringPoll()) throw UsageCursorMovedException("wall clock stepped during the usage poll")
        val cursor = previousPollTimestamp()
        if (cursor != outcome.previousPollTimestamp) throw UsageCursorMovedException()
        val end = outcome.currentPollTimestamp
        // UsageStats may return an empty history while it rebases its files after TIME_SET.
        if (outcome.events.isEmpty()) {
            if (outcome.clockRewound || end > wallMillis() || checkpointStore.clockAdvanced(cursor, end)) return
        }
        if (outcome.clockRewound || end > cursor) {
            commitCheckpoint(end)
        }
    }

    private fun previousPollTimestamp(): Long =
        checkpointStore.readPreviousPollTimestamp() ?: previousPollTimestampFallback()
}

/** A concurrent poll changed the usage cursor, or the clock moved its frame; retry its remaining window. */
public class UsageCursorMovedException(message: String = "usage cursor moved by another poll") : IllegalStateException(message)
