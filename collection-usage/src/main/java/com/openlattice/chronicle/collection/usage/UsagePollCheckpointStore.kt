package com.openlattice.chronicle.collection.usage

import com.openlattice.chronicle.sensors.USAGE_EVENTS_POLL_INTERVAL
import com.openlattice.chronicle.sensors.USAGE_EVENTS_SENSOR_CHECKPOINT
import com.openlattice.chronicle.storage.UsagePollCheckpointDao
import com.openlattice.chronicle.storage.UsagePollCheckpointEntity
import kotlin.math.abs

// AOSP UsageStats rebases when wall and elapsed time differ by more than two seconds.
private const val USAGE_CLOCK_STEP_MILLIS = 2_000L

// Epoch 0 marks a cursor written without a step record.
private const val NO_FRAME = 0L

/**
 * How far Android's UsageStats has moved its stored history: the sum of the wall-clock steps over two seconds within
 * each boot, as recorded under [epoch]. Readings of different epochs cannot be compared.
 *
 * Android moves every stored usage interval by such a step (UsageStatsService.checkAndGetTimeLocked, then
 * UsageStatsDatabase.onTimeChanged), so a time it returned before the step comes back later moved by the step. A reboot
 * takes a new reference and moves nothing.
 */
public data class UsageClockFrame(val epoch: Long, val shift: Long)

/** Usage cursor commits share the transaction that persists the polled queue rows. */
public interface UsagePollCheckpointStore {

    /** The persisted previous-poll cursor, or `null` if no checkpoint has been committed yet. */
    public fun readPreviousPollTimestamp(): Long?

    /**
     * Earliest admitted time to query. Collection never waits for clock evidence: a capture whose time stays uncertain
     * is judged at upload, where it is held only while it may lie in a pause.
     */
    public fun pollStart(previous: Long, now: Long, floor: Long, future: Boolean): Long = if (future) floor else previous

    /** Whether UsageStats moved its history forward since the checkpoint. */
    public fun clockAdvanced(previous: Long, now: Long): Boolean = false

    /** Whether the wall clock stepped after this poll took its window, so UsageStats may have answered in another frame. */
    public fun clockSteppedDuringPoll(): Boolean = false

    /**
     * Upserts the usage-events checkpoint to [currentPollTimestamp].
     *
     * Must run inside the queue-write transaction — see the class doc.
     */
    public fun commitPollTimestamp(currentPollTimestamp: Long)
}

/**
 * Room checkpoint keyed by enrollment and consent generation.
 *
 * The cursor is a UsageStats time, so it moves with every step UsageStats applies to its history: forward as well as
 * back. [frameAtPoll] is the step record read before this poll took its wall and elapsed time, [currentFrame] reads it
 * again at commit. Without a record, a cursor from this boot moves by the change in wall minus elapsed time.
 */
