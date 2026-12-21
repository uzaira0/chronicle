package com.openlattice.chronicle.services.sensors

import androidx.annotation.Keep
import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.DiscardedRow
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.sensor.SensorBuild
import com.openlattice.chronicle.sensor.SensorBurst
import com.openlattice.chronicle.sensor.SensorSource
import com.openlattice.chronicle.sensor.SensorTime
import com.openlattice.chronicle.sensor.SensorUpload
import com.openlattice.chronicle.services.upload.CollectedUploadBody
import com.openlattice.chronicle.services.upload.SensorTrim
import com.openlattice.chronicle.services.upload.backupDestination
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.services.upload.sensorCutoffProof
import com.openlattice.chronicle.services.upload.sensorCutoffFloor
import com.google.protobuf.ByteString
import java.nio.ByteBuffer
import java.time.Duration
import java.util.UUID

@Keep internal data class BurstAccepted(val source: String, val captureSeq: Long, val trimmed: Int)
@Keep internal data class BurstDiscarded(val source: String, val captureSeq: Long, val reason: String)
@Keep internal data class BurstReceipt(
    val accepted: List<BurstAccepted>, val discarded: List<BurstDiscarded>, val settingsVersion: Int,
    val decisionSeq: Long? = null,
)

internal fun ChronicleDb.usesSensorBursts(server: UploadServerEntity): Boolean =
    openHelper.readableDatabase.query("SELECT protobuf FROM backup_status WHERE destination=? AND lineage IS NOT NULL",
        arrayOf(server.backupDestination)).use { it.moveToFirst() && it.getInt(0) == 1 }

private val AndroidSensorSample.axes get() = values.ifEmpty { listOfNotNull(x, y, z, w) }

/** Bind each original sample UUID to its burst before sending, including the build sent on the first attempt. */
internal class SensorBursts(private val db: ChronicleDb, private val owner: UploadServerEntity? = null) {
    private val sql = db.openHelper.writableDatabase
    private val producer = SensorBuild.newBuilder().setDistribution(BuildConfig.DISTRIBUTION_CHANNEL)
        .setVersion(BuildConfig.VERSION_NAME).setBuildNumber(BuildConfig.VERSION_CODE.toString()).build()

    private data class Reading(val row: AndroidSensorSample, val seq: Long, val burst: Long?, val size: Int, val build: SensorBuild,
                               val afterCutoffNotice: Boolean)
    private var groups = emptyMap<Pair<String, Long>, List<UUID>>()

    fun encode(rows: List<AndroidSensorSample>): CollectedUploadBody<AndroidSensorSample> {
        val upload = SensorUpload.newBuilder()
        val membership = linkedMapOf<Pair<String, Long>, List<UUID>>()
        db.runInTransaction {
            val floor = owner?.let { db.sensorCutoffFloor(it) }
            val lookup = if (floor == null) "SELECT seq,burstSeq,burstSize,producer FROM capture_order WHERE queueKey=?"
                else """SELECT seq,burstSeq,burstSize,producer,s.serverCaptureStartMillis,s.serverCaptureEndMillis,s.captureClockEpoch
                    FROM capture_order LEFT JOIN sensor_samples s ON s.id=substr(queueKey,8) WHERE queueKey=?"""
            val readings = rows.map { row ->
                sql.query(lookup,
                    arrayOf("SENSOR:${row.id}")).use {
                    check(it.moveToFirst()) { "Sensor capture order missing" }
                    Reading(row, it.getLong(0), if (it.isNull(1)) null else it.getLong(1), it.getInt(2),
                        if (it.isNull(3)) producer else SensorBuild.parseFrom(it.getBlob(3)),
                        floor != null && !it.isNull(4) && !it.isNull(5) &&
                            floor.proves(it.getLong(0), it.getLong(4), it.getLong(5), it.getString(6)))
                }
            }
            readings.groupBy { it.burst }.forEach { (burst, members) ->
                val chunks = if (burst == null) partition(members) else {
                    check(members.size == members.first().size) { "Incomplete sensor burst" }
                    listOf(members.sortedBy { it.seq })
                }
                chunks.forEach { chunk ->
                    val first = chunk.first()
                    val seq = burst ?: first.seq
                    if (burst == null) {
                        val marks = chunk.joinToString(",") { "?" }
                        sql.execSQL("UPDATE capture_order SET burstSeq=?,burstSize=?,producer=? WHERE seq IN ($marks)",
                            (listOf(seq, chunk.size, producer.toByteArray()) + chunk.map { it.seq }).toTypedArray())
                    }
                    val source = AndroidCollectionSource.forSensor(first.row.sensor).id
                    membership[source to seq] = chunk.map { it.row.id }
                    upload.addBursts(burst(source, seq, chunk))
                }
            }
        }
        groups = membership
        wireIds = emptyMap()
        return CollectedUploadBody.protobuf(upload.build().toByteArray())
    }

