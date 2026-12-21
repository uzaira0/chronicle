package com.openlattice.chronicle.services.upload

import android.os.SystemClock
import com.openlattice.chronicle.collection.state.AMBIGUOUS_CAPTURE_CLOCK
import com.openlattice.chronicle.collection.state.QueueCaptureWindows
import com.openlattice.chronicle.collection.state.releaseRefusedRows
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.storage.queueKey
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LifecycleStateEntity
import com.openlattice.chronicle.storage.SIZE_RETRY_PREFIX
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.storage.UploadSizeRejection
import com.openlattice.chronicle.time.ServerClock
import java.io.IOException
import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONObject

internal val SERVER_SIZE = UploadSizeRejection.SERVER_LIMIT_BELOW_CLIENT_CONTRACT.name
internal const val PROXY_PENDING = "PROXY_SIZE_RETRY"
internal const val PROXY_SIZE = "PROXY_LIMIT_BELOW_CLIENT_CONTRACT"
private const val DAY = 86_400_000L

internal fun serverSizeLimit(body: String?): Boolean {
    val problem = body?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return false
    return problem.opt("status") == 413 && problem.opt("type") == UploadLimits.REQUEST_TOO_LARGE_TYPE
}

internal fun Headers.retryDelayMillis(): Long? {
    val value = get("Retry-After") ?: return null
    if (value.isNotEmpty() && value.all { it in '0'..'9' }) {
        return (value.toLongOrNull() ?: Long.MAX_VALUE).coerceAtMost(3600) * 1000
    }
    val retry = getDate("Retry-After") ?: return null
    val date = getDate("Date") ?: return 60_000L
    return (retry.time - date.time).coerceIn(0L, 3_600_000L)
}

/** Wall-clock adjustments cannot shorten or stretch a wait. After a reboot, use a fresh server
 * measurement when available, waiting at most the original interval from the start of this boot. */
internal class SizeRetryTime(clock: ServerClock, private val elapsed: Long = SystemClock.elapsedRealtime()) {
    private val boot = clock.bootCount()
    private val server = clock.serverTimeBoundsAt(elapsed)

    fun timer(key: String, payload: String, delay: Long): LifecycleStateEntity {
        val end = if (delay == Long.MAX_VALUE) delay else elapsed + delay
        val serverEnd = if (delay == Long.MAX_VALUE || server == null) -1L else server.last + delay
        return LifecycleStateEntity(key, "$boot:$delay:$serverEnd:$payload", end)
    }

    fun ready(value: String, end: Long): String? {
        if (end == Long.MAX_VALUE) return null
        val parts = value.split(':', limit = 4)
        val (savedBoot, duration, serverEnd) = parts
        val payload = parts[3]
        if (end == 0L) return payload
        val delay = duration.toLong()
        if (boot == savedBoot.toInt() && elapsed >= end - delay) return payload.takeIf { elapsed >= end }
        val target = serverEnd.toLong()
        return payload.takeIf { elapsed >= delay || target >= 0 && server != null && server.first >= target }
    }
}

/** A route wait names the exact submitted items. A proxy retry groups the members of one wire row. */
internal class SizeRefusals(private val db: ChronicleDb, server: UploadServerEntity, table: UploadQueueTable,
                            private val clock: ServerClock) {
    private val sourcePrefix = "${table.tableName}:${server.backupDestination}:"
    private val waitKey = "size:wait:${server.backupDestination}:${table.name}"
    private val state = db.lifecycleStateDao()
    private val retries = mutableMapOf<String, String>()
    private val delayed = linkedSetOf<String>()
    private var wait: LifecycleStateEntity? = null
    private var changed = false

    fun ready(windows: QueueCaptureWindows): Boolean {
        val now = SizeRetryTime(clock)
        state.get(waitKey)?.let {
            wait = it
            val ids = JSONArray(now.ready(it.value, it.observedAt) ?: return false)
            (0 until ids.length()).mapTo(delayed) { index -> sourcePrefix + ids.getString(index) }
        }
        val due = hashSetOf<String>()
        db.openHelper.readableDatabase.query(
            "SELECT key,value,observedAt FROM lifecycle_state WHERE key GLOB ? AND observedAt<?",
            arrayOf<Any>("$SIZE_RETRY_PREFIX$sourcePrefix*", Long.MAX_VALUE)).use { rows ->
            while (rows.moveToNext()) {
                val id = rows.getString(0).removePrefix(SIZE_RETRY_PREFIX)
                retries[id] = now.ready(rows.getString(1), rows.getLong(2)) ?: continue
                if (rows.getLong(2) > 0) due.add(id)
            }
        }
        if (due.isNotEmpty()) db.runInTransaction {
            releaseRefusedRows(db, windows, "PROXY_", emptyList(), due::contains)
        }
        return true
    }

    fun waitFor(delay: Long, ids: List<String>) {
        // 32,000 UUIDs fit in one CursorWindow only without a repeated destination and table.
        val items = JSONArray(ids.map { it.removePrefix(sourcePrefix) })
        state.upsert(SizeRetryTime(clock).timer(waitKey, items.toString(), delay))
        // A prior half may still settle in finally. It cannot cancel this replacement wait.
        wait = null
        delayed.clear()
    }

    fun delayedIds() = delayed.map { it.removePrefix(sourcePrefix) }

    fun group(id: String): String? = if (id in delayed) waitKey else retries[id]

    fun settled(id: String) {
        if (delayed.remove(id)) changed = true
        if (retries.remove(id) != null) state.delete("$SIZE_RETRY_PREFIX$id")
    }

    /** One write per acknowledgment, even if a burst settled thousands of readings. */
    fun flushSettled() {
        if (!changed) return
        wait?.let { db.saveRemainingWait(it, delayedIds()) }
        changed = false
    }

    fun attempt(id: String) = retries[id]?.substringBefore(':')?.toInt()?.plus(1) ?: 0

    fun hold(id: String, group: String, reason: String, now: SizeRetryTime) {
        val count = if (reason == SERVER_SIZE) -1 else attempt(id)
        settled(id)
        val delay = when (reason) {
            SERVER_SIZE -> Long.MAX_VALUE
            PROXY_PENDING -> DAY
            else -> 7 * DAY
        }
        state.upsert(now.timer("$SIZE_RETRY_PREFIX$id", "$count:$group", delay))
    }
}

