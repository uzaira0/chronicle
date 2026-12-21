package com.openlattice.chronicle.services.upload

import android.database.Cursor
import com.openlattice.chronicle.collection.AndroidCaptureHoldReason
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.data.PurgeCutoff
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LifecycleStateEntity
import com.openlattice.chronicle.storage.SENSOR_CUTOFF_HOLD
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.deserializeMalformedRow
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.time.ServerClock
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import org.json.JSONObject

internal const val CUTOFF_UNRESOLVED = "CUTOFF_UNRESOLVED"
internal const val BEFORE_CUTOFF = "BEFORE_ERASURE_CUTOFF"
private const val READY = "ready:"

private fun UploadServerEntity.cutoffOwner() = "${ResearchErasureFence.enrollmentKey(this)}:$url"
private fun UploadServerEntity.holdPrefix() = "$SENSOR_CUTOFF_HOLD$backupDestination:"
private fun UploadServerEntity.cutoffKey() = "sensor-cutoff:$backupDestination"

private fun ChronicleDb.saveCutoff(key: String, value: String) =
    lifecycleStateDao().upsert(LifecycleStateEntity(key, value, System.currentTimeMillis()))

private fun ChronicleDb.currentCutoff(owner: UploadServerEntity) =
    lifecycleStateDao().get(owner.cutoffKey())?.let { JSONObject(it.value) }
        ?.takeIf { it.getString("owner") == owner.cutoffOwner() }

/** A queued position alone cannot date locked-boot and hardware FIFO observations. */
internal class SensorCutoffFloor(private val seq: Long, private val epochs: JSONObject) {
    fun proves(sequence: Long, start: Long?, end: Long?, observedEpoch: String?) =
        sequence >= seq && observedEpoch != null && start != null && end != null &&
            end >= start && start > epochs.optLong(observedEpoch, Long.MAX_VALUE)
}

internal fun ChronicleDb.sensorCutoffFloor(owner: UploadServerEntity): SensorCutoffFloor? =
    currentCutoff(owner)?.takeIf { it.getBoolean("active") }?.let {
        SensorCutoffFloor(it.getLong("floor"), it.optJSONObject("epochs") ?: JSONObject())
    }

/**
 * One global, non-reusable SQLite capture sequence totally orders all sensor streams. The next
 * AUTOINCREMENT value therefore bounds each source, even when all earlier rows were released.
 * A repeated status must never advance that floor. An omitted or conflicting E revokes retries.
 */
internal fun ChronicleDb.applySensorCutoff(owner: UploadServerEntity, cutoff: PurgeCutoff?, clock: ServerClock) {
    runInTransaction {
        val current = uploadServerDao().getById(owner.id) ?: return@runInTransaction
        if (current.cutoffOwner() != owner.cutoffOwner() || current.apiKey != owner.apiKey) return@runInTransaction
        val previous = currentCutoff(owner)
        val operation = cutoff?.operationId?.toString()
        val instant = cutoff?.cutoffAt?.toInstant()
        val same = previous != null && previous.getString("operation") == operation
        val conflict = cutoffConflicts(previous, instant, same)
        val sql = openHelper.writableDatabase
        if (!same || conflict) {
            sql.execSQL("""UPDATE lifecycle_state SET value=substr(value,?) WHERE key GLOB ? AND value GLOB 'ready:*'""",
                arrayOf<Any?>(READY.length + 1, "${owner.holdPrefix()}*"))
        }
        if (instant == null || conflict) {
            if (previous != null) saveCutoff(owner.cutoffKey(), previous.put("active", false).toString())
            return@runInTransaction
        }
        val policy = activateCutoff(owner, previous.takeIf { same }, operation, instant, clock)
        deleteHeldBeforeCutoff(owner, policy, instant)
    }
}

/** A repeated operation must keep its time; a new one must move the cutoff later. */
private fun cutoffConflicts(previous: JSONObject?, instant: Instant?, same: Boolean): Boolean {
    val previousTime = previous?.let { Instant.parse(it.getString("cutoff")) } ?: return false
    if (instant == null) return false
    return if (same) instant != previousTime else instant <= previousTime
}