    private fun partition(rows: List<Reading>): List<List<Reading>> {
        val groups = mutableListOf<MutableList<Reading>>()
        for (series in rows.groupBy { it.row.sensor }.values) {
            var current = mutableListOf<Reading>()
            var low = series.first().row.timestamp.toInstant()
            var high = low
            for (reading in series.sortedBy { it.seq }) {
                val row = reading.row
                val at = row.timestamp.toInstant()
                // Never attach a pre-notice or delayed unproved reading to an otherwise eligible retry.
                if (!joins(current.firstOrNull(), reading) || maxOf(at, high) > minOf(at, low).plusSeconds(30)) {
                    current = mutableListOf()
                    groups.add(current)
                    low = at
                    high = at
                }
                current.add(reading)
                low = minOf(low, at)
                high = maxOf(high, at)
            }
        }
        return groups
    }

    /** Whether [reading] may share a group whose first reading is [first]: same notice side, zone, offset and axes. */
    private fun joins(first: Reading?, reading: Reading): Boolean {
        if (first == null) return false
        val head = first.row
        val row = reading.row
        return first.afterCutoffNotice == reading.afterCutoffNotice && head.timezone == row.timezone &&
            head.timestamp.offset == row.timestamp.offset && head.axes.size == row.axes.size
    }

    private fun burst(source: String, sequence: Long, readings: List<Reading>): SensorBurst {
        val first = readings.first()
        val start = first.row.timestamp
        val builder = SensorBurst.newBuilder().setSource(SensorSource.valueOf(source.uppercase()))
            .setCaptureSeq(sequence).setTimezone(first.row.timezone).setOffsetSeconds(start.offset.totalSeconds)
            .setBurstStart(SensorTime.newBuilder().setSeconds(start.toEpochSecond()).setNanos(start.nano))
            .setBuild(first.build).setValueCount(first.row.axes.size)
        if (owner != null) db.sensorCutoffProof(owner, source, sequence, readings.map { it.row.id })?.let { operation ->
            val bytes = ByteBuffer.allocate(16).putLong(operation.mostSignificantBits).putLong(operation.leastSignificantBits)
            builder.setErasureOperationId(ByteString.copyFrom(bytes.array()))
        }
        for ((row) in readings) {
            builder.addDeltaNs(Duration.between(start, row.timestamp).toNanos())
            builder.addAccuracy(row.accuracy ?: -128)
        }
        for (axis in first.row.axes.indices) for ((row) in readings) builder.addValues(row.axes[axis].toRawBits())
        return builder.build()
    }

    private var wireIds = emptyMap<UUID, String>()

    fun rejectionId(id: UUID): String {
        if (wireIds.isEmpty()) wireIds = buildMap {
            groups.forEach { (key, ids) ->
                val wire = "${key.first}:${key.second}"
                ids.forEach { put(it, wire) }
            }
        }
        return wireIds.getValue(id)
    }

    fun rejectionOrder() = groups.keys.map { "${it.first}:${it.second}" }
    var trimmed: List<SensorTrim<UUID>> = emptyList()
        private set

    fun orderedIds() = groups.values.flatten()

    fun split(): List<Set<UUID>> = groups.values.toList().chunked((groups.size + 1) / 2).map { it.flatten().toSet() }

    /** The existing queue settles only exact sample UUIDs, after validating a complete burst partition. */
    fun receipt(response: BurstReceipt, submittedDecision: Long? = null): UploadReceipt {
        val remaining = groups.toMutableMap()
        val accepted = response.accepted.flatMap { entry ->
            val ids = checkNotNull(remaining.remove(entry.source to entry.captureSeq))
            require(entry.trimmed in ids.indices)
            ids
        }
        // Old servers also used NOT_CONSENTED for ambiguous refusals. A reason alone cannot prove
        // the server judged the same participant decision as the one cited by this request.
        val exact = submittedDecision != null && submittedDecision > 0 && response.decisionSeq == submittedDecision
        val discarded = response.discarded.flatMap { entry ->
            val terminal = entry.reason == "NOT_CONSENTED" || entry.reason == "ERASED"
            val reason = if (terminal && !exact) "UNPROVEN_" + entry.reason else entry.reason
            checkNotNull(remaining.remove(entry.source to entry.captureSeq)).map { DiscardedRow(it, reason) }
        }
        check(remaining.isEmpty()) { "Incomplete burst receipt" }
        trimmed = response.accepted.filter { it.trimmed > 0 }.map {
            SensorTrim(groups.getValue(it.source to it.captureSeq), it.source, it.trimmed)
        }
        return UploadReceipt(accepted.toSet(), discarded.mapTo(linkedSetOf()) { it.id }, response.settingsVersion, discarded)
    }
}