/** Keep the original elapsed, boot and server deadlines when shrinking a saved request. */
private fun ChronicleDb.saveRemainingWait(timer: LifecycleStateEntity, ids: List<String>) {
    val dao = lifecycleStateDao()
    if (ids.isEmpty()) dao.delete(timer.key)
    else dao.upsert(timer.copy(value = timer.value.substringBefore('[') + JSONArray(ids)))
}

/** A window or module erasure can remove only part of a delayed request, including one event in a usage row. */
internal fun ChronicleDb.pruneErasedSizeRetries() {
    val sql = openHelper.writableDatabase
    val keys = sql.query("""SELECT key FROM lifecycle_state WHERE key GLOB 'size:wait:*'
        OR (key GLOB 'size:row:*' AND observedAt=0)""").use { rows ->
        buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
    }
    if (keys.isEmpty()) return
    val destination = uploadServerDao().getConfiguredServer()?.backupDestination ?: return
    val state = lifecycleStateDao()
    for (table in UploadQueueTable.entries.filter { it.uploaded }) {
        val prefix = "$SIZE_RETRY_PREFIX${table.tableName}:$destination:"
        val active = keys.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
        val wait = "size:wait:$destination:${table.name}".takeIf(keys::contains)?.let(state::get)
        if (active.isEmpty() && wait == null) continue
        val delayed = wait?.let {
            val array = JSONArray(it.value.split(':', limit = 4).last())
            List(array.length(), array::getString)
        }.orEmpty()
        val kept = survivingIds(table, destination, (active + delayed).distinct())
        active.filterNot(kept::contains).forEach { state.delete(prefix + it) }
        if (wait != null && !kept.containsAll(delayed)) saveRemainingWait(wait, delayed.filter(kept::contains))
    }
}

private fun ChronicleDb.survivingIds(table: UploadQueueTable, destination: String, ids: List<String>): Set<String> {
    val sql = openHelper.readableDatabase
    val kept = mutableSetOf<String>()
    val usage = table == UploadQueueTable.USAGE
    // A held clock dispute may return with the same ID. A backup replay has no live queue row.
    sql.query("SELECT sourceId FROM local_data_quarantine WHERE sourceTable=? AND reason=? AND instr(sourceId,?)=1",
        arrayOf(table.tableName, AMBIGUOUS_CAPTURE_CLOCK, "$destination:")).use { rows ->
        while (rows.moveToNext()) {
            val id = rows.getString(0).removePrefix("$destination:")
            kept += if (id.startsWith("clock:")) id.removePrefix("clock:").substringBeforeLast(':') else id
        }
    }
    for (chunk in ids.chunked(MAX_SQL_BIND_PARAMETERS)) {
        if (usage) {
            keepUsageIds(chunk, kept)
        } else uploadQueueEvidenceDao().get(table.name, chunk).mapTo(kept) { it.rowId }
        val items = chunk.associateBy { "${table.name}:" + if (usage) it.substringAfterLast(':') else it }
        sql.query("""SELECT item FROM backup_copy WHERE destination=? AND accepted IS NOT NULL
            AND item IN (${items.keys.joinToString(",") { "?" }})""", (listOf(destination) + items.keys).toTypedArray()).use { rows ->
            while (rows.moveToNext()) kept += items.getValue(rows.getString(0))
        }
    }
    return kept
}

private fun ChronicleDb.keepUsageIds(chunk: List<String>, kept: MutableSet<String>) {
    val byRow = chunk.groupBy { it.substringBeforeLast(':') }
    queueEntryData().getByKeys(byRow.keys.toList()).forEach { row ->
        val samples = try { JsonSerializer.deserializeQueueEntry(row.data) } catch (_: IOException) {
            // The upload path owns malformed rows. Their unknown contents are not evidence of erasure.
            kept += byRow.getValue(row.queueKey)
            return@forEach
        }
        for (sample in samples) {
            if (sample is ExtractedUsageEvent) kept += "${row.queueKey}:${sample.clientEventId}"
        }
    }
}