/** Saves the active policy: the repeated one unchanged, or a new one with the next capture sequence as its floor. */
private fun ChronicleDb.activateCutoff(owner: UploadServerEntity, repeated: JSONObject?, operation: String?,
                                       instant: Instant, clock: ServerClock): JSONObject {
    val policy = repeated ?: run {
        val floor = openHelper.writableDatabase.query("SELECT seq FROM sqlite_sequence WHERE name='capture_order'").use {
            if (it.moveToFirst()) Math.addExact(it.getLong(0), 1L) else 1L
        }
        JSONObject().put("owner", owner.cutoffOwner()).put("operation", operation)
            .put("cutoff", instant.toString()).put("floor", floor)
    }
    policy.put("active", true)
    val epoch = clock.captureClockEpochNow()
    val upper = clock.serverUpperBoundNow()
    // A later boot must not displace the original proof for an outstanding reading.
    val epochs = policy.optJSONObject("epochs") ?: JSONObject()
    if (epoch != null && upper != null && !epochs.has(epoch)) epochs.put(epoch, upper)
    policy.put("epochs", epochs)
    saveCutoff(owner.cutoffKey(), policy.toString())
    return policy
}

private fun ChronicleDb.deleteHeldBeforeCutoff(owner: UploadServerEntity, policy: JSONObject, instant: Instant) {
    val prefix = owner.holdPrefix()
    val held = openHelper.writableDatabase.query(
        "SELECT key,value FROM lifecycle_state WHERE key GLOB ? AND value NOT GLOB 'ready:*'",
        arrayOf("$prefix*")).use { rows ->
        buildList { while (rows.moveToNext()) add(rows.getString(0) to JSONObject(rows.getString(1))) }
    }
    for ((key, record) in held) {
        val sequence = key.removePrefix(prefix).toLong()
        // Do not convert a server refusal of an E-bearing retry into local authority.
        if (sequence < policy.getLong("floor") && !record.has("sent") && record.getString("owner") == owner.cutoffOwner()) {
            deleteHeldBefore(owner, key, sequence, record, instant)
        }
    }
}

private fun fingerprint(ids: List<String>) =
    UUID.nameUUIDFromBytes(ids.sorted().joinToString(",").toByteArray()).toString()

/** Delete only the original complete held burst with unchanged consent and destination. */
private fun ChronicleDb.deleteHeldBefore(owner: UploadServerEntity, key: String, sequence: Long,
                                      record: JSONObject, cutoff: Instant) {
    val version = record.getInt("version")
    val decision = record.getLong("decision")
    if (decisionHeld(owner, version, decision) || !decisionDelivered(owner, version, decision)) return
    val replay = record.getBoolean("replay")
    val ids = heldIdsBefore(owner, HeldBurst(sequence, version, decision, replay), record, cutoff)
    if (ids.isNullOrEmpty() || fingerprint(ids) != record.getString("ids")) return
    val sql = openHelper.writableDatabase
    for (chunk in ids.chunked(400)) {
        val marks = chunk.joinToString(",") { "?" }
        val args = listOf<Any>(owner.backupDestination) + chunk.map { "SENSOR:$it" } +
            listOf(version, decision, owner.backupDestination)
        sql.execSQL("""DELETE FROM backup_copy WHERE destination=? AND item IN ($marks)
            AND settingsVersion=? AND decisionSeq=? AND lineage<>(SELECT lineage FROM backup_status WHERE destination=?)
            AND accepted IS ${if (replay) "NOT " else ""}NULL""", args.toTypedArray())
        if (!replay) sensorSampleDao().deleteByIds(chunk)
    }
    lifecycleStateDao().delete(key)
    recordDeletions(owner, mapOf((record.getString("source") to BEFORE_CUTOFF) to 1))
}

private class HeldBurst(val sequence: Long, val version: Int, val decision: Long, val replay: Boolean)

/** The held burst's reading ids, or null when any reading is not its unchanged original from before [cutoff]. */
private fun ChronicleDb.heldIdsBefore(owner: UploadServerEntity, burst: HeldBurst, record: JSONObject,
                                      cutoff: Instant): List<String>? {
    val join = if (burst.replay) """JOIN backup_copy e ON e.queueKey=o.queueKey AND e.destination=?
        JOIN backup_status s ON s.destination=e.destination AND s.lineage<>e.lineage
        JOIN backup_payload p ON p.item=e.item AND e.item=e.queueKey AND e.accepted IS NOT NULL""" else
        """JOIN sensor_samples p ON o.queueKey='SENSOR:' || p.id
        JOIN upload_queue_evidence e ON e.payloadType='SENSOR' AND e.rowId=p.id"""
    // backup_payload.captured is a millisecond ordering key. A destructive comparison must
    // instead use the exact original reading, including its offset and fractional seconds.
    val original = if (burst.replay) "p.payload" else "p.timestamp"
    val args = mutableListOf<Any>()
    if (burst.replay) args.add(owner.backupDestination)
    args.addAll(listOf(burst.sequence, burst.version, burst.decision))
    val ids = mutableListOf<String>()
    openHelper.writableDatabase.query("""SELECT substr(o.queueKey,8),$original FROM capture_order o $join
        WHERE o.burstSeq=? AND e.settingsVersion=? AND e.decisionSeq=?""", args.toTypedArray()).use { rows ->
        while (rows.moveToNext()) {
            val id = rows.getString(0)
            val recorded = rows.heldReadingInstant(id, burst.replay, record) ?: return null
            if (recorded >= cutoff) return null
            ids.add(id)
        }
    }
    return ids
}