public class DaoUsagePollCheckpointStore(
    private val dao: UsagePollCheckpointDao,
    private val scope: String,
    private val acceptanceFloor: Long = 0,
    private val elapsedAtPollStart: Long = -1,
    private val boot: Int = -1,
    private val serverTimeBoundsAtPoll: LongRange? = null,
    private val frameAtPoll: UsageClockFrame? = null,
    private val currentFrame: () -> UsageClockFrame? = { frameAtPoll },
) : UsagePollCheckpointStore {
    private var recoveringWithoutClockEvidence = false

    private fun key(): String = "$USAGE_EVENTS_SENSOR_CHECKPOINT:$scope"

    public fun corroboratesCursor(previous: Long, now: Long): Boolean {
        val elapsed = elapsedSinceCheckpoint() ?: return false
        return recordedShift() == 0L && abs(now - elapsed - previous) <= USAGE_CLOCK_STEP_MILLIS
    }

    override fun readPreviousPollTimestamp(): Long? {
        // The floor is on today's wall clock: compare it in the frame the cursor was written in.
        dao.getLastPollTimestamp(key())?.let { return it.coerceAtLeast(acceptanceFloor - (recordedShift() ?: 0)) }
        return acceptanceFloor.takeIf { it > 0 }
    }

    /** Remember the first accepted start before acquisition, even if its batch is later refused. */
    public fun readOrRememberStart(fallback: () -> Long): Long =
        readPreviousPollTimestamp() ?: fallback().also {
            dao.upsert(UsagePollCheckpointEntity(key(), it.coerceAtLeast(acceptanceFloor)))
            writeFrame()
        }

    override fun pollStart(previous: Long, now: Long, floor: Long, future: Boolean): Long {
        recoveringWithoutClockEvidence = false
        if (previous > now && !future) return previous
        val sinceCheckpoint = elapsedSinceCheckpoint()
        val shift = recordedShift() ?: sinceCheckpoint?.let { now - it - previous }
        val moved = if (shift != null && abs(shift) > USAGE_CLOCK_STEP_MILLIS) previous + shift else previous
        // Within the cursor's boot every wall-clock step was one UsageStats applied to its history.
        if (sinceCheckpoint != null) return maxOf(floor, moved)
        return maxOf(floor, otherBootStart(previous, moved, if (moved == previous) future else moved > now, now, floor))
    }

    /**
     * A cursor from another boot, already moved by the steps the record saw. A change the record could not see (made
     * while the phone was off) moved no history, and only the server's clock can show that the cursor's wall was off.
     */
    private fun otherBootStart(previous: Long, moved: Long, future: Boolean, now: Long, floor: Long): Long {
        val prior = previousServerBounds()?.takeIf { dao.getLastPollTimestamp(key()) == previous }
        val oldWallDisplaced = prior != null &&
            (previous < prior.first - USAGE_CLOCK_STEP_MILLIS || previous > prior.last + USAGE_CLOCK_STEP_MILLIS)
        val current = serverTimeBoundsAtPoll?.takeIf {
            !it.isEmpty() && it.first >= now - USAGE_CLOCK_STEP_MILLIS && it.last <= now + USAGE_CLOCK_STEP_MILLIS
        }
        val displaced = future || oldWallDisplaced
        recoveringWithoutClockEvidence = current == null && displaced
        // Without current evidence, recover the whole admitted interval and retain the displaced checkpoint.
        // The queue's absent capture-clock evidence leaves uncertain times to the shared upload-window rule.
        return when {
            current != null && prior != null && displaced -> earlierStart(moved, now - (current.last - prior.first))
            !displaced -> moved
            else -> recoveryStart(now, floor, moved - previous)
        }
    }

    private fun recoveryStart(now: Long, floor: Long, shift: Long): Long {
        // A bound ahead of now cannot exclude corrected-time history after a wall-clock rewind.
        val recoveryFloor = previousServerBounds()?.first?.plus(shift)?.takeIf { it <= now } ?: floor
        return if (recoveryFloor > 0) recoveryFloor else now - USAGE_EVENTS_POLL_INTERVAL
    }

    private fun earlierStart(previous: Long, mapped: Long): Long =
        if (mapped < previous - USAGE_CLOCK_STEP_MILLIS) mapped else previous

    private fun previousServerBounds(): LongRange? {
        val lower = dao.getLastPollTimestamp("${key()}:server-lower") ?: return null
        val upper = dao.getLastPollTimestamp("${key()}:server-upper") ?: return null
        return (lower..upper).takeIf { lower != Long.MIN_VALUE && !it.isEmpty() }
    }

    override fun clockAdvanced(previous: Long, now: Long): Boolean {
        val shift = recordedShift() ?: elapsedSinceCheckpoint()?.let { now - it - previous } ?: return false
        return shift > USAGE_CLOCK_STEP_MILLIS
    }

    override fun clockSteppedDuringPoll(): Boolean {
        val atPoll = frameAtPoll ?: return false
        return currentFrame() != atPoll
    }

    /** The steps UsageStats applied to its history since the cursor was written, when both readings share a record. */
    private fun recordedShift(): Long? {
        val now = frameAtPoll ?: return null
        val epoch = dao.getLastPollTimestamp("${key()}:frame-epoch")?.takeIf { it == now.epoch } ?: return null
        if (epoch == NO_FRAME) return null
        val then = dao.getLastPollTimestamp("${key()}:frame-shift") ?: return null
        return now.shift - then
    }

    private fun elapsedSinceCheckpoint(): Long? {
        if (boot < 0 || dao.getLastPollTimestamp("${key()}:boot") != boot.toLong()) return null
        val elapsed = dao.getLastPollTimestamp("${key()}:elapsed") ?: return null
        return if (elapsed in 0..elapsedAtPollStart) elapsedAtPollStart - elapsed else null
    }

    private fun writeFrame() {
        dao.upsert(UsagePollCheckpointEntity("${key()}:frame-epoch", frameAtPoll?.epoch ?: NO_FRAME))
        dao.upsert(UsagePollCheckpointEntity("${key()}:frame-shift", frameAtPoll?.shift ?: 0))
    }

    override fun commitPollTimestamp(currentPollTimestamp: Long) {
        if (recoveringWithoutClockEvidence) return
        dao.upsert(UsagePollCheckpointEntity(key(), currentPollTimestamp))
        dao.upsert(UsagePollCheckpointEntity("${key()}:elapsed", elapsedAtPollStart))
        dao.upsert(UsagePollCheckpointEntity("${key()}:boot", boot.toLong()))
        dao.upsert(UsagePollCheckpointEntity("${key()}:server-lower", serverTimeBoundsAtPoll?.first ?: Long.MIN_VALUE))
        dao.upsert(UsagePollCheckpointEntity("${key()}:server-upper", serverTimeBoundsAtPoll?.last ?: Long.MIN_VALUE))
        writeFrame()
    }
}
