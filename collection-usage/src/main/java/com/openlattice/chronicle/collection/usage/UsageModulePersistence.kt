package com.openlattice.chronicle.collection.usage

import android.util.Log
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.sink.UsageEventSink
import com.openlattice.chronicle.collection.state.CollectionPersistenceResult
import com.openlattice.chronicle.storage.QueueEntry
import java.io.IOException

private const val TAG = "UsageModulePersistence"

/**
 * The transactional write+checkpoint step of the module-manager usage path.
 *
 * This is extracted as a pure function so the atomicity contract is JVM-unit testable
 * without Room: the [transaction] runner and the [UsageEventSink] / commit lambdas are
 * seams. Production passes `chronicleDb::runInTransaction`, [UsageEventSink] over the
 * real `dataQueue` DAO, and [UsageEventsCollectionModule.commitCheckpoint]; tests pass
 * fakes.
 *
 * Atomicity contract:
 *  - the queue write **and** the checkpoint commit run inside one [transaction];
 *  - if the sink write returns [ModuleResult.Failed], the underlying error is rethrown
 *    so the transaction rolls back — the checkpoint does **not** advance, and the next
 *    worker run re-polls the same `[previous, current)` window (crash-recovery parity,
 *    refactor plan §7.2 step 17);
 *  - an empty entry list still invokes the checkpoint callback without writing rows.
 *
 */
public object UsageModulePersistence {

    /**
     * Runs the write+checkpoint step.
     *
     * @param transaction a function that runs its body atomically (production:
     *   `ChronicleDb.runInTransaction`). The body's exception aborts the transaction.
     * @throws Throwable the sink failure cause, rethrown so [transaction] rolls back.
     * @return false when admission refused the write.
     */
    public fun persist(
        entries: List<QueueEntry>,
        currentPollTimestamp: Long,
        sink: UsageEventSink,
        commitCheckpoint: (Long) -> Unit,
        transaction: (() -> Unit) -> Unit,
    ): Boolean = persist({ entries }, currentPollTimestamp, sink, commitCheckpoint, transaction)

    public fun persist(
        prepareEntries: () -> List<QueueEntry>,
        currentPollTimestamp: Long,
        sink: UsageEventSink,
        commitCheckpoint: (Long) -> Unit,
        transaction: (() -> Unit) -> Unit,
    ): Boolean {
        val admitted = sink.withAdmission {
            transaction {
                val result = sink.writeAdmitted(prepareEntries())
                if (result is ModuleResult.Failed) {
                    Log.e(TAG, "usage queue write failed; rolling back — checkpoint will not advance", result.error)
                    // Surface the failure so the transaction rolls back; never swallow it.
                    throw result.error
                }
                if (result is ModuleResult.Retry) {
                    error(result.reason)
                }
                commitCheckpoint(currentPollTimestamp)
            }
        }
        return when (admitted) {
            CollectionPersistenceResult.PERSISTED -> true
            // A temporary closure retains this window. Explicit erasure rotates its consent epoch.
            CollectionPersistenceResult.REFUSED -> false
            CollectionPersistenceResult.STORAGE_UNAVAILABLE ->
                throw IOException("Local storage temporarily unavailable for usage")
        }
    }
}