/** The reading's original capture time, or null when it is not this burst's unchanged reading. */
private fun Cursor.heldReadingInstant(id: String, replay: Boolean, record: JSONObject): Instant? = runCatching {
    val timestamp = if (replay) {
        val sample = deserializeMalformedRow(getBlob(1), SensorSampleEntry::class.java) ?: return null
        if (sample.id != id || discardSource(UploadQueueTable.SENSOR, sample) != record.getString("source")) return null
        sample.timestamp
    } else getString(1)
    OffsetDateTime.parse(timestamp).toInstant()
}.getOrNull()

/** A 400 rolled back the request. Keep the original bytes in place and hold the entire burst. */
internal fun ChronicleDb.holdSensorCutoff(owner: UploadServerEntity, wire: String, rows: List<SensorSampleEntry>,
                                          version: Int, decision: Long, replay: Boolean) {
    val sequence = wire.substringAfter(':').toLong()
    val source = wire.substringBefore(':')
    require(rows.isNotEmpty() && rows.all { discardSource(UploadQueueTable.SENSOR, it) == source })
    val key = owner.holdPrefix() + sequence
    val prior = lifecycleStateDao().get(key)
    if (prior != null) {
        // A second refusal after proof is a durable hold, not an unbounded immediate retry.
        saveCutoff(key, prior.value.removePrefix(READY))
        return
    }
    val policy = currentCutoff(owner)
    val record = JSONObject().put("source", source).put("owner", owner.cutoffOwner()).put("version", version)
        .put("decision", decision).put("ids", fingerprint(rows.map { it.id })).put("replay", replay)
    // Queue insertion can lag capture (locked boot, hardware FIFO). A post-floor sequence alone
    // cannot promote those readings. Require the elapsed-clock bounds of every member.
    val floor = sensorCutoffFloor(owner)
    val eligible = floor != null && rows.all {
        floor.proves(sequence, it.serverCaptureStartMillis, it.serverCaptureEndMillis, it.captureClockEpoch)
    }
    if (eligible) record.put("sent", checkNotNull(policy).getString("operation"))
    saveCutoff(key, (if (eligible) READY else "") + record.toString())
    recordHeldCount(owner, AndroidCaptureHoldReason.SERVER_REFUSED_CAPTURE.name, 1, OffsetDateTime.now())
}

internal fun ChronicleDb.sensorCutoffProof(owner: UploadServerEntity, source: String, sequence: Long,
                                          ids: List<UUID>): UUID? {
    val held = lifecycleStateDao().get(owner.holdPrefix() + sequence)?.value ?: return null
    check(held.startsWith(READY))
    val row = JSONObject(held.removePrefix(READY))
    val current = checkNotNull(currentCutoff(owner))
    check(current.getBoolean("active") && current.getString("operation") == row.getString("sent") &&
        sequence >= current.getLong("floor") && row.getString("source") == source &&
        row.getString("owner") == owner.cutoffOwner() && row.getString("ids") == fingerprint(ids.map(UUID::toString)))
    return UUID.fromString(row.getString("sent"))
}

internal fun ChronicleDb.clearSensorCutoff(owner: UploadServerEntity, sequence: Long) =
    lifecycleStateDao().delete(owner.holdPrefix() + sequence)

internal fun ChronicleDb.sensorCutoffCount(owner: UploadServerEntity): Int =
    openHelper.readableDatabase.query("""SELECT count(*) FROM lifecycle_state l WHERE l.key GLOB ?
        AND EXISTS(SELECT 1 FROM capture_order o WHERE o.burstSeq=CAST(substr(l.key,?) AS INTEGER))""",
        arrayOf<Any?>("${owner.holdPrefix()}*", owner.holdPrefix().length + 1)).use {
        it.moveToFirst()
        it.getInt(0)
    }
