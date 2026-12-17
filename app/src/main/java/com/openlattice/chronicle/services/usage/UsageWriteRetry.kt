package com.openlattice.chronicle.services.usage

import com.openlattice.chronicle.android.ChronicleSample
import com.openlattice.chronicle.collection.usage.UsageClockFrame
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LifecycleStateEntity

/** Reserve before writing. The queue and its receipts commit with recovery, so a crash leaves no ambiguous loss. */
internal class UsageWriteRetry(private val db: ChronicleDb, scope: String, private val frame: UsageClockFrame) {
    private val prefix = "$PREFIX$scope:${frame.epoch}:"
    private val dao = db.lifecycleStateDao()

    // Distinguish equal events by multiplicity. An empty provider reply cannot settle even one reservation.
    private fun keys(events: List<ChronicleSample>): List<String> {
        val seen = mutableMapOf<String, Int>()
        return events.map { event ->
            val sample = event as ExtractedUsageEvent
            val id = usageDigest(listOf(frame.epoch, sample.timestamp.toInstant().toEpochMilli() - frame.shift,
                sample.appPackageName, sample.eventType))
            val n = seen.getOrDefault(id, 0)
            seen[id] = n + 1
            "$prefix$id:$n"
        }
    }

    fun reserve(events: List<ChronicleSample>, start: Long) {
        keys(events).forEach { key ->
            if (dao.get(key) == null) dao.upsert(LifecycleStateEntity(key, PENDING, start))
        }
    }

    fun unsaved(events: List<ChronicleSample>): List<ChronicleSample> {
        val ids = keys(events)
        return events.filterIndexed { index, _ -> dao.get(ids[index])?.value != SAVED }
    }

    /** Keep the cursor while any reserved event is missing. A reread skips siblings already saved. */
    fun recovered(events: List<ChronicleSample>): Boolean {
        keys(events).forEach { key ->
            dao.get(key)?.let { dao.upsert(it.copy(value = SAVED)) }
        }
        val pending = db.openHelper.writableDatabase.query(
            "SELECT 1 FROM lifecycle_state WHERE instr(key,?)=1 AND value=? LIMIT 1", arrayOf(prefix, PENDING),
        ).use { it.moveToFirst() }
        if (!pending) db.openHelper.writableDatabase.execSQL("DELETE FROM lifecycle_state WHERE instr(key,?)=1", arrayOf(prefix))
        return !pending
    }

    companion object {
        const val PREFIX = "usage-write-retry:"
        const val PENDING = "pending_retry"
        private const val SAVED = "saved"
    }
}
