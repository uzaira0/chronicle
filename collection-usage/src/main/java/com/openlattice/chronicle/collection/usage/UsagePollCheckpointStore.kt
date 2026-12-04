package com.openlattice.chronicle.collection.usage

import com.openlattice.chronicle.sensors.USAGE_EVENTS_POLL_INTERVAL
import com.openlattice.chronicle.sensors.USAGE_EVENTS_SENSOR_CHECKPOINT
import com.openlattice.chronicle.storage.UsagePollCheckpointDao
import com.openlattice.chronicle.storage.UsagePollCheckpointEntity

// AOSP UsageStats rebases when wall and elapsed time differ by more than two seconds.
private const val USAGE_CLOCK_STEP_MILLIS = 2_000L

/** Usage cursor commits share the transaction that persists the polled queue rows. */
public interface UsagePollCheckpointStore {

    /** The persisted previous-poll cursor, or `null` if no checkpoint has been committed yet. */
    public fun readPreviousPollTimestamp(): Long?

    /**
     * Earliest admitted time to query. Collection never waits for clock evidence: a capture whose time stays uncertain
     * is judged at upload, where it is held only while it may lie in a pause.
     */
    public fun pollStart(previous: Long, now: Long, floor: Long, future: Boolean): Long = if (future) floor else previous

    /** Whether wall time advanced beyond the elapsed interval from this boot's checkpoint. */
    public fun clockAdvanced(previous: Long, now: Long): Boolean = false

    /**
     * Upserts the usage-events checkpoint to [currentPollTimestamp].
     *
     * Must run inside the queue-write transaction — see the class doc.
     */
    public fun commitPollTimestamp(currentPollTimestamp: Long)
}

/** Room checkpoint keyed by enrollment and consent generation. */
public class DaoUsagePollCheckpointStore(
    private val dao: UsagePollCheckpointDao,
    private val scope: String,
    private val acceptanceFloor: Long = 0,
    private val elapsedAtPollStart: Long = -1,
    private val boot: Int = -1,
    private val serverTimeBoundsAtPoll: LongRange? = null,
) : UsagePollCheckpointStore {
    private var recoveringWithoutClockEvidence = false

    private fun key(): String = "$USAGE_EVENTS_SENSOR_CHECKPOINT:$scope"

    override fun readPreviousPollTimestamp(): Long? {
        dao.getLastPollTimestamp(key())?.let { return it.coerceAtLeast(acceptanceFloor) }
        return acceptanceFloor.takeIf { it > 0 }
    }

    /** Remember the first accepted start before acquisition, even if its batch is later refused. */
    public fun readOrRememberStart(fallback: () -> Long): Long =
        readPreviousPollTimestamp() ?: fallback().also {
            dao.upsert(UsagePollCheckpointEntity(key(), it.coerceAtLeast(acceptanceFloor)))
        }

    override fun pollStart(previous: Long, now: Long, floor: Long, future: Boolean): Long {
        recoveringWithoutClockEvidence = false
        if (previous > now && !future) return previous
        val elapsed = elapsedSinceCheckpoint()
        val start = if (elapsed != null) {
            earlierStart(previous, now - elapsed)
        } else {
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
            when {
                current != null && prior != null && displaced ->
                    earlierStart(previous, now - (current.last - prior.first))
                !displaced -> previous
                else -> recoveryStart(now, floor)
            }
        }
        return maxOf(floor, start)
    }

    private fun recoveryStart(now: Long, floor: Long): Long {
        // A bound ahead of now cannot exclude corrected-time history after a wall-clock rewind.
        val recoveryFloor = previousServerBounds()?.first?.takeIf { it <= now } ?: floor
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
        val elapsed = elapsedSinceCheckpoint() ?: return false
        return now - elapsed - previous > USAGE_CLOCK_STEP_MILLIS
    }

    private fun elapsedSinceCheckpoint(): Long? {
        if (boot < 0 || dao.getLastPollTimestamp("${key()}:boot") != boot.toLong()) return null
        val elapsed = dao.getLastPollTimestamp("${key()}:elapsed") ?: return null
        return if (elapsed in 0..elapsedAtPollStart) elapsedAtPollStart - elapsed else null
    }

    override fun commitPollTimestamp(currentPollTimestamp: Long) {
        if (recoveringWithoutClockEvidence) return
        dao.upsert(UsagePollCheckpointEntity(key(), currentPollTimestamp))
        dao.upsert(UsagePollCheckpointEntity("${key()}:elapsed", elapsedAtPollStart))
        dao.upsert(UsagePollCheckpointEntity("${key()}:boot", boot.toLong()))
        dao.upsert(UsagePollCheckpointEntity("${key()}:server-lower", serverTimeBoundsAtPoll?.first ?: Long.MIN_VALUE))
        dao.upsert(UsagePollCheckpointEntity("${key()}:server-upper", serverTimeBoundsAtPoll?.last ?: Long.MIN_VALUE))
    }
}
